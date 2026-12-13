package com.example.scheduler.core.outbox;

import com.example.scheduler.common.constant.SchedulerRouting;

public record ScheduledTrigger(
        long jobId,
        String appName,
        String handlerName,
        String param,
        int timeoutSeconds,
        int maxRetry,
        int shardTotal,
        long scheduledTimeMillis) {

    public ScheduledTrigger {
        appName = SchedulerRouting.normalizeAppName(appName);
    }

    public ScheduledTrigger(long jobId,
                            String handlerName,
                            String param,
                            int timeoutSeconds,
                            int maxRetry,
                            int shardTotal,
                            long scheduledTimeMillis) {
        this(jobId, SchedulerRouting.DEFAULT_APP_NAME, handlerName, param, timeoutSeconds,
                maxRetry, shardTotal, scheduledTimeMillis);
    }
}
