package com.example.scheduler.common.dto;

import com.example.scheduler.common.constant.SchedulerRouting;

public class WorkerNodeInfo {

    private String appName;
    private String workerId;
    private String address;
    private long expireAtMillis;
    private boolean alive;

    public WorkerNodeInfo() {
    }

    public WorkerNodeInfo(String appName, String workerId, String address, long expireAtMillis, boolean alive) {
        this.appName = SchedulerRouting.normalizeAppName(appName);
        this.workerId = workerId;
        this.address = address;
        this.expireAtMillis = expireAtMillis;
        this.alive = alive;
    }

    public static String encodeMember(String appName, String workerId, String address) {
        return SchedulerRouting.normalizeAppName(appName) + "|" + workerId + "|" + address;
    }

    public static WorkerNodeInfo decodeMember(String member, long expireAtMillis, long nowMs) {
        if (member == null || member.isBlank()) {
            return new WorkerNodeInfo(SchedulerRouting.DEFAULT_APP_NAME, "unknown", "", expireAtMillis, expireAtMillis >= nowMs);
        }
        String[] pipeParts = member.split("\\|", 3);
        if (pipeParts.length == 3) {
            return new WorkerNodeInfo(pipeParts[0], pipeParts[1], pipeParts[2], expireAtMillis, expireAtMillis >= nowMs);
        }
        // Backward-compatible parse for legacy "workerId:host:port" members
        int firstColon = member.indexOf(':');
        if (firstColon > 0 && firstColon < member.length() - 1) {
            return new WorkerNodeInfo(
                    SchedulerRouting.DEFAULT_APP_NAME,
                    member.substring(0, firstColon),
                    member.substring(firstColon + 1),
                    expireAtMillis,
                    expireAtMillis >= nowMs);
        }
        return new WorkerNodeInfo(SchedulerRouting.DEFAULT_APP_NAME, member, "", expireAtMillis, expireAtMillis >= nowMs);
    }

    public String getAppName() {
        return appName;
    }

    public void setAppName(String appName) {
        this.appName = appName;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }

    public String getAddress() {
        return address;
    }

    public void setAddress(String address) {
        this.address = address;
    }

    public long getExpireAtMillis() {
        return expireAtMillis;
    }

    public void setExpireAtMillis(long expireAtMillis) {
        this.expireAtMillis = expireAtMillis;
    }

    public boolean isAlive() {
        return alive;
    }

    public void setAlive(boolean alive) {
        this.alive = alive;
    }
}
