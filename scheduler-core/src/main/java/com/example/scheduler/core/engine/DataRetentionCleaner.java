package com.example.scheduler.core.engine;

import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.constant.OutboxStatus;
import com.example.scheduler.core.config.SchedulerEngineProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.Collectors;

@Service
public class DataRetentionCleaner {

    private static final Logger log = LoggerFactory.getLogger(DataRetentionCleaner.class);
    private static final int MAX_BATCHES_PER_RUN = 50;

    private final JdbcTemplate jdbcTemplate;
    private final SchedulerEngineProperties properties;
    private final Counter deletedLogsCounter;
    private final Counter deletedOutboxCounter;

    public DataRetentionCleaner(JdbcTemplate jdbcTemplate, SchedulerEngineProperties properties) {
        this(jdbcTemplate, properties, null);
    }

    @Autowired
    public DataRetentionCleaner(JdbcTemplate jdbcTemplate,
                                SchedulerEngineProperties properties,
                                @Autowired(required = false) MeterRegistry meterRegistry) {
        this.jdbcTemplate = jdbcTemplate;
        this.properties = properties;
        this.deletedLogsCounter = meterRegistry == null ? null : meterRegistry.counter("scheduler.retention.deleted.logs.total");
        this.deletedOutboxCounter = meterRegistry == null ? null : meterRegistry.counter("scheduler.retention.deleted.outbox.total");
    }

    @Scheduled(fixedDelayString = "${scheduler.engine.retention-interval-ms:3600000}", initialDelay = 60_000L)
    public void scheduledCleanup() {
        if (!properties.isEnabled() || !properties.isRetentionEnabled()) {
            return;
        }
        cleanupOnce(System.currentTimeMillis());
    }

    public CleanupSummary cleanupOnce(long nowMs) {
        int batchSize = Math.max(100, properties.getRetentionBatchSize());
        int deletedLogs = 0;
        int deletedOutbox = 0;

        if (properties.getLogRetentionDays() > 0) {
            long logCutoffMs = nowMs - properties.getLogRetentionDays() * 86_400_000L;
            Timestamp logCutoff = Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(logCutoffMs), ZoneId.systemDefault()));
            deletedLogs = deleteTerminalLogsInBatches(logCutoff, batchSize);
        }

        if (properties.getOutboxRetentionDays() > 0) {
            long outboxCutoffMs = nowMs - properties.getOutboxRetentionDays() * 86_400_000L;
            Timestamp outboxCutoff = Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(outboxCutoffMs), ZoneId.systemDefault()));
            deletedOutbox = deleteTerminalOutboxInBatches(outboxCutoff, batchSize);
        }

        if (deletedLogs > 0 || deletedOutbox > 0) {
            log.info("DataRetentionCleaner purged {} terminal job_log row(s) and {} terminal job_outbox row(s)",
                    deletedLogs, deletedOutbox);
        }
        if (deletedLogs > 0 && deletedLogsCounter != null) {
            deletedLogsCounter.increment(deletedLogs);
        }
        if (deletedOutbox > 0 && deletedOutboxCounter != null) {
            deletedOutboxCounter.increment(deletedOutbox);
        }
        return new CleanupSummary(deletedLogs, deletedOutbox);
    }

    private int deleteTerminalLogsInBatches(Timestamp cutoff, int batchSize) {
        int totalDeleted = 0;
        for (int round = 0; round < MAX_BATCHES_PER_RUN; round++) {
            List<Long> ids = jdbcTemplate.queryForList(
                    "SELECT id FROM job_log WHERE status IN (?,?,?,?) AND end_time IS NOT NULL AND end_time < ? "
                            + "ORDER BY id ASC LIMIT ?",
                    Long.class,
                    JobLogStatus.SUCCESS,
                    JobLogStatus.FAILED,
                    JobLogStatus.TIMEOUT_KILLED,
                    JobLogStatus.ABORTED,
                    cutoff,
                    batchSize);
            if (ids.isEmpty()) {
                break;
            }
            totalDeleted += deleteByIds("job_log", ids);
            if (ids.size() < batchSize) {
                break;
            }
        }
        return totalDeleted;
    }

    private int deleteTerminalOutboxInBatches(Timestamp cutoff, int batchSize) {
        int totalDeleted = 0;
        for (int round = 0; round < MAX_BATCHES_PER_RUN; round++) {
            List<Long> ids = jdbcTemplate.queryForList(
                    "SELECT id FROM job_outbox WHERE status IN (?,?) AND update_time IS NOT NULL AND update_time < ? "
                            + "ORDER BY id ASC LIMIT ?",
                    Long.class,
                    OutboxStatus.SENT,
                    OutboxStatus.DEAD,
                    cutoff,
                    batchSize);
            if (ids.isEmpty()) {
                break;
            }
            totalDeleted += deleteByIds("job_outbox", ids);
            if (ids.size() < batchSize) {
                break;
            }
        }
        return totalDeleted;
    }

    private int deleteByIds(String table, List<Long> ids) {
        String placeholders = ids.stream().map(id -> "?").collect(Collectors.joining(","));
        return jdbcTemplate.update("DELETE FROM " + table + " WHERE id IN (" + placeholders + ")", ids.toArray());
    }

    public record CleanupSummary(int deletedLogs, int deletedOutbox) {
    }
}
