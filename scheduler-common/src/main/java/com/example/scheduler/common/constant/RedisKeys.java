package com.example.scheduler.common.constant;

public final class RedisKeys {

    public static final String WORKERS_ZSET = "scheduler:workers:zset";
    public static final String WS_BROADCAST_CHANNEL = "scheduler:ws:broadcast";

    private RedisKeys() {
    }
}
