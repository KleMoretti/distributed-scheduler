package com.example.scheduler.api;

import java.time.LocalDateTime;
import java.util.function.Consumer;

public class JobContext {

    private Long logId;
    private Long jobId;
    private String workerId;
    private LocalDateTime startTime;
    private Integer timeoutSeconds;
    private Integer attempt;
    private Integer shardIndex;
    private Integer shardTotal;
    private Consumer<String> progressReporter = msg -> {
    };

    public Long getLogId() {
        return logId;
    }

    public void setLogId(Long logId) {
        this.logId = logId;
    }

    public Long getJobId() {
        return jobId;
    }

    public void setJobId(Long jobId) {
        this.jobId = jobId;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }

    public LocalDateTime getStartTime() {
        return startTime;
    }

    public void setStartTime(LocalDateTime startTime) {
        this.startTime = startTime;
    }

    public Integer getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(Integer timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public Integer getAttempt() {
        return attempt;
    }

    public void setAttempt(Integer attempt) {
        this.attempt = attempt;
    }

    public Integer getShardIndex() {
        return shardIndex;
    }

    public void setShardIndex(Integer shardIndex) {
        this.shardIndex = shardIndex;
    }

    public Integer getShardTotal() {
        return shardTotal;
    }

    public void setShardTotal(Integer shardTotal) {
        this.shardTotal = shardTotal;
    }

    public void setProgressReporter(Consumer<String> progressReporter) {
        this.progressReporter = progressReporter != null ? progressReporter : msg -> {
        };
    }

    public void reportProgress(String message) {
        if (message != null && !message.isBlank()) {
            progressReporter.accept(message);
        }
    }
}
