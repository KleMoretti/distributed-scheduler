package com.example.scheduler.core.outbox;

import com.example.scheduler.common.constant.OutboxStatus;
import com.example.scheduler.core.config.SchedulerEngineProperties;
import com.example.scheduler.core.producer.JobProducer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Service
public class OutboxRelayService {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayService.class);
    private static final long BASE_BACKOFF_MS = 5_000L;
    private static final long MAX_BACKOFF_MS = 60_000L;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final OutboxService outboxService;
    private final JobProducer jobProducer;
    private final SchedulerEngineProperties properties;
    private final Counter relayedCounter;
    private final Counter deadCounter;

    public OutboxRelayService(JdbcTemplate jdbcTemplate,
                              OutboxService outboxService,
                              JobProducer jobProducer,
                              SchedulerEngineProperties properties) {
        this(jdbcTemplate, null, outboxService, jobProducer, properties, null);
    }

    @Autowired
    public OutboxRelayService(JdbcTemplate jdbcTemplate,
                              PlatformTransactionManager transactionManager,
                              OutboxService outboxService,
                              JobProducer jobProducer,
                              SchedulerEngineProperties properties,
                              @Autowired(required = false) MeterRegistry meterRegistry) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        this.outboxService = outboxService;
        this.jobProducer = jobProducer;
        this.properties = properties;
        this.relayedCounter = meterRegistry == null ? null : meterRegistry.counter("scheduler.outbox.relayed.total");
        this.deadCounter = meterRegistry == null ? null : meterRegistry.counter("scheduler.outbox.dead.total");
    }

    @Scheduled(fixedDelayString = "${scheduler.engine.outbox-relay-interval-ms:2000}")
    public void scheduledRelay() {
        if (!properties.isEnabled()) {
            return;
        }
        relayDueRecords(System.currentTimeMillis());
    }

    /**
     * Atomically claims due INIT outbox rows using MySQL 8 FOR UPDATE SKIP LOCKED when a
     * TransactionManager is active (preventing multi-Core hot-row contention), then dispatches
     * claimed messages after commit.
     */
    public int relayDueRecords(long nowMs) {
        List<OutboxRecord> claimed = transactionTemplate != null
                ? claimBatchSkipLocked(nowMs)
                : claimBatchOptimistic(nowMs);

        for (OutboxRecord record : claimed) {
            jobProducer.sendOutbox(record);
            if (relayedCounter != null) {
                relayedCounter.increment();
            }
        }
        return claimed.size();
    }

    private List<OutboxRecord> claimBatchSkipLocked(long nowMs) {
        List<OutboxRecord> result = transactionTemplate.execute(status -> {
            List<RelayRow> rows = jdbcTemplate.query(
                    "SELECT id, log_id, exchange, routing_key, payload, retry_count "
                            + "FROM job_outbox WHERE status = ? AND next_retry_time <= ? "
                            + "ORDER BY next_retry_time ASC LIMIT ? FOR UPDATE SKIP LOCKED",
                    (rs, rowNum) -> new RelayRow(
                            rs.getLong("id"),
                            rs.getLong("log_id"),
                            rs.getString("exchange"),
                            rs.getString("routing_key"),
                            rs.getString("payload"),
                            rs.getInt("retry_count")),
                    OutboxStatus.INIT,
                    nowMs,
                    Math.max(1, properties.getOutboxBatchSize()));

            if (rows.isEmpty()) {
                return Collections.emptyList();
            }

            Timestamp nowTs = Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault()));
            List<RelayRow> deadRows = new ArrayList<>();
            List<ClaimUpdate> claimUpdates = new ArrayList<>();
            List<OutboxRecord> claimedRecords = new ArrayList<>();

            for (RelayRow row : rows) {
                if (row.retryCount() >= properties.getOutboxMaxRetry()) {
                    deadRows.add(row);
                    continue;
                }
                long nextRetryTime = nowMs + computeBackoffMs(row.retryCount());
                claimUpdates.add(new ClaimUpdate(row.id(), nextRetryTime));
                claimedRecords.add(new OutboxRecord(
                        row.id(),
                        row.logId(),
                        row.exchange(),
                        row.routingKey(),
                        row.payload(),
                        nowMs));
            }

            if (!deadRows.isEmpty()) {
                jdbcTemplate.batchUpdate(
                        "UPDATE job_outbox SET status = ?, update_time = ? WHERE id = ? AND status = ?",
                        new BatchPreparedStatementSetter() {
                            @Override
                            public void setValues(PreparedStatement ps, int i) throws SQLException {
                                ps.setInt(1, OutboxStatus.DEAD);
                                ps.setTimestamp(2, nowTs);
                                ps.setLong(3, deadRows.get(i).id());
                                ps.setInt(4, OutboxStatus.INIT);
                            }

                            @Override
                            public int getBatchSize() {
                                return deadRows.size();
                            }
                        });
                for (RelayRow dead : deadRows) {
                    if (deadCounter != null) {
                        deadCounter.increment();
                    }
                    log.error("Outbox record moved to DEAD after {} retries: outboxId={}, logId={}",
                            dead.retryCount(), dead.id(), dead.logId());
                }
            }

            if (!claimUpdates.isEmpty()) {
                jdbcTemplate.batchUpdate(
                        "UPDATE job_outbox SET retry_count = retry_count + 1, next_retry_time = ?, update_time = ? "
                                + "WHERE id = ? AND status = ?",
                        new BatchPreparedStatementSetter() {
                            @Override
                            public void setValues(PreparedStatement ps, int i) throws SQLException {
                                ClaimUpdate u = claimUpdates.get(i);
                                ps.setLong(1, u.nextRetryTime());
                                ps.setTimestamp(2, nowTs);
                                ps.setLong(3, u.id());
                                ps.setInt(4, OutboxStatus.INIT);
                            }

                            @Override
                            public int getBatchSize() {
                                return claimUpdates.size();
                            }
                        });
            }

            return claimedRecords;
        });
        return result == null ? Collections.emptyList() : result;
    }

    private List<OutboxRecord> claimBatchOptimistic(long nowMs) {
        List<RelayRow> rows = jdbcTemplate.query(
                "SELECT id, log_id, exchange, routing_key, payload, retry_count "
                        + "FROM job_outbox WHERE status = ? AND next_retry_time <= ? "
                        + "ORDER BY next_retry_time ASC LIMIT ?",
                (rs, rowNum) -> new RelayRow(
                        rs.getLong("id"),
                        rs.getLong("log_id"),
                        rs.getString("exchange"),
                        rs.getString("routing_key"),
                        rs.getString("payload"),
                        rs.getInt("retry_count")),
                OutboxStatus.INIT,
                nowMs,
                Math.max(1, properties.getOutboxBatchSize()));

        List<OutboxRecord> claimed = new ArrayList<>();
        for (RelayRow row : rows) {
            if (row.retryCount() >= properties.getOutboxMaxRetry()) {
                int marked = outboxService.markDead(row.id(), row.retryCount());
                if (marked > 0) {
                    if (deadCounter != null) {
                        deadCounter.increment();
                    }
                    log.error("Outbox record moved to DEAD after {} retries: outboxId={}, logId={}",
                            row.retryCount(), row.id(), row.logId());
                }
                continue;
            }
            long nextRetryTime = nowMs + computeBackoffMs(row.retryCount());
            if (outboxService.claimForRelay(row.id(), row.retryCount(), nextRetryTime)) {
                claimed.add(new OutboxRecord(
                        row.id(), row.logId(), row.exchange(), row.routingKey(), row.payload(), nowMs));
            }
        }
        return claimed;
    }

    static long computeBackoffMs(int retryCount) {
        int shift = Math.min(Math.max(0, retryCount), 4);
        return Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * (1L << shift));
    }

    private record RelayRow(long id, long logId, String exchange, String routingKey, String payload, int retryCount) {
    }

    private record ClaimUpdate(long id, long nextRetryTime) {
    }
}
