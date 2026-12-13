package com.example.scheduler.common.constant;

public enum MisfireStrategy {
    FIRE_ONCE,
    IGNORE;

    public static MisfireStrategy fromString(String value) {
        if (value == null || value.isBlank()) {
            return FIRE_ONCE;
        }
        try {
            return MisfireStrategy.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            return FIRE_ONCE;
        }
    }
}
