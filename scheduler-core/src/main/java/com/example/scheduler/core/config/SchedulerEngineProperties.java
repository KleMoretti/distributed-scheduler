package com.example.scheduler.core.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "scheduler.engine")
public class SchedulerEngineProperties {

    private boolean enabled = true;
    private long preReadIntervalMs = 1_000L;
    private long preReadWindowMs = 5_000L;
    private int preReadBatchSize = 500;
    private long misfireThresholdMs = 5_000L;
    private long wheelTickMs = 100L;
    private int wheelTicksPerWheel = 60;
    private long outboxRelayIntervalMs = 2_000L;
    private int outboxMaxRetry = 8;
    private int outboxBatchSize = 200;
    private long zombieReapIntervalMs = 15_000L;
    private long zombieGracePeriodMs = 30_000L;
    private long unboundedLeaseGraceMs = 45_000L;
    private long waitingOrphanGraceMs = 60_000L;
    private boolean retentionEnabled = true;
    private long retentionIntervalMs = 3_600_000L;
    private int logRetentionDays = 30;
    private int outboxRetentionDays = 7;
    private int retentionBatchSize = 1_000;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getPreReadIntervalMs() {
        return preReadIntervalMs;
    }

    public void setPreReadIntervalMs(long preReadIntervalMs) {
        this.preReadIntervalMs = preReadIntervalMs;
    }

    public long getPreReadWindowMs() {
        return preReadWindowMs;
    }

    public void setPreReadWindowMs(long preReadWindowMs) {
        this.preReadWindowMs = preReadWindowMs;
    }

    public int getPreReadBatchSize() {
        return preReadBatchSize;
    }

    public void setPreReadBatchSize(int preReadBatchSize) {
        this.preReadBatchSize = preReadBatchSize;
    }

    public long getMisfireThresholdMs() {
        return misfireThresholdMs;
    }

    public void setMisfireThresholdMs(long misfireThresholdMs) {
        this.misfireThresholdMs = misfireThresholdMs;
    }

    public long getWheelTickMs() {
        return wheelTickMs;
    }

    public void setWheelTickMs(long wheelTickMs) {
        this.wheelTickMs = wheelTickMs;
    }

    public int getWheelTicksPerWheel() {
        return wheelTicksPerWheel;
    }

    public void setWheelTicksPerWheel(int wheelTicksPerWheel) {
        this.wheelTicksPerWheel = wheelTicksPerWheel;
    }

    public long getOutboxRelayIntervalMs() {
        return outboxRelayIntervalMs;
    }

    public void setOutboxRelayIntervalMs(long outboxRelayIntervalMs) {
        this.outboxRelayIntervalMs = outboxRelayIntervalMs;
    }

    public int getOutboxMaxRetry() {
        return outboxMaxRetry;
    }

    public void setOutboxMaxRetry(int outboxMaxRetry) {
        this.outboxMaxRetry = outboxMaxRetry;
    }

    public int getOutboxBatchSize() {
        return outboxBatchSize;
    }

    public void setOutboxBatchSize(int outboxBatchSize) {
        this.outboxBatchSize = outboxBatchSize;
    }

    public long getZombieReapIntervalMs() {
        return zombieReapIntervalMs;
    }

    public void setZombieReapIntervalMs(long zombieReapIntervalMs) {
        this.zombieReapIntervalMs = zombieReapIntervalMs;
    }

    public long getZombieGracePeriodMs() {
        return zombieGracePeriodMs;
    }

    public void setZombieGracePeriodMs(long zombieGracePeriodMs) {
        this.zombieGracePeriodMs = zombieGracePeriodMs;
    }

    public long getWaitingOrphanGraceMs() {
        return waitingOrphanGraceMs;
    }

    public void setWaitingOrphanGraceMs(long waitingOrphanGraceMs) {
        this.waitingOrphanGraceMs = waitingOrphanGraceMs;
    }

    public long getUnboundedLeaseGraceMs() {
        return unboundedLeaseGraceMs;
    }

    public void setUnboundedLeaseGraceMs(long unboundedLeaseGraceMs) {
        this.unboundedLeaseGraceMs = unboundedLeaseGraceMs;
    }

    public boolean isRetentionEnabled() {
        return retentionEnabled;
    }

    public void setRetentionEnabled(boolean retentionEnabled) {
        this.retentionEnabled = retentionEnabled;
    }

    public long getRetentionIntervalMs() {
        return retentionIntervalMs;
    }

    public void setRetentionIntervalMs(long retentionIntervalMs) {
        this.retentionIntervalMs = retentionIntervalMs;
    }

    public int getLogRetentionDays() {
        return logRetentionDays;
    }

    public void setLogRetentionDays(int logRetentionDays) {
        this.logRetentionDays = logRetentionDays;
    }

    public int getOutboxRetentionDays() {
        return outboxRetentionDays;
    }

    public void setOutboxRetentionDays(int outboxRetentionDays) {
        this.outboxRetentionDays = outboxRetentionDays;
    }

    public int getRetentionBatchSize() {
        return retentionBatchSize;
    }

    public void setRetentionBatchSize(int retentionBatchSize) {
        this.retentionBatchSize = retentionBatchSize;
    }
}
