package com.example.scheduler.common.constant;

public enum RetryTier {

    TIER_1(5_000L, "scheduler.job.retry.5s.queue", "scheduler.job.retry.5s"),
    TIER_2(15_000L, "scheduler.job.retry.15s.queue", "scheduler.job.retry.15s"),
    TIER_3(60_000L, "scheduler.job.retry.60s.queue", "scheduler.job.retry.60s");

    private final long delayMs;
    private final String defaultQueueName;
    private final String defaultRoutingKey;

    RetryTier(long delayMs, String defaultQueueName, String defaultRoutingKey) {
        this.delayMs = delayMs;
        this.defaultQueueName = defaultQueueName;
        this.defaultRoutingKey = defaultRoutingKey;
    }

    public long getDelayMs() {
        return delayMs;
    }

    public String getDefaultQueueName() {
        return defaultQueueName;
    }

    public String getDefaultRoutingKey() {
        return defaultRoutingKey;
    }

    public static RetryTier forNextAttempt(int nextAttempt) {
        if (nextAttempt <= 1) {
            return TIER_1;
        }
        if (nextAttempt == 2) {
            return TIER_2;
        }
        return TIER_3;
    }
}
