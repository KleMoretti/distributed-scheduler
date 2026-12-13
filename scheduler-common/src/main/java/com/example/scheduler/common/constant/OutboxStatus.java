package com.example.scheduler.common.constant;

public final class OutboxStatus {

    public static final int INIT = 0;
    public static final int SENT = 1;
    public static final int DEAD = 2;

    private OutboxStatus() {
    }
}
