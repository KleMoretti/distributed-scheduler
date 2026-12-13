package com.example.scheduler.worker.config;

import com.example.scheduler.common.constant.RetryTier;
import com.example.scheduler.common.constant.SchedulerRouting;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "scheduler.rabbit")
public class SchedulerRabbitProperties {

    private String exchange = "scheduler.job.exchange";
    private String routeKey = "scheduler.job.route";
    private String queue = "scheduler.job.queue";
    private String retryExchange = "scheduler.job.retry.exchange";

    private String retry5sQueue = RetryTier.TIER_1.getDefaultQueueName();
    private String retry5sRouteKey = RetryTier.TIER_1.getDefaultRoutingKey();
    private long retry5sDelayMs = RetryTier.TIER_1.getDelayMs();

    private String retry15sQueue = RetryTier.TIER_2.getDefaultQueueName();
    private String retry15sRouteKey = RetryTier.TIER_2.getDefaultRoutingKey();
    private long retry15sDelayMs = RetryTier.TIER_2.getDelayMs();

    private String retry60sQueue = RetryTier.TIER_3.getDefaultQueueName();
    private String retry60sRouteKey = RetryTier.TIER_3.getDefaultRoutingKey();
    private long retry60sDelayMs = RetryTier.TIER_3.getDelayMs();

    private long confirmTimeoutMs = 5000L;
    private int consumerConcurrency = 4;
    private int consumerMaxConcurrency = 16;
    private int prefetchCount = 2;

    public String retryRoutingKeyFor(RetryTier tier) {
        return retryRoutingKeyFor(tier, SchedulerRouting.DEFAULT_APP_NAME);
    }

    public String retryRoutingKeyFor(RetryTier tier, String appName) {
        String base = switch (tier) {
            case TIER_1 -> retry5sRouteKey;
            case TIER_2 -> retry15sRouteKey;
            case TIER_3 -> retry60sRouteKey;
        };
        return SchedulerRouting.retryRoutingKey(base, appName);
    }

    public long retryDelayMsFor(RetryTier tier) {
        return switch (tier) {
            case TIER_1 -> retry5sDelayMs;
            case TIER_2 -> retry15sDelayMs;
            case TIER_3 -> retry60sDelayMs;
        };
    }

    public String getExchange() {
        return exchange;
    }

    public void setExchange(String exchange) {
        this.exchange = exchange;
    }

    public String getRouteKey() {
        return routeKey;
    }

    public void setRouteKey(String routeKey) {
        this.routeKey = routeKey;
    }

    public String getQueue() {
        return queue;
    }

    public void setQueue(String queue) {
        this.queue = queue;
    }

    public String getRetryExchange() {
        return retryExchange;
    }

    public void setRetryExchange(String retryExchange) {
        this.retryExchange = retryExchange;
    }

    public String getRetry5sQueue() {
        return retry5sQueue;
    }

    public void setRetry5sQueue(String retry5sQueue) {
        this.retry5sQueue = retry5sQueue;
    }

    public String getRetry5sRouteKey() {
        return retry5sRouteKey;
    }

    public void setRetry5sRouteKey(String retry5sRouteKey) {
        this.retry5sRouteKey = retry5sRouteKey;
    }

    public long getRetry5sDelayMs() {
        return retry5sDelayMs;
    }

    public void setRetry5sDelayMs(long retry5sDelayMs) {
        this.retry5sDelayMs = retry5sDelayMs;
    }

    public String getRetry15sQueue() {
        return retry15sQueue;
    }

    public void setRetry15sQueue(String retry15sQueue) {
        this.retry15sQueue = retry15sQueue;
    }

    public String getRetry15sRouteKey() {
        return retry15sRouteKey;
    }

    public void setRetry15sRouteKey(String retry15sRouteKey) {
        this.retry15sRouteKey = retry15sRouteKey;
    }

    public long getRetry15sDelayMs() {
        return retry15sDelayMs;
    }

    public void setRetry15sDelayMs(long retry15sDelayMs) {
        this.retry15sDelayMs = retry15sDelayMs;
    }

    public String getRetry60sQueue() {
        return retry60sQueue;
    }

    public void setRetry60sQueue(String retry60sQueue) {
        this.retry60sQueue = retry60sQueue;
    }

    public String getRetry60sRouteKey() {
        return retry60sRouteKey;
    }

    public void setRetry60sRouteKey(String retry60sRouteKey) {
        this.retry60sRouteKey = retry60sRouteKey;
    }

    public long getRetry60sDelayMs() {
        return retry60sDelayMs;
    }

    public void setRetry60sDelayMs(long retry60sDelayMs) {
        this.retry60sDelayMs = retry60sDelayMs;
    }

    public long getConfirmTimeoutMs() {
        return confirmTimeoutMs;
    }

    public void setConfirmTimeoutMs(long confirmTimeoutMs) {
        this.confirmTimeoutMs = confirmTimeoutMs;
    }

    public int getConsumerConcurrency() {
        return consumerConcurrency;
    }

    public void setConsumerConcurrency(int consumerConcurrency) {
        this.consumerConcurrency = consumerConcurrency;
    }

    public int getConsumerMaxConcurrency() {
        return consumerMaxConcurrency;
    }

    public void setConsumerMaxConcurrency(int consumerMaxConcurrency) {
        this.consumerMaxConcurrency = consumerMaxConcurrency;
    }

    public int getPrefetchCount() {
        return prefetchCount;
    }

    public void setPrefetchCount(int prefetchCount) {
        this.prefetchCount = prefetchCount;
    }
}
