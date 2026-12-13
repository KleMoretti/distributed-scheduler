package com.example.scheduler.core.producer;

import com.example.scheduler.core.outbox.OutboxRecord;
import com.example.scheduler.core.outbox.OutboxService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

@Component
public class JobProducer {

    private static final Logger log = LoggerFactory.getLogger(JobProducer.class);

    private final RabbitTemplate rabbitTemplate;
    private final OutboxService outboxService;
    private final AtomicLong ackedCount = new AtomicLong(0);
    private final AtomicLong unroutableCount = new AtomicLong(0);
    private final AtomicLong nackedCount = new AtomicLong(0);

    private final Counter ackedCounter;
    private final Counter unroutableCounter;
    private final Counter nackedCounter;

    public JobProducer(RabbitTemplate rabbitTemplate, OutboxService outboxService) {
        this(rabbitTemplate, outboxService, null);
    }

    @Autowired
    public JobProducer(RabbitTemplate rabbitTemplate,
                       OutboxService outboxService,
                       @Autowired(required = false) MeterRegistry meterRegistry) {
        this.rabbitTemplate = rabbitTemplate;
        this.outboxService = outboxService;
        this.ackedCounter = meterRegistry == null ? null : meterRegistry.counter("scheduler.producer.acked.total");
        this.unroutableCounter = meterRegistry == null ? null : meterRegistry.counter("scheduler.producer.unroutable.total");
        this.nackedCounter = meterRegistry == null ? null : meterRegistry.counter("scheduler.producer.nacked.total");

        // Ensure unroutable messages trigger ReturnsCallback instead of being silently dropped by RabbitMQ
        this.rabbitTemplate.setMandatory(true);
        this.rabbitTemplate.setReturnsCallback(returned -> log.error(
                "RabbitMQ returned unroutable message: exchange={}, routingKey={}, replyCode={}, replyText={}",
                returned.getExchange(), returned.getRoutingKey(), returned.getReplyCode(), returned.getReplyText()));
    }

    public void sendOutbox(OutboxRecord record) {
        if (record == null) {
            return;
        }
        CorrelationData correlationData = new CorrelationData(String.valueOf(record.outboxId()));
        correlationData.getFuture().whenComplete((confirm, throwable) -> {
            if (throwable != null) {
                log.warn("Publisher confirm future failed for outboxId={}, logId={}",
                        record.outboxId(), record.logId(), throwable);
                return;
            }
            ReturnedMessage returned = correlationData.getReturned();
            if (returned != null) {
                unroutableCount.incrementAndGet();
                if (unroutableCounter != null) {
                    unroutableCounter.increment();
                }
                // Keep outbox row as INIT so relay retries once target app queue binds or moves to DEAD with alert
                log.error("Unroutable outbox message kept INIT: outboxId={}, logId={}, exchange={}, routingKey={}, reply={}:{}",
                        record.outboxId(), record.logId(), record.exchange(), record.routingKey(),
                        returned.getReplyCode(), returned.getReplyText());
                return;
            }
            if (confirm != null && confirm.isAck()) {
                ackedCount.incrementAndGet();
                if (ackedCounter != null) {
                    ackedCounter.increment();
                }
                try {
                    outboxService.markSent(record.outboxId());
                } catch (Exception ex) {
                    log.error("Failed to mark outboxId={} SENT after broker ACK", record.outboxId(), ex);
                }
            } else {
                nackedCount.incrementAndGet();
                if (nackedCounter != null) {
                    nackedCounter.increment();
                }
                log.warn("Broker NACKed outboxId={}, logId={}, reason={}",
                        record.outboxId(), record.logId(), confirm == null ? "null" : confirm.getReason());
            }
        });

        try {
            rabbitTemplate.convertAndSend(
                    record.exchange(),
                    record.routingKey(),
                    record.payload(),
                    correlationData);
        } catch (Exception ex) {
            // Keep outbox row as INIT; OutboxRelayService will retry automatically once RabbitMQ recovers
            log.warn("Immediate publish failed for outboxId={}, logId={}, deferred to OutboxRelayService",
                    record.outboxId(), record.logId(), ex);
        }
    }

    public long getAckedCount() {
        return ackedCount.get();
    }

    public long getUnroutableCount() {
        return unroutableCount.get();
    }

    public long getNackedCount() {
        return nackedCount.get();
    }
}
