package com.example.scheduler.core.engine;

import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.constant.OutboxStatus;
import com.example.scheduler.common.dto.JobMessage;
import com.example.scheduler.core.config.SchedulerEngineProperties;
import com.example.scheduler.core.outbox.OutboxRecord;
import com.example.scheduler.core.outbox.OutboxService;
import com.example.scheduler.core.producer.JobProducer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

@Service
public class ZombieJobReaper {

    private static final Logger log = LoggerFactory.getLogger(ZombieJobReaper.class);
    private static final long DEFAULT_UNBOUNDED_TIMEOUT_MS = 60_000L;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final OutboxService outboxService;
    private final JobProducer jobProducer;
    private final SchedulerEngineProperties properties;

    public ZombieJobReaper(JdbcTemplate jdbcTemplate,
                           PlatformTransactionManager transactionManager,
                           OutboxService outboxService,
                           JobProducer jobProducer,
                           SchedulerEngineProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.outboxService = outboxService;
        this.jobProducer = jobProducer;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${scheduler.engine.zombie-reap-interval-ms:15000}")
    public void scheduledReap() {
        if (!properties.isEnabled()) {
            return;
        }
        reapOnce(System.currentTimeMillis());
    }

    public ReapSummary reapOnce(long nowMs) {
        int reapedRunning = reapStaleRunningLogs(nowMs);
        int reapedWaiting = reapOrphanWaitingLogs(nowMs);
        if (reapedRunning > 0 || reapedWaiting > 0) {
            log.warn("ZombieJobReaper recovered {} stale RUNNING log(s) and {} orphan WAITING log(s)",
                    reapedRunning, reapedWaiting);
        }
        return new ReapSummary(reapedRunning, reapedWaiting);
    }

    private int reapStaleRunningLogs(long nowMs) {
        long graceMs = Math.max(1_000L, properties.getZombieGracePeriodMs());
        long earliestCandidate = nowMs - graceMs;

        List<StaleRunningRow> candidates = jdbcTemplate.query(
                "SELECT l.id, l.job_id, l.attempt, l.shard_index, l.shard_total, l.start_time_ms, "
                        + "j.handler_name, j.param, j.timeout, j.retry_count "
                        + "FROM job_log l LEFT JOIN job_info j ON l.job_id = j.id "
                        + "WHERE l.status = ? AND l.start_time_ms > 0 AND l.start_time_ms <= ? "
                        + "ORDER BY l.start_time_ms ASC LIMIT 200",
                (rs, rowNum) -> new StaleRunningRow(
                        rs.getLong("id"),
                        rs.getLong("job_id"),
                        rs.getInt("attempt"),
                        rs.getInt("shard_index"),
                        rs.getInt("shard_total"),
                        rs.getLong("start_time_ms"),
                        rs.getString("handler_name"),
                        rs.getString("param"),
                        rs.getObject("timeout") == null ? 0 : rs.getInt("timeout"),
                        rs.getObject("retry_count") == null ? 0 : rs.getInt("retry_count")),
                JobLogStatus.RUNNING,
                earliestCandidate);

        int count = 0;
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault()));

        for (StaleRunningRow row : candidates) {
            long effectiveTimeoutMs = row.timeoutSeconds() > 0
                    ? row.timeoutSeconds() * 1000L
                    : DEFAULT_UNBOUNDED_TIMEOUT_MS;
            if (nowMs - row.startTimeMs() < effectiveTimeoutMs + graceMs) {
                continue;
            }

            boolean canRetry = row.handlerName() != null && row.attempt() < row.maxRetry();
            if (canRetry) {
                int nextAttempt = row.attempt() + 1;
                OutboxRecord recoveryOutbox = transactionTemplate.execute(status -> {
                    int updated = jdbcTemplate.update(
                            "UPDATE job_log SET status = ?, attempt = ?, trigger_time = ?, end_time = ?, "
                                    + "message = ?, version = version + 1 "
                                    + "WHERE id = ? AND status = ? AND attempt = ?",
                            JobLogStatus.WAITING,
                            nextAttempt,
                            nowMs,
                            nowTs,
                            "Reaped zombie RUNNING task (worker lost), requeued attempt #" + nextAttempt,
                            row.logId(),
                            JobLogStatus.RUNNING,
                            row.attempt());
                    if (updated == 0) {
                        return null;
                    }
                    JobMessage retryMsg = new JobMessage(
                            row.logId(),
                            row.jobId(),
                            row.handlerName(),
                            row.param() == null ? "" : row.param(),
                            row.timeoutSeconds(),
                            row.maxRetry(),
                            nextAttempt,
                            row.shardIndex(),
                            Math.max(1, row.shardTotal()),
                            nowMs);
                    return outboxService.upsertOutboxForRecovery(retryMsg, nowMs);
                });

                if (recoveryOutbox != null) {
                    jobProducer.sendOutbox(recoveryOutbox);
                    count++;
                }
            } else {
                int updated = jdbcTemplate.update(
                        "UPDATE job_log SET status = ?, end_time = ?, message = ?, version = version + 1 "
                                + "WHERE id = ? AND status = ? AND attempt = ?",
                        JobLogStatus.ABORTED,
                        nowTs,
                        "Reaped zombie RUNNING task (worker lost, retry budget exhausted)",
                        row.logId(),
                        JobLogStatus.RUNNING,
                        row.attempt());
                if (updated > 0) {
                    count++;
                }
            }
        }
        return count;
    }

    private int reapOrphanWaitingLogs(long nowMs) {
        long waitingGraceMs = Math.max(5_000L, properties.getWaitingOrphanGraceMs());
        long cutoff = nowMs - waitingGraceMs;

        List<Long> orphanIds = jdbcTemplate.queryForList(
                "SELECT l.id FROM job_log l "
                        + "WHERE l.status = ? AND l.trigger_time > 0 AND l.trigger_time <= ? "
                        + "AND NOT EXISTS (SELECT 1 FROM job_outbox o WHERE o.log_id = l.id AND o.status = ?) "
                        + "ORDER BY l.trigger_time ASC LIMIT 200",
                Long.class,
                JobLogStatus.WAITING,
                cutoff,
                OutboxStatus.INIT);

        int count = 0;
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault()));
        for (Long logId : orphanIds) {
            int updated = jdbcTemplate.update(
                    "UPDATE job_log SET status = ?, end_time = ?, message = ?, version = version + 1 "
                            + "WHERE id = ? AND status = ?",
                    JobLogStatus.ABORTED,
                    nowTs,
                    "Reaped orphan WAITING task (no pending outbox and never claimed)",
                    logId,
                    JobLogStatus.WAITING);
            if (updated > 0) {
                count++;
            }
        }
        return count;
    }

    private record StaleRunningRow(long logId,
                                   long jobId,
                                   int attempt,
                                   int shardIndex,
                                   int shardTotal,
                                   long startTimeMs,
                                   String handlerName,
                                   String param,
                                   int timeoutSeconds,
                                   int maxRetry) {
    }

    public record ReapSummary(int reapedRunning, int reapedWaiting) {
    }
}
