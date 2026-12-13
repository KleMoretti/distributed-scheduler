package com.example.scheduler.core.producer;

import com.example.scheduler.core.outbox.OutboxRecord;
import com.example.scheduler.core.outbox.OutboxService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

@Component
public class JobProducer {

    private static final Logger log = LoggerFactory.getLogger(JobProducer.class);

    private final RabbitTemplate rabbitTemplate;
    private final OutboxService outboxService;

    public JobProducer(RabbitTemplate rabbitTemplate, OutboxService outboxService) {
        this.rabbitTemplate = rabbitTemplate;
        this.outboxService = outboxService;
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
            if (confirm != null && confirm.isAck()) {
                try {
                    outboxService.markSent(record.outboxId());
                } catch (Exception ex) {
                    log.error("Failed to mark outboxId={} SENT after broker ACK", record.outboxId(), ex);
                }
            } else {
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
}
