package com.example.scheduler.common.util;

import org.springframework.scheduling.support.CronExpression;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

public final class CronUtils {

    private CronUtils() {
    }

    public static boolean isValid(String cron) {
        if (cron == null || cron.isBlank()) {
            return false;
        }
        return CronExpression.isValidExpression(cron.trim());
    }

    public static void validate(String cron) {
        if (!isValid(cron)) {
            throw new IllegalArgumentException("Invalid 6-field Spring cron expression: " + cron);
        }
    }

    public static long nextTriggerTimeMillis(String cron, long baseEpochMillis) {
        return nextTriggerTimeMillis(cron, baseEpochMillis, ZoneId.systemDefault());
    }

    public static long nextTriggerTimeMillis(String cron, long baseEpochMillis, ZoneId zoneId) {
        validate(cron);
        CronExpression expression = CronExpression.parse(cron.trim());
        ZonedDateTime base = Instant.ofEpochMilli(baseEpochMillis).atZone(zoneId);
        ZonedDateTime next = expression.next(base);
        if (next == null) {
            throw new IllegalArgumentException("Cron expression has no future trigger time: " + cron);
        }
        return next.toInstant().toEpochMilli();
    }
}
