package com.example.scheduler.core.outbox;

import com.example.scheduler.common.constant.OutboxStatus;
import com.example.scheduler.core.config.SchedulerEngineProperties;
import com.example.scheduler.core.producer.JobProducer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class OutboxRelayService {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelayService.class);
    private static final long BASE_BACKOFF_MS = 5_000L;
    private static final long MAX_BACKOFF_MS = 60_000L;

    private final JdbcTemplate jdbcTemplate;
    private final OutboxService outboxService;
    private final JobProducer jobProducer;
    private final SchedulerEngineProperties properties;

    public OutboxRelayService(JdbcTemplate jdbcTemplate,
                              OutboxService outboxService,
                              JobProducer jobProducer,
                              SchedulerEngineProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.outboxService = outboxService;
        this.jobProducer = jobProducer;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${scheduler.engine.outbox-relay-interval-ms:5000}")
    public void scheduledRelay() {
        if (!properties.isEnabled()) {
            return;
        }
        relayDueRecords(System.currentTimeMillis());
    }

    public int relayDueRecords(long nowMs) {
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

        int relayed = 0;
        for (RelayRow row : rows) {
            if (row.retryCount() >= properties.getOutboxMaxRetry()) {
                int marked = outboxService.markDead(row.id(), row.retryCount());
                if (marked > 0) {
                    log.error("Outbox record moved to DEAD after {} retries: outboxId={}, logId={}",
                            row.retryCount(), row.id(), row.logId());
                }
                continue;
            }

            long backoffMs = computeBackoffMs(row.retryCount());
            long nextRetryTime = nowMs + backoffMs;
            if (!outboxService.claimForRelay(row.id(), row.retryCount(), nextRetryTime)) {
                continue;
            }

            jobProducer.sendOutbox(new OutboxRecord(
                    row.id(),
                    row.logId(),
                    row.exchange(),
                    row.routingKey(),
                    row.payload(),
                    nowMs));
            relayed++;
        }
        return relayed;
    }

    static long computeBackoffMs(int retryCount) {
        int shift = Math.min(Math.max(0, retryCount), 4);
        return Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS * (1L << shift));
    }

    private record RelayRow(long id, long logId, String exchange, String routingKey, String payload, int retryCount) {
    }
}
