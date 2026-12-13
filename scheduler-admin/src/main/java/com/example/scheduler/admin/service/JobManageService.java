package com.example.scheduler.admin.service;

import com.example.scheduler.admin.dto.UpdateJobBasicRequest;
import com.example.scheduler.admin.entity.JobInfo;
import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.constant.MisfireStrategy;
import com.example.scheduler.common.constant.OutboxStatus;
import com.example.scheduler.common.constant.SchedulerRouting;
import com.example.scheduler.common.dto.JobMessage;
import com.example.scheduler.common.util.CronUtils;
import com.example.scheduler.common.util.JacksonUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

@Service
public class JobManageService {

    private final JdbcTemplate jdbcTemplate;
    private final String rabbitExchange;
    private final String rabbitRouteKey;

    public JobManageService(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, "scheduler.job.exchange", "scheduler.job.route");
    }

    @Autowired
    public JobManageService(JdbcTemplate jdbcTemplate,
                            @Value("${scheduler.rabbit.exchange:scheduler.job.exchange}") String rabbitExchange,
                            @Value("${scheduler.rabbit.route-key:scheduler.job.route}") String rabbitRouteKey) {
        this.jdbcTemplate = jdbcTemplate;
        this.rabbitExchange = rabbitExchange;
        this.rabbitRouteKey = rabbitRouteKey;
    }

    @Transactional
    public Long create(JobInfo jobInfo) {
        CronUtils.validate(jobInfo.getCron());
        String appName = SchedulerRouting.normalizeAppName(jobInfo.getAppName());
        int shardTotal = jobInfo.getShardTotal() == null || jobInfo.getShardTotal() < 1 ? 1 : jobInfo.getShardTotal();
        int status = jobInfo.getStatus() == null ? 0 : jobInfo.getStatus();
        int retryCount = jobInfo.getRetryCount() == null ? 0 : Math.max(0, jobInfo.getRetryCount());
        int timeout = jobInfo.getTimeout() == null ? 0 : Math.max(0, jobInfo.getTimeout());
        String param = jobInfo.getParam() == null ? "" : jobInfo.getParam();
        String misfireStrategy = MisfireStrategy.fromString(jobInfo.getMisfireStrategy()).name();

        long nowMs = System.currentTimeMillis();
        long nextTriggerTime = status == 1 ? CronUtils.nextTriggerTimeMillis(jobInfo.getCron(), nowMs) : 0L;
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.now());

        String sql = "INSERT INTO job_info("
                + "job_name, app_name, cron, handler_name, param, status, retry_count, timeout, shard_total, "
                + "next_trigger_time, misfire_strategy, create_time, update_time"
                + ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)";

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, jobInfo.getJobName());
            ps.setString(2, appName);
            ps.setString(3, jobInfo.getCron().trim());
            ps.setString(4, jobInfo.getHandlerName());
            ps.setString(5, param);
            ps.setInt(6, status);
            ps.setInt(7, retryCount);
            ps.setInt(8, timeout);
            ps.setInt(9, shardTotal);
            ps.setLong(10, nextTriggerTime);
            ps.setString(11, misfireStrategy);
            ps.setTimestamp(12, nowTs);
            ps.setTimestamp(13, nowTs);
            return ps;
        }, keyHolder);

        Number generatedKey = keyHolder.getKey();
        if (generatedKey == null) {
            throw new IllegalStateException("Failed to obtain generated key for job_info");
        }
        return generatedKey.longValue();
    }

    public List<JobInfo> list() {
        return list(null);
    }

    public List<JobInfo> list(String appName) {
        String baseSql = "SELECT id, job_name, app_name, cron, handler_name, param, status, retry_count, timeout, "
                + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time FROM job_info";
        if (appName != null && !appName.isBlank()) {
            String normalized = SchedulerRouting.normalizeAppName(appName);
            return jdbcTemplate.query(baseSql + " WHERE app_name = ? ORDER BY id DESC", this::mapJobInfo, normalized);
        }
        return jdbcTemplate.query(baseSql + " ORDER BY id DESC", this::mapJobInfo);
    }

    @Transactional
    public int updateStatus(Long id, int status) {
        if (status != 0 && status != 1) {
            throw new IllegalArgumentException("status must be 0 (stopped) or 1 (running)");
        }
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.now());
        if (status == 0) {
            return jdbcTemplate.update(
                    "UPDATE job_info SET status = 0, next_trigger_time = 0, update_time = ? WHERE id = ?",
                    nowTs, id);
        }

        List<String> crons = jdbcTemplate.queryForList(
                "SELECT cron FROM job_info WHERE id = ?", String.class, id);
        if (crons.isEmpty()) {
            return 0;
        }
        long nextTriggerTime = CronUtils.nextTriggerTimeMillis(crons.get(0), System.currentTimeMillis());
        return jdbcTemplate.update(
                "UPDATE job_info SET status = 1, next_trigger_time = ?, update_time = ? WHERE id = ?",
                nextTriggerTime, nowTs, id);
    }

    @Transactional
    public int updateCron(Long id, String cron) {
        CronUtils.validate(cron);
        List<Integer> statuses = jdbcTemplate.queryForList(
                "SELECT status FROM job_info WHERE id = ?", Integer.class, id);
        if (statuses.isEmpty()) {
            return 0;
        }
        int currentStatus = statuses.get(0) == null ? 0 : statuses.get(0);
        long nextTriggerTime = currentStatus == 1
                ? CronUtils.nextTriggerTimeMillis(cron, System.currentTimeMillis())
                : 0L;
        return jdbcTemplate.update(
                "UPDATE job_info SET cron = ?, next_trigger_time = ?, update_time = ? WHERE id = ?",
                cron.trim(), nextTriggerTime, Timestamp.valueOf(LocalDateTime.now()), id);
    }

    @Transactional
    public int updateBasicInfo(Long id, UpdateJobBasicRequest request) {
        String misfireStrategy = MisfireStrategy.fromString(request.getMisfireStrategy()).name();
        if (request.getAppName() != null && !request.getAppName().isBlank()) {
            String appName = SchedulerRouting.normalizeAppName(request.getAppName());
            return jdbcTemplate.update(
                    "UPDATE job_info SET job_name = ?, app_name = ?, handler_name = ?, param = ?, retry_count = ?, "
                            + "timeout = ?, shard_total = ?, misfire_strategy = ?, update_time = ? WHERE id = ?",
                    request.getJobName(),
                    appName,
                    request.getHandlerName(),
                    request.getParam() == null ? "" : request.getParam(),
                    request.getRetryCount(),
                    request.getTimeout(),
                    request.getShardTotal(),
                    misfireStrategy,
                    Timestamp.valueOf(LocalDateTime.now()),
                    id);
        }
        return jdbcTemplate.update(
                "UPDATE job_info SET job_name = ?, handler_name = ?, param = ?, retry_count = ?, timeout = ?, "
                        + "shard_total = ?, misfire_strategy = ?, update_time = ? WHERE id = ?",
                request.getJobName(),
                request.getHandlerName(),
                request.getParam() == null ? "" : request.getParam(),
                request.getRetryCount(),
                request.getTimeout(),
                request.getShardTotal(),
                misfireStrategy,
                Timestamp.valueOf(LocalDateTime.now()),
                id);
    }

    /**
     * Triggers an immediate one-off execution by inserting WAITING job_log + INIT job_outbox rows
     * without mutating job_info.next_trigger_time. Works for both stopped and running jobs and
     * preserves the job's regular Cron schedule intact.
     *
     * @return number of shard executions enqueued (0 if job does not exist)
     */
    @Transactional
    public int triggerNow(Long id) {
        List<JobInfo> jobs = jdbcTemplate.query(
                "SELECT id, job_name, app_name, cron, handler_name, param, status, retry_count, timeout, "
                        + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time "
                        + "FROM job_info WHERE id = ?",
                this::mapJobInfo,
                id);
        if (jobs.isEmpty()) {
            return 0;
        }
        JobInfo job = jobs.get(0);
        String appName = SchedulerRouting.normalizeAppName(job.getAppName());
        String routingKey = SchedulerRouting.jobRoutingKey(rabbitRouteKey, appName);
        int shardTotal = job.getShardTotal() == null || job.getShardTotal() < 1 ? 1 : job.getShardTotal();
        int maxRetry = job.getRetryCount() == null ? 0 : Math.max(0, job.getRetryCount());
        int timeout = job.getTimeout() == null ? 0 : Math.max(0, job.getTimeout());
        String param = job.getParam() == null ? "" : job.getParam();

        long nowMs = System.currentTimeMillis();
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault()));

        String insertLogSql = "INSERT INTO job_log("
                + "job_id, app_name, shard_index, shard_total, attempt, trigger_time, start_time_ms, "
                + "heartbeat_time_ms, status, version"
                + ") VALUES(?,?,?,?,0,?,0,0,?,0)";

        for (int shardIndex = 0; shardIndex < shardTotal; shardIndex++) {
            final int currentShard = shardIndex;
            KeyHolder keyHolder = new GeneratedKeyHolder();
            jdbcTemplate.update(connection -> {
                PreparedStatement ps = connection.prepareStatement(insertLogSql, Statement.RETURN_GENERATED_KEYS);
                ps.setLong(1, job.getId());
                ps.setString(2, appName);
                ps.setInt(3, currentShard);
                ps.setInt(4, shardTotal);
                ps.setLong(5, nowMs);
                ps.setInt(6, JobLogStatus.WAITING);
                return ps;
            }, keyHolder);

            Number generatedLogId = keyHolder.getKey();
            if (generatedLogId == null) {
                throw new IllegalStateException("Failed to obtain generated key for manual trigger job_log");
            }
            long logId = generatedLogId.longValue();
            JobMessage msg = new JobMessage(
                    logId,
                    job.getId(),
                    appName,
                    job.getHandlerName(),
                    param,
                    timeout,
                    maxRetry,
                    0,
                    currentShard,
                    shardTotal,
                    nowMs);
            String payload = JacksonUtil.toJson(msg);

            jdbcTemplate.update(
                    "INSERT INTO job_outbox(log_id, exchange, routing_key, payload, status, retry_count, "
                            + "next_retry_time, create_time, update_time) VALUES(?,?,?,?,?,0,?,?,?)",
                    logId,
                    rabbitExchange,
                    routingKey,
                    payload,
                    OutboxStatus.INIT,
                    nowMs,
                    nowTs,
                    nowTs);
        }
        return shardTotal;
    }

    @Transactional
    public int delete(Long id) {
        return jdbcTemplate.update("DELETE FROM job_info WHERE id = ?", id);
    }

    private JobInfo mapJobInfo(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        JobInfo jobInfo = new JobInfo();
        jobInfo.setId(rs.getLong("id"));
        jobInfo.setJobName(rs.getString("job_name"));
        jobInfo.setAppName(rs.getString("app_name"));
        jobInfo.setCron(rs.getString("cron"));
        jobInfo.setHandlerName(rs.getString("handler_name"));
        jobInfo.setParam(rs.getString("param"));
        jobInfo.setStatus(rs.getInt("status"));
        jobInfo.setRetryCount(rs.getInt("retry_count"));
        jobInfo.setTimeout(rs.getInt("timeout"));
        jobInfo.setShardTotal(rs.getInt("shard_total"));
        jobInfo.setNextTriggerTime(rs.getLong("next_trigger_time"));
        jobInfo.setMisfireStrategy(rs.getString("misfire_strategy"));
        Timestamp createTime = rs.getTimestamp("create_time");
        Timestamp updateTime = rs.getTimestamp("update_time");
        jobInfo.setCreateTime(createTime == null ? null : createTime.toLocalDateTime());
        jobInfo.setUpdateTime(updateTime == null ? null : updateTime.toLocalDateTime());
        return jobInfo;
    }
}
