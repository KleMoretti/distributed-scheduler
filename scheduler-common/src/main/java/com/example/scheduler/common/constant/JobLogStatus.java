package com.example.scheduler.common.constant;

public final class JobLogStatus {

    public static final int WAITING = 0;
    public static final int RUNNING = 1;
    public static final int SUCCESS = 2;
    public static final int FAILED = 3;
    public static final int TIMEOUT_KILLED = 4;
    public static final int ABORTED = 5;

    private JobLogStatus() {
    }

    public static boolean isTerminal(int status) {
        return status == SUCCESS || status == FAILED || status == TIMEOUT_KILLED || status == ABORTED;
    }

    public static String labelOf(int status) {
        return switch (status) {
            case WAITING -> "WAITING";
            case RUNNING -> "RUNNING";
            case SUCCESS -> "SUCCESS";
            case FAILED -> "FAILED";
            case TIMEOUT_KILLED -> "TIMEOUT_KILLED";
            case ABORTED -> "ABORTED";
            default -> "UNKNOWN(" + status + ")";
        };
    }
}
