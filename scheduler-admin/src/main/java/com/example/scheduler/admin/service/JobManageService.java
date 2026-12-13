package com.example.scheduler.admin.service;

import com.example.scheduler.admin.dto.UpdateJobBasicRequest;
import com.example.scheduler.admin.entity.JobInfo;
import com.example.scheduler.common.constant.MisfireStrategy;
import com.example.scheduler.common.util.CronUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

@Service
public class JobManageService {

    private final JdbcTemplate jdbcTemplate;

    public JobManageService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public Long create(JobInfo jobInfo) {
        CronUtils.validate(jobInfo.getCron());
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
                + "job_name, cron, handler_name, param, status, retry_count, timeout, shard_total, "
                + "next_trigger_time, misfire_strategy, create_time, update_time"
                + ") VALUES(?,?,?,?,?,?,?,?,?,?,?,?)";

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, jobInfo.getJobName());
            ps.setString(2, jobInfo.getCron().trim());
            ps.setString(3, jobInfo.getHandlerName());
            ps.setString(4, param);
            ps.setInt(5, status);
            ps.setInt(6, retryCount);
            ps.setInt(7, timeout);
            ps.setInt(8, shardTotal);
            ps.setLong(9, nextTriggerTime);
            ps.setString(10, misfireStrategy);
            ps.setTimestamp(11, nowTs);
            ps.setTimestamp(12, nowTs);
            return ps;
        }, keyHolder);

        Number generatedKey = keyHolder.getKey();
        if (generatedKey == null) {
            throw new IllegalStateException("Failed to obtain generated key for job_info");
        }
        return generatedKey.longValue();
    }

    public List<JobInfo> list() {
        return jdbcTemplate.query(
                "SELECT id, job_name, cron, handler_name, param, status, retry_count, timeout, shard_total, "
                        + "next_trigger_time, misfire_strategy, create_time, update_time "
                        + "FROM job_info ORDER BY id DESC",
                (rs, rowNum) -> {
                    JobInfo jobInfo = new JobInfo();
                    jobInfo.setId(rs.getLong("id"));
                    jobInfo.setJobName(rs.getString("job_name"));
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
                });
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

    @Transactional
    public int triggerNow(Long id) {
        return jdbcTemplate.update(
                "UPDATE job_info SET next_trigger_time = ?, update_time = ? WHERE id = ? AND status = 1",
                System.currentTimeMillis(),
                Timestamp.valueOf(LocalDateTime.now()),
                id);
    }

    @Transactional
    public int delete(Long id) {
        return jdbcTemplate.update("DELETE FROM job_info WHERE id = ?", id);
    }
}
