package com.example.scheduler.core.outbox;

public record ScheduledTrigger(
        long jobId,
        String handlerName,
        String param,
        int timeoutSeconds,
        int maxRetry,
        int shardTotal,
        long scheduledTimeMillis) {
}
