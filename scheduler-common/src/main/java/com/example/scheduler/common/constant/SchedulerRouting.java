package com.example.scheduler.common.constant;

import java.util.regex.Pattern;

public final class SchedulerRouting {

    public static final String DEFAULT_APP_NAME = "default";
    private static final Pattern APP_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{1,64}$");

    private SchedulerRouting() {
    }

    public static String normalizeAppName(String appName) {
        if (appName == null || appName.isBlank()) {
            return DEFAULT_APP_NAME;
        }
        String trimmed = appName.trim();
        if (!APP_NAME_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Invalid appName '" + appName + "': only [a-zA-Z0-9._-] (1-64 chars) allowed");
        }
        return trimmed;
    }

    public static boolean isDefault(String appName) {
        return DEFAULT_APP_NAME.equals(normalizeAppName(appName));
    }

    public static String jobRoutingKey(String baseRouteKey, String appName) {
        String normalized = normalizeAppName(appName);
        return DEFAULT_APP_NAME.equals(normalized) ? baseRouteKey : baseRouteKey + "." + normalized;
    }

    public static String jobQueueName(String baseQueue, String appName) {
        String normalized = normalizeAppName(appName);
        return DEFAULT_APP_NAME.equals(normalized) ? baseQueue : baseQueue + "." + normalized;
    }

    public static String retryRoutingKey(String baseRetryRouteKey, String appName) {
        String normalized = normalizeAppName(appName);
        return DEFAULT_APP_NAME.equals(normalized) ? baseRetryRouteKey : baseRetryRouteKey + "." + normalized;
    }

    public static String retryQueueName(String baseRetryQueue, String appName) {
        String normalized = normalizeAppName(appName);
        return DEFAULT_APP_NAME.equals(normalized) ? baseRetryQueue : baseRetryQueue + "." + normalized;
    }
}
