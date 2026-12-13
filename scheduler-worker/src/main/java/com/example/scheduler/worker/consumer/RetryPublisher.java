package com.example.scheduler.worker.consumer;

import com.example.scheduler.common.constant.RetryTier;
import com.example.scheduler.common.constant.SchedulerRouting;
import com.example.scheduler.common.dto.JobMessage;
import com.example.scheduler.common.util.JacksonUtil;
import com.example.scheduler.worker.config.SchedulerRabbitProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
public class RetryPublisher {

    private static final Logger log = LoggerFactory.getLogger(RetryPublisher.class);

    private final RabbitTemplate rabbitTemplate;
    private final SchedulerRabbitProperties rabbitProperties;

    public RetryPublisher(RabbitTemplate rabbitTemplate, SchedulerRabbitProperties rabbitProperties) {
        this.rabbitTemplate = rabbitTemplate;
        this.rabbitProperties = rabbitProperties;
        this.rabbitTemplate.setMandatory(true);
    }

    public boolean publishRetry(JobMessage message, RetryTier tier) {
        String appName = SchedulerRouting.normalizeAppName(message.getAppName());
        String routingKey = rabbitProperties.retryRoutingKeyFor(tier, appName);
        String payload = JacksonUtil.toJson(message);
        CorrelationData correlationData = new CorrelationData(
                "retry-" + message.getLogId() + "-" + message.getAttempt() + "-" + UUID.randomUUID());

        try {
            rabbitTemplate.convertAndSend(
                    rabbitProperties.getRetryExchange(),
                    routingKey,
                    payload,
                    correlationData);

            CorrelationData.Confirm confirm = correlationData.getFuture()
                    .get(rabbitProperties.getConfirmTimeoutMs(), TimeUnit.MILLISECONDS);
            ReturnedMessage returned = correlationData.getReturned();
            if (returned != null) {
                log.error("Retry message unroutable logId={}, attempt={}, routingKey={}, reply={}:{}",
                        message.getLogId(), message.getAttempt(), routingKey,
                        returned.getReplyCode(), returned.getReplyText());
                return false;
            }
            boolean acked = confirm != null && confirm.isAck();
            if (!acked) {
                log.error("Broker NACKed retry message logId={}, attempt={}, reason={}",
                        message.getLogId(), message.getAttempt(), confirm == null ? "null" : confirm.getReason());
            }
            return acked;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.error("Interrupted waiting for retry confirm logId={}", message.getLogId(), ex);
            return false;
        } catch (Exception ex) {
            log.error("Failed publishing retry message logId={}, attempt={}, routingKey={}",
                    message.getLogId(), message.getAttempt(), routingKey, ex);
            return false;
        }
    }

    public String getRetryExchange() {
        return rabbitProperties.getRetryExchange();
    }

    public String retryRoutingKeyFor(RetryTier tier, String appName) {
        return rabbitProperties.retryRoutingKeyFor(tier, appName);
    }

    public long delayMsFor(RetryTier tier) {
        return rabbitProperties.retryDelayMsFor(tier);
    }
}
