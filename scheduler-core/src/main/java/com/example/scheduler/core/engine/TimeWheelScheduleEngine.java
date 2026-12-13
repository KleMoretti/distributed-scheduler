package com.example.scheduler.core.engine;

import com.example.scheduler.common.constant.MisfireStrategy;
import com.example.scheduler.common.constant.SchedulerRouting;
import com.example.scheduler.common.util.CronUtils;
import com.example.scheduler.core.config.SchedulerEngineProperties;
import com.example.scheduler.core.outbox.OutboxRecord;
import com.example.scheduler.core.outbox.OutboxService;
import com.example.scheduler.core.outbox.ScheduledTrigger;
import com.example.scheduler.core.producer.JobProducer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.util.HashedWheelTimer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Component
public class TimeWheelScheduleEngine implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(TimeWheelScheduleEngine.class);
    private static final int MAX_TRIGGERS_PER_JOB_PER_WINDOW = 10;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final OutboxService outboxService;
    private final JobProducer jobProducer;
    private final SchedulerEngineProperties properties;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong totalDispatched = new AtomicLong(0);
    private final Counter dispatchCounter;
    private final DistributionSummary triggerLagSummary;

    private HashedWheelTimer timeWheel;
    private ScheduledExecutorService preReadExecutor;

    public TimeWheelScheduleEngine(JdbcTemplate jdbcTemplate,
                                   PlatformTransactionManager transactionManager,
                                   OutboxService outboxService,
                                   JobProducer jobProducer,
                                   SchedulerEngineProperties properties) {
        this(jdbcTemplate, transactionManager, outboxService, jobProducer, properties, null);
    }

    @Autowired
    public TimeWheelScheduleEngine(JdbcTemplate jdbcTemplate,
                                   PlatformTransactionManager transactionManager,
                                   OutboxService outboxService,
                                   JobProducer jobProducer,
                                   SchedulerEngineProperties properties,
                                   @Autowired(required = false) MeterRegistry meterRegistry) {
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.outboxService = outboxService;
        this.jobProducer = jobProducer;
        this.properties = properties;
        this.dispatchCounter = meterRegistry == null ? null : meterRegistry.counter("scheduler.dispatch.total");
        this.triggerLagSummary = meterRegistry == null ? null : DistributionSummary.builder("scheduler.dispatch.trigger_lag_ms")
                .baseUnit("milliseconds")
                .register(meterRegistry);
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        ensureTimeWheelStarted();
        if (properties.isEnabled()) {
            preReadExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "scheduler-preread-loop");
                t.setDaemon(true);
                return t;
            });
            long interval = Math.max(100L, properties.getPreReadIntervalMs());
            preReadExecutor.scheduleWithFixedDelay(this::safePreReadTick, 500L, interval, TimeUnit.MILLISECONDS);
            log.info("TimeWheelScheduleEngine started (preReadInterval={}ms, window={}ms, batchSize={}, wheelTick={}ms)",
                    interval, properties.getPreReadWindowMs(), properties.getPreReadBatchSize(),
                    properties.getWheelTickMs());
        }
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (preReadExecutor != null) {
            preReadExecutor.shutdownNow();
            preReadExecutor = null;
        }
        if (timeWheel != null) {
            timeWheel.stop();
            timeWheel = null;
        }
        log.info("TimeWheelScheduleEngine stopped");
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    private void safePreReadTick() {
        try {
            preReadOnce(System.currentTimeMillis());
        } catch (Exception ex) {
            log.error("PreRead loop iteration failed", ex);
        }
    }

    /**
     * Atomically claims due jobs via MySQL 8 FOR UPDATE SKIP LOCKED, advances next_trigger_time,
     * persists WAITING job_log + INIT job_outbox rows in one local transaction, and schedules
     * post-commit delivery on HashedWheelTimer (or immediately if already due).
     */
    public List<OutboxRecord> preReadOnce(long nowMs) {
        ensureTimeWheelStarted();
        long windowEnd = nowMs + Math.max(1_000L, properties.getPreReadWindowMs());
        long misfireThreshold = Math.max(1_000L, properties.getMisfireThresholdMs());
        int batchSize = Math.max(1, properties.getPreReadBatchSize());

        List<OutboxRecord> committedOutbox = transactionTemplate.execute(status -> {
            List<DueJobRow> rows = jdbcTemplate.query(
                    "SELECT id, app_name, cron, handler_name, param, retry_count, timeout, shard_total, "
                            + "next_trigger_time, misfire_strategy "
                            + "FROM job_info "
                            + "WHERE status = 1 AND next_trigger_time > 0 AND next_trigger_time <= ? "
                            + "ORDER BY next_trigger_time ASC LIMIT ? "
                            + "FOR UPDATE SKIP LOCKED",
                    (rs, rowNum) -> new DueJobRow(
                            rs.getLong("id"),
                            rs.getString("app_name"),
                            rs.getString("cron"),
                            rs.getString("handler_name"),
                            rs.getString("param"),
                            rs.getInt("retry_count"),
                            rs.getInt("timeout"),
                            rs.getInt("shard_total"),
                            rs.getLong("next_trigger_time"),
                            rs.getString("misfire_strategy")),
                    windowEnd,
                    batchSize);

            if (rows.isEmpty()) {
                return Collections.emptyList();
            }

            List<ScheduledTrigger> triggers = new ArrayList<>();
            List<JobNextTriggerUpdate> updates = new ArrayList<>(rows.size());

            for (DueJobRow job : rows) {
                try {
                    long cursor = job.nextTriggerTime();
                    if (nowMs > cursor + misfireThreshold) {
                        MisfireStrategy strategy = MisfireStrategy.fromString(job.misfireStrategy());
                        if (strategy == MisfireStrategy.FIRE_ONCE) {
                            triggers.add(toTrigger(job, nowMs));
                        }
                        cursor = CronUtils.nextTriggerTimeMillis(job.cron(), nowMs);
                    }

                    int collected = 0;
                    while (cursor <= windowEnd && collected < MAX_TRIGGERS_PER_JOB_PER_WINDOW) {
                        triggers.add(toTrigger(job, cursor));
                        cursor = CronUtils.nextTriggerTimeMillis(job.cron(), cursor);
                        collected++;
                    }
                    if (cursor <= windowEnd) {
                        cursor = CronUtils.nextTriggerTimeMillis(job.cron(), windowEnd);
                    }
                    updates.add(new JobNextTriggerUpdate(job.id(), cursor));
                } catch (Exception ex) {
                    log.error("Invalid cron for jobId={}, disabling next_trigger_time: cron={}",
                            job.id(), job.cron(), ex);
                    updates.add(new JobNextTriggerUpdate(job.id(), 0L));
                }
            }

            batchUpdateNextTriggerTime(updates, nowMs);
            return outboxService.createLogsAndOutboxInTransaction(triggers, nowMs);
        });

        if (committedOutbox == null || committedOutbox.isEmpty()) {
            return Collections.emptyList();
        }

        // Transaction is now committed: dispatch due items immediately or schedule future ones on HashedWheelTimer
        long dispatchNow = System.currentTimeMillis();
        for (OutboxRecord record : committedOutbox) {
            long delayMs = record.triggerTimeMillis() - dispatchNow;
            if (delayMs <= 0L) {
                dispatchRecord(record);
            } else {
                HashedWheelTimer wheel = this.timeWheel;
                if (wheel != null) {
                    wheel.newTimeout(timeout -> {
                        if (!timeout.isCancelled()) {
                            dispatchRecord(record);
                        }
                    }, delayMs, TimeUnit.MILLISECONDS);
                } else {
                    dispatchRecord(record);
                }
            }
        }
        return committedOutbox;
    }

    private void dispatchRecord(OutboxRecord record) {
        jobProducer.sendOutbox(record);
        totalDispatched.incrementAndGet();
        if (dispatchCounter != null) {
            dispatchCounter.increment();
        }
        if (triggerLagSummary != null && record.triggerTimeMillis() > 0) {
            long lagMs = Math.max(0L, System.currentTimeMillis() - record.triggerTimeMillis());
            triggerLagSummary.record(lagMs);
        }
    }

    public long getTotalDispatched() {
        return totalDispatched.get();
    }

    private synchronized void ensureTimeWheelStarted() {
        if (timeWheel == null) {
            long tickMs = Math.max(10L, properties.getWheelTickMs());
            int ticksPerWheel = Math.max(16, properties.getWheelTicksPerWheel());
            timeWheel = new HashedWheelTimer(
                    r -> {
                        Thread t = new Thread(r, "scheduler-time-wheel");
                        t.setDaemon(true);
                        return t;
                    },
                    tickMs,
                    TimeUnit.MILLISECONDS,
                    ticksPerWheel);
        }
    }

    private ScheduledTrigger toTrigger(DueJobRow job, long scheduledMs) {
        return new ScheduledTrigger(
                job.id(),
                SchedulerRouting.normalizeAppName(job.appName()),
                job.handlerName(),
                job.param() == null ? "" : job.param(),
                Math.max(0, job.timeout()),
                Math.max(0, job.retryCount()),
                Math.max(1, job.shardTotal()),
                scheduledMs);
    }

    private void batchUpdateNextTriggerTime(List<JobNextTriggerUpdate> updates, long nowMs) {
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault()));
        jdbcTemplate.batchUpdate(
                "UPDATE job_info SET next_trigger_time = ?, update_time = ? WHERE id = ?",
                new BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(PreparedStatement ps, int i) throws SQLException {
                        JobNextTriggerUpdate u = updates.get(i);
                        ps.setLong(1, u.nextTriggerTime());
                        ps.setTimestamp(2, nowTs);
                        ps.setLong(3, u.jobId());
                    }

                    @Override
                    public int getBatchSize() {
                        return updates.size();
                    }
                });
    }

    private record DueJobRow(long id,
                             String appName,
                             String cron,
                             String handlerName,
                             String param,
                             int retryCount,
                             int timeout,
                             int shardTotal,
                             long nextTriggerTime,
                             String misfireStrategy) {
    }

    private record JobNextTriggerUpdate(long jobId, long nextTriggerTime) {
    }
}
