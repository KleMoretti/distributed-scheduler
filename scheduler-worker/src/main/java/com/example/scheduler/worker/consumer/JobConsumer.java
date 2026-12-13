package com.example.scheduler.worker.consumer;

import com.example.scheduler.common.dto.JobMessage;
import com.example.scheduler.common.util.JacksonUtil;
import com.example.scheduler.worker.executor.JobExecutor;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.concurrent.RejectedExecutionException;

@Component
public class JobConsumer {

    private static final Logger log = LoggerFactory.getLogger(JobConsumer.class);

    private final JobExecutor jobExecutor;

    public JobConsumer(JobExecutor jobExecutor) {
        this.jobExecutor = jobExecutor;
    }

    @RabbitListener(
            id = "schedulerJobListener",
            queues = "${scheduler.rabbit.queue:scheduler.job.queue}",
            containerFactory = "schedulerRabbitListenerContainerFactory")
    public void consume(String payload,
                        Channel channel,
                        @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag) throws IOException {
        if (payload == null || payload.isBlank()) {
            log.warn("Ignore blank rabbitmq payload");
            channel.basicAck(deliveryTag, false);
            return;
        }

        JobMessage message;
        try {
            message = JacksonUtil.fromJson(payload, JobMessage.class);
        } catch (Exception ex) {
            log.error("Parse rabbitmq payload failed, ack and discard poison message, payload={}", payload, ex);
            channel.basicAck(deliveryTag, false);
            return;
        }

        if (message == null || message.getLogId() == null || message.getJobId() == null
                || message.getHandlerName() == null || message.getHandlerName().isBlank()) {
            log.warn("Ignore invalid job message payload={}", payload);
            channel.basicAck(deliveryTag, false);
            return;
        }

        try {
            // Executes on workerTaskExecutor with timeout isolation, then safely ACKs on the owning consumer channel
            jobExecutor.execute(message);
            channel.basicAck(deliveryTag, false);
        } catch (RejectedExecutionException ex) {
            log.warn("Worker is saturated or draining, requeue logId={} for another worker", message.getLogId());
            channel.basicNack(deliveryTag, false, true);
        } catch (Exception ex) {
            log.error("Unexpected error handling logId={}, requeue=false to avoid poison loop", message.getLogId(), ex);
            channel.basicNack(deliveryTag, false, false);
        }
    }
}
