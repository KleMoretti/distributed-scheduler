package com.example.scheduler.common.dto;

public class CallbackFrame {

    public enum FrameType {
        HEARTBEAT,
        PROGRESS,
        FINAL
    }

    private FrameType frameType;
    private Long logId;
    private Long jobId;
    private String workerId;
    private Integer status;
    private Integer attempt;
    private Integer shardIndex;
    private Integer shardTotal;
    private Long startTimeMillis;
    private Long endTimeMillis;
    private String message;

    public CallbackFrame() {
    }

    public static CallbackFrame heartbeat(String workerId) {
        CallbackFrame frame = new CallbackFrame();
        frame.setFrameType(FrameType.HEARTBEAT);
        frame.setWorkerId(workerId);
        frame.setEndTimeMillis(System.currentTimeMillis());
        return frame;
    }

    public static CallbackFrame progress(Long logId,
                                         Long jobId,
                                         String workerId,
                                         int status,
                                         int attempt,
                                         int shardIndex,
                                         int shardTotal,
                                         long startTimeMillis,
                                         String message) {
        CallbackFrame frame = new CallbackFrame();
        frame.setFrameType(FrameType.PROGRESS);
        frame.setLogId(logId);
        frame.setJobId(jobId);
        frame.setWorkerId(workerId);
        frame.setStatus(status);
        frame.setAttempt(attempt);
        frame.setShardIndex(shardIndex);
        frame.setShardTotal(shardTotal);
        frame.setStartTimeMillis(startTimeMillis);
        frame.setEndTimeMillis(System.currentTimeMillis());
        frame.setMessage(message);
        return frame;
    }

    public static CallbackFrame finalResult(Long logId,
                                            Long jobId,
                                            String workerId,
                                            int status,
                                            int attempt,
                                            int shardIndex,
                                            int shardTotal,
                                            long startTimeMillis,
                                            long endTimeMillis,
                                            String message) {
        CallbackFrame frame = new CallbackFrame();
        frame.setFrameType(FrameType.FINAL);
        frame.setLogId(logId);
        frame.setJobId(jobId);
        frame.setWorkerId(workerId);
        frame.setStatus(status);
        frame.setAttempt(attempt);
        frame.setShardIndex(shardIndex);
        frame.setShardTotal(shardTotal);
        frame.setStartTimeMillis(startTimeMillis);
        frame.setEndTimeMillis(endTimeMillis);
        frame.setMessage(message);
        return frame;
    }

    public FrameType getFrameType() {
        return frameType;
    }

    public void setFrameType(FrameType frameType) {
        this.frameType = frameType;
    }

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

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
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

    public Long getStartTimeMillis() {
        return startTimeMillis;
    }

    public void setStartTimeMillis(Long startTimeMillis) {
        this.startTimeMillis = startTimeMillis;
    }

    public Long getEndTimeMillis() {
        return endTimeMillis;
    }

    public void setEndTimeMillis(Long endTimeMillis) {
        this.endTimeMillis = endTimeMillis;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }
}
