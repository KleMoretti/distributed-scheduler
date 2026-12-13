package com.example.scheduler.admin.service;

import com.example.scheduler.admin.dto.PageResult;
import com.example.scheduler.admin.entity.JobLog;
import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.constant.SchedulerRouting;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Service
public class JobLogService {

    private final JdbcTemplate jdbcTemplate;

    public JobLogService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public PageResult<JobLog> page(Long jobId,
                                   Integer status,
                                   LocalDateTime startTime,
                                   LocalDateTime endTime,
                                   int page,
                                   int size) {
        return page(jobId, null, status, startTime, endTime, page, size);
    }

    public PageResult<JobLog> page(Long jobId,
                                   String appName,
                                   Integer status,
                                   LocalDateTime startTime,
                                   LocalDateTime endTime,
                                   int page,
                                   int size) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 200);
        int offset = (safePage - 1) * safeSize;

        StringBuilder whereSql = new StringBuilder(" WHERE 1=1 ");
        List<Object> args = new ArrayList<>();

        if (jobId != null) {
            whereSql.append(" AND job_id = ? ");
            args.add(jobId);
        }
        if (appName != null && !appName.isBlank()) {
            whereSql.append(" AND app_name = ? ");
            args.add(SchedulerRouting.normalizeAppName(appName));
        }
        if (status != null) {
            whereSql.append(" AND status = ? ");
            args.add(status);
        }
        if (startTime != null) {
            whereSql.append(" AND start_time >= ? ");
            args.add(Timestamp.valueOf(startTime));
        }
        if (endTime != null) {
            whereSql.append(" AND start_time <= ? ");
            args.add(Timestamp.valueOf(endTime));
        }

        String countSql = "SELECT COUNT(1) FROM job_log" + whereSql;
        Long total = jdbcTemplate.queryForObject(countSql, Long.class, args.toArray());

        List<Object> queryArgs = new ArrayList<>(args);
        queryArgs.add(safeSize);
        queryArgs.add(offset);

        String listSql = "SELECT id, job_id, app_name, worker, shard_index, shard_total, attempt, trigger_time, "
                + "start_time, start_time_ms, heartbeat_time_ms, end_time, status, version, message FROM job_log"
                + whereSql
                + " ORDER BY id DESC LIMIT ? OFFSET ?";

        List<JobLog> records = jdbcTemplate.query(listSql, (rs, rowNum) -> {
            JobLog log = new JobLog();
            log.setId(rs.getLong("id"));
            log.setJobId(rs.getLong("job_id"));
            log.setAppName(rs.getString("app_name"));
            log.setWorker(rs.getString("worker"));
            log.setShardIndex(rs.getInt("shard_index"));
            log.setShardTotal(rs.getInt("shard_total"));
            log.setAttempt(rs.getInt("attempt"));
            log.setTriggerTime(rs.getLong("trigger_time"));
            Timestamp start = rs.getTimestamp("start_time");
            Timestamp end = rs.getTimestamp("end_time");
            log.setStartTime(start == null ? null : start.toLocalDateTime());
            log.setStartTimeMs(rs.getLong("start_time_ms"));
            log.setHeartbeatTimeMs(rs.getLong("heartbeat_time_ms"));
            log.setEndTime(end == null ? null : end.toLocalDateTime());
            int statusCode = rs.getInt("status");
            log.setStatus(statusCode);
            log.setStatusLabel(JobLogStatus.labelOf(statusCode));
            log.setVersion(rs.getInt("version"));
            log.setMessage(rs.getString("message"));
            return log;
        }, queryArgs.toArray());

        PageResult<JobLog> result = new PageResult<>();
        result.setTotal(total == null ? 0 : total);
        result.setPage(safePage);
        result.setSize(safeSize);
        result.setRecords(records);
        return result;
    }
}
