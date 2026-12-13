package com.example.scheduler.common.dto;

public class JobMessage {

    private Long logId;
    private Long jobId;
    private String appName = "default";
    private String handlerName;
    private String param;
    private Integer timeoutSeconds;
    private Integer maxRetry;
    private Integer attempt;
    private Integer shardIndex;
    private Integer shardTotal;
    private Long triggerTimeMillis;

    public JobMessage() {
    }

    public JobMessage(Long logId,
                      Long jobId,
                      String handlerName,
                      String param,
                      Integer timeoutSeconds,
                      Integer maxRetry,
                      Integer attempt,
                      Integer shardIndex,
                      Integer shardTotal,
                      Long triggerTimeMillis) {
        this(logId, jobId, "default", handlerName, param, timeoutSeconds, maxRetry, attempt,
                shardIndex, shardTotal, triggerTimeMillis);
    }

    public JobMessage(Long logId,
                      Long jobId,
                      String appName,
                      String handlerName,
                      String param,
                      Integer timeoutSeconds,
                      Integer maxRetry,
                      Integer attempt,
                      Integer shardIndex,
                      Integer shardTotal,
                      Long triggerTimeMillis) {
        this.logId = logId;
        this.jobId = jobId;
        this.appName = (appName == null || appName.isBlank()) ? "default" : appName.trim();
        this.handlerName = handlerName;
        this.param = param;
        this.timeoutSeconds = timeoutSeconds;
        this.maxRetry = maxRetry;
        this.attempt = attempt;
        this.shardIndex = shardIndex;
        this.shardTotal = shardTotal;
        this.triggerTimeMillis = triggerTimeMillis;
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

    public String getAppName() {
        return appName == null || appName.isBlank() ? "default" : appName;
    }

    public void setAppName(String appName) {
        this.appName = (appName == null || appName.isBlank()) ? "default" : appName.trim();
    }

    public String getHandlerName() {
        return handlerName;
    }

    public void setHandlerName(String handlerName) {
        this.handlerName = handlerName;
    }

    public String getParam() {
        return param;
    }

    public void setParam(String param) {
        this.param = param;
    }

    public Integer getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(Integer timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public Integer getMaxRetry() {
        return maxRetry;
    }

    public void setMaxRetry(Integer maxRetry) {
        this.maxRetry = maxRetry;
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

    public Long getTriggerTimeMillis() {
        return triggerTimeMillis;
    }

    public void setTriggerTimeMillis(Long triggerTimeMillis) {
        this.triggerTimeMillis = triggerTimeMillis;
    }
}
