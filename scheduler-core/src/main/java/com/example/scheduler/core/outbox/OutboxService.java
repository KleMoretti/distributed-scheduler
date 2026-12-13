package com.example.scheduler.core.outbox;

import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.constant.OutboxStatus;
import com.example.scheduler.common.constant.SchedulerRouting;
import com.example.scheduler.common.dto.JobMessage;
import com.example.scheduler.common.util.JacksonUtil;
import com.example.scheduler.core.config.SchedulerRabbitProperties;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Service
public class OutboxService {

    private static final long INITIAL_RELAY_GRACE_MS = 5_000L;

    private final JdbcTemplate jdbcTemplate;
    private final SchedulerRabbitProperties rabbitProperties;

    public OutboxService(JdbcTemplate jdbcTemplate, SchedulerRabbitProperties rabbitProperties) {
        this.jdbcTemplate = jdbcTemplate;
        this.rabbitProperties = rabbitProperties;
    }

    /**
     * Must be invoked inside an active DB transaction alongside job_info.next_trigger_time updates.
     * Persists WAITING job_log rows and matching INIT job_outbox rows atomically in batches.
     */
    public List<OutboxRecord> createLogsAndOutboxInTransaction(List<ScheduledTrigger> triggers, long nowMs) {
        if (triggers == null || triggers.isEmpty()) {
            return Collections.emptyList();
        }

        List<ShardSpec> shards = new ArrayList<>();
        for (ScheduledTrigger trigger : triggers) {
            int shardTotal = Math.max(1, trigger.shardTotal());
            for (int shardIndex = 0; shardIndex < shardTotal; shardIndex++) {
                shards.add(new ShardSpec(trigger, shardIndex, shardTotal));
            }
        }

        List<Long> logIds = batchInsertJobLogs(shards);
        if (logIds.size() != shards.size()) {
            throw new IllegalStateException("Expected " + shards.size() + " job_log IDs, got " + logIds.size());
        }

        List<PendingOutbox> pending = new ArrayList<>(shards.size());
        String exchange = rabbitProperties.getExchange();
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault()));

        for (int i = 0; i < shards.size(); i++) {
            ShardSpec spec = shards.get(i);
            long logId = logIds.get(i);
            String appName = SchedulerRouting.normalizeAppName(spec.trigger().appName());
            String routingKey = SchedulerRouting.jobRoutingKey(rabbitProperties.getRouteKey(), appName);
            JobMessage msg = new JobMessage(
                    logId,
                    spec.trigger().jobId(),
                    appName,
                    spec.trigger().handlerName(),
                    spec.trigger().param(),
                    spec.trigger().timeoutSeconds(),
                    spec.trigger().maxRetry(),
                    0,
                    spec.shardIndex(),
                    spec.shardTotal(),
                    spec.trigger().scheduledTimeMillis());
            String payload = JacksonUtil.toJson(msg);
            // Allow time-wheel scheduled triggers to fire naturally before relay takes over on crash
            long nextRetryTime = Math.max(nowMs, spec.trigger().scheduledTimeMillis()) + INITIAL_RELAY_GRACE_MS;
            pending.add(new PendingOutbox(logId, exchange, routingKey, payload, nextRetryTime,
                    spec.trigger().scheduledTimeMillis()));
        }

        List<Long> outboxIds = batchInsertOutboxRows(pending, nowTs);
        if (outboxIds.size() != pending.size()) {
            throw new IllegalStateException("Expected " + pending.size() + " job_outbox IDs, got " + outboxIds.size());
        }

        List<OutboxRecord> records = new ArrayList<>(pending.size());
        for (int i = 0; i < pending.size(); i++) {
            PendingOutbox p = pending.get(i);
            records.add(new OutboxRecord(
                    outboxIds.get(i),
                    p.logId(),
                    p.exchange(),
                    p.routingKey(),
                    p.payload(),
                    p.triggerTimeMillis()));
        }
        return records;
    }

    public int markSent(long outboxId) {
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.now());
        return jdbcTemplate.update(
                "UPDATE job_outbox SET status = ?, update_time = ? WHERE id = ? AND status = ?",
                OutboxStatus.SENT, nowTs, outboxId, OutboxStatus.INIT);
    }

    public int markDead(long outboxId, int expectedRetryCount) {
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.now());
        return jdbcTemplate.update(
                "UPDATE job_outbox SET status = ?, update_time = ? WHERE id = ? AND status = ? AND retry_count = ?",
                OutboxStatus.DEAD, nowTs, outboxId, OutboxStatus.INIT, expectedRetryCount);
    }

    public boolean claimForRelay(long outboxId, int expectedRetryCount, long nextRetryTimeMs) {
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.now());
        int updated = jdbcTemplate.update(
                "UPDATE job_outbox SET retry_count = retry_count + 1, next_retry_time = ?, update_time = ? "
                        + "WHERE id = ? AND status = ? AND retry_count = ?",
                nextRetryTimeMs, nowTs, outboxId, OutboxStatus.INIT, expectedRetryCount);
        return updated > 0;
    }

    /**
     * Re-enqueues a recovered zombie log into job_outbox (resets existing outbox row back to INIT).
     */
    public OutboxRecord upsertOutboxForRecovery(JobMessage message, long nowMs) {
        String exchange = rabbitProperties.getExchange();
        String routingKey = SchedulerRouting.jobRoutingKey(rabbitProperties.getRouteKey(), message.getAppName());
        String payload = JacksonUtil.toJson(message);
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault()));
        long nextRetryTime = nowMs + INITIAL_RELAY_GRACE_MS;

        int updated = jdbcTemplate.update(
                "UPDATE job_outbox SET exchange = ?, routing_key = ?, payload = ?, status = ?, "
                        + "retry_count = 0, next_retry_time = ?, update_time = ? WHERE log_id = ?",
                exchange, routingKey, payload, OutboxStatus.INIT, nextRetryTime, nowTs, message.getLogId());

        Long outboxId;
        if (updated > 0) {
            outboxId = jdbcTemplate.queryForObject(
                    "SELECT id FROM job_outbox WHERE log_id = ?", Long.class, message.getLogId());
        } else {
            PendingOutbox pending = new PendingOutbox(
                    message.getLogId(), exchange, routingKey, payload, nextRetryTime, message.getTriggerTimeMillis());
            outboxId = batchInsertOutboxRows(List.of(pending), nowTs).get(0);
        }
        return new OutboxRecord(outboxId == null ? -1L : outboxId, message.getLogId(),
                exchange, routingKey, payload, message.getTriggerTimeMillis());
    }

    private List<Long> batchInsertJobLogs(List<ShardSpec> shards) {
        String sql = "INSERT INTO job_log("
                + "job_id, app_name, shard_index, shard_total, attempt, trigger_time, start_time_ms, heartbeat_time_ms, status, version"
                + ") VALUES(?,?,?,?,0,?,0,0,?,0)";

        return jdbcTemplate.execute((ConnectionCallback<List<Long>>) connection -> {
            List<Long> ids = new ArrayList<>(shards.size());
            try (PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (ShardSpec spec : shards) {
                    ps.setLong(1, spec.trigger().jobId());
                    ps.setString(2, SchedulerRouting.normalizeAppName(spec.trigger().appName()));
                    ps.setInt(3, spec.shardIndex());
                    ps.setInt(4, spec.shardTotal());
                    ps.setLong(5, spec.trigger().scheduledTimeMillis());
                    ps.setInt(6, JobLogStatus.WAITING);
                    ps.addBatch();
                }
                ps.executeBatch();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    while (rs.next()) {
                        ids.add(rs.getLong(1));
                    }
                }
            }
            return ids;
        });
    }

    private List<Long> batchInsertOutboxRows(List<PendingOutbox> pending, Timestamp nowTs) {
        String sql = "INSERT INTO job_outbox("
                + "log_id, exchange, routing_key, payload, status, retry_count, next_retry_time, create_time, update_time"
                + ") VALUES(?,?,?,?,?,0,?,?,?)";

        return jdbcTemplate.execute((ConnectionCallback<List<Long>>) connection -> {
            List<Long> ids = new ArrayList<>(pending.size());
            try (PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                for (PendingOutbox item : pending) {
                    ps.setLong(1, item.logId());
                    ps.setString(2, item.exchange());
                    ps.setString(3, item.routingKey());
                    ps.setString(4, item.payload());
                    ps.setInt(5, OutboxStatus.INIT);
                    ps.setLong(6, item.nextRetryTime());
                    ps.setTimestamp(7, nowTs);
                    ps.setTimestamp(8, nowTs);
                    ps.addBatch();
                }
                ps.executeBatch();
                try (ResultSet rs = ps.getGeneratedKeys()) {
                    while (rs.next()) {
                        ids.add(rs.getLong(1));
                    }
                }
            }
            return ids;
        });
    }

    private record ShardSpec(ScheduledTrigger trigger, int shardIndex, int shardTotal) {
    }

    private record PendingOutbox(long logId,
                                 String exchange,
                                 String routingKey,
                                 String payload,
                                 long nextRetryTime,
                                 long triggerTimeMillis) {
    }
}
