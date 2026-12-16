package com.example.scheduler.core.engine;

import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.constant.OutboxStatus;
import com.example.scheduler.core.config.SchedulerEngineProperties;
import com.example.scheduler.core.config.SchedulerRabbitProperties;
import com.example.scheduler.core.outbox.OutboxRecord;
import com.example.scheduler.core.outbox.OutboxRelayService;
import com.example.scheduler.core.outbox.OutboxService;
import com.example.scheduler.core.producer.JobProducer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class OutboxAndTimeWheelEngineTest {

    private JdbcTemplate jdbcTemplate;
    private DataSourceTransactionManager txManager;
    private OutboxService outboxService;
    private SchedulerEngineProperties engineProperties;
    private RabbitTemplate rabbitTemplate;
    private JobProducer jobProducer;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:core_test_" + System.nanoTime() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa",
                "");
        jdbcTemplate = new JdbcTemplate(ds);
        txManager = new DataSourceTransactionManager(ds);

        String schema = Files.readString(Path.of("../sql/schema.sql"));
        for (String stmt : schema.split(";")) {
            if (!stmt.isBlank()) {
                jdbcTemplate.execute(stmt);
            }
        }

        SchedulerRabbitProperties rabbitProps = new SchedulerRabbitProperties();
        outboxService = new OutboxService(jdbcTemplate, rabbitProps);

        engineProperties = new SchedulerEngineProperties();
        engineProperties.setEnabled(false);
        engineProperties.setPreReadWindowMs(5_000L);
        engineProperties.setPreReadBatchSize(500);
        engineProperties.setMisfireThresholdMs(5_000L);
        engineProperties.setWheelTickMs(50L);
        engineProperties.setOutboxMaxRetry(3);
        engineProperties.setZombieGracePeriodMs(5_000L);
        engineProperties.setWaitingOrphanGraceMs(10_000L);

        rabbitTemplate = mock(RabbitTemplate.class);
        jobProducer = new JobProducer(rabbitTemplate, outboxService);
    }

    private void stubRabbitAck(Set<String> publishedOutboxIds, AtomicBoolean brokerHealthy) {
        doAnswer(invocation -> {
            CorrelationData cd = invocation.getArgument(3);
            if (!brokerHealthy.get()) {
                throw new RuntimeException("Simulated RabbitMQ outage");
            }
            publishedOutboxIds.add(cd.getId());
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(), anyString(), any(CorrelationData.class));
    }

    private static String cronFarFrom(long nowMs) {
        LocalDateTime dt = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault());
        int targetMinute = (dt.getMinute() + 30) % 60;
        return String.format("0 %d * * * *", targetMinute);
    }

    @Test
    void dualCoreInstancesCompeteFor500JobsWithSkipLockedAndZeroDuplicates() throws Exception {
        Set<String> published = ConcurrentHashMap.newKeySet();
        stubRabbitAck(published, new AtomicBoolean(true));

        long now = System.currentTimeMillis();
        String cron = cronFarFrom(now);
        Timestamp ts = Timestamp.valueOf(LocalDateTime.now());
        for (int i = 0; i < 500; i++) {
            jdbcTemplate.update(
                    "INSERT INTO job_info(job_name, cron, handler_name, param, status, retry_count, timeout, "
                            + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time) "
                            + "VALUES(?,?,?,?,1,0,10,1,?,'FIRE_ONCE',?,?)",
                    "job-" + i, cron, "emailJob", "p-" + i, now - 500, ts, ts);
        }

        TimeWheelScheduleEngine core1 = new TimeWheelScheduleEngine(
                jdbcTemplate, txManager, outboxService, jobProducer, engineProperties);
        TimeWheelScheduleEngine core2 = new TimeWheelScheduleEngine(
                jdbcTemplate, txManager, outboxService, jobProducer, engineProperties);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Future<List<OutboxRecord>> f1 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return core1.preReadOnce(now);
            });
            Future<List<OutboxRecord>> f2 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return core2.preReadOnce(now);
            });

            ready.await(3, TimeUnit.SECONDS);
            go.countDown();

            int totalClaimed = f1.get(10, TimeUnit.SECONDS).size() + f2.get(10, TimeUnit.SECONDS).size();
            // Run one follow-up sweep in case SKIP LOCKED left any batch remainder
            totalClaimed += core1.preReadOnce(now).size();

            assertThat(totalClaimed).isEqualTo(500);
            Long logCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM job_log", Long.class);
            Long sentOutboxCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM job_outbox WHERE status = ?", Long.class, OutboxStatus.SENT);
            assertThat(logCount).isEqualTo(500L);
            assertThat(sentOutboxCount).isEqualTo(500L);
            assertThat(published).hasSize(500);

            // Disabling all jobs stops any future triggering immediately without HTTP sync
            jdbcTemplate.update("UPDATE job_info SET status = 0, next_trigger_time = 0");
            assertThat(core1.preReadOnce(now + 120_000L)).isEmpty();
            assertThat(core2.preReadOnce(now + 120_000L)).isEmpty();
        } finally {
            core1.stop();
            core2.stop();
            pool.shutdownNow();
        }
    }

    @Test
    void futureWindowJobIsPersistedBeforeCommitAndDispatchedOnTimeWheel() {
        Set<String> published = ConcurrentHashMap.newKeySet();
        stubRabbitAck(published, new AtomicBoolean(true));

        long now = System.currentTimeMillis();
        long scheduledAt = now + 450L;
        Timestamp ts = Timestamp.valueOf(LocalDateTime.now());
        jdbcTemplate.update(
                "INSERT INTO job_info(job_name, cron, handler_name, param, status, retry_count, timeout, "
                        + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time) "
                        + "VALUES('wheel-job',?,'emailJob','',1,0,10,2,?,'FIRE_ONCE',?,?)",
                cronFarFrom(now), scheduledAt, ts, ts);

        TimeWheelScheduleEngine engine = new TimeWheelScheduleEngine(
                jdbcTemplate, txManager, outboxService, jobProducer, engineProperties);
        try {
            List<OutboxRecord> outboxRecords = engine.preReadOnce(now);
            assertThat(outboxRecords).hasSize(2);

            // Immediately after preRead, DB already durably holds WAITING logs & INIT outbox rows (crash-safe)
            Long initCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM job_outbox WHERE status = ?", Long.class, OutboxStatus.INIT);
            assertThat(initCount).isEqualTo(2L);
            assertThat(published).isEmpty();

            // Time wheel fires on schedule and marks outbox SENT via confirm callback
            Awaitility.await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                assertThat(published).hasSize(2);
                Long sentCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM job_outbox WHERE status = ?", Long.class, OutboxStatus.SENT);
                assertThat(sentCount).isEqualTo(2L);
            });
        } finally {
            engine.stop();
        }
    }

    @Test
    void outboxRelayRecoversAfterBrokerOutageAndMarksDeadAfterMaxRetries() {
        Set<String> published = ConcurrentHashMap.newKeySet();
        AtomicBoolean brokerHealthy = new AtomicBoolean(false);
        stubRabbitAck(published, brokerHealthy);

        long now = System.currentTimeMillis();
        Timestamp ts = Timestamp.valueOf(LocalDateTime.now());
        jdbcTemplate.update(
                "INSERT INTO job_info(job_name, cron, handler_name, param, status, retry_count, timeout, "
                        + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time) "
                        + "VALUES('outage-job',?,'emailJob','',1,0,10,1,?,'FIRE_ONCE',?,?)",
                cronFarFrom(now), now - 100L, ts, ts);

        TimeWheelScheduleEngine engine = new TimeWheelScheduleEngine(
                jdbcTemplate, txManager, outboxService, jobProducer, engineProperties);
        OutboxRelayService relayService = new OutboxRelayService(
                jdbcTemplate, txManager, outboxService, jobProducer, engineProperties, null);

        try {
            List<OutboxRecord> records = engine.preReadOnce(now);
            assertThat(records).hasSize(1);
            assertThat(published).isEmpty();

            Integer statusDuringOutage = jdbcTemplate.queryForObject(
                    "SELECT status FROM job_outbox WHERE id = ?", Integer.class, records.get(0).outboxId());
            assertThat(statusDuringOutage).isEqualTo(OutboxStatus.INIT);

            // Broker recovers -> relay picks up due INIT record and marks SENT
            brokerHealthy.set(true);
            int relayed = relayService.relayDueRecords(now + 10_000L);
            assertThat(relayed).isEqualTo(1);
            assertThat(published).hasSize(1);
            Integer statusAfterRecovery = jdbcTemplate.queryForObject(
                    "SELECT status FROM job_outbox WHERE id = ?", Integer.class, records.get(0).outboxId());
            assertThat(statusAfterRecovery).isEqualTo(OutboxStatus.SENT);

            // Insert a permanently failing outbox row and verify DEAD transition after outboxMaxRetry=3
            brokerHealthy.set(false);
            jdbcTemplate.update(
                    "INSERT INTO job_outbox(log_id, exchange, routing_key, payload, status, retry_count, next_retry_time, create_time, update_time) "
                            + "VALUES(99999, 'ex', 'rk', '{}', ?, 3, ?, ?, ?)",
                    OutboxStatus.INIT, now, ts, ts);
            relayService.relayDueRecords(now + 1_000L);
            Integer deadStatus = jdbcTemplate.queryForObject(
                    "SELECT status FROM job_outbox WHERE log_id = 99999", Integer.class);
            assertThat(deadStatus).isEqualTo(OutboxStatus.DEAD);
        } finally {
            engine.stop();
        }
    }

    @Test
    void zombieReaperRetriesOrAbortsStaleRunningAndReapsOrphanWaiting() {
        Set<String> published = ConcurrentHashMap.newKeySet();
        stubRabbitAck(published, new AtomicBoolean(true));

        long now = System.currentTimeMillis();
        Timestamp ts = Timestamp.valueOf(LocalDateTime.now());
        // Job with maxRetry=2, timeout=2s
        jdbcTemplate.update(
                "INSERT INTO job_info(id, job_name, cron, handler_name, param, status, retry_count, timeout, "
                        + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time) "
                        + "VALUES(10,'retry-job','0 0/1 * * * *','emailJob','',1,2,2,1,0,'FIRE_ONCE',?,?)",
                ts, ts);
        // Job with maxRetry=0, timeout=2s
        jdbcTemplate.update(
                "INSERT INTO job_info(id, job_name, cron, handler_name, param, status, retry_count, timeout, "
                        + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time) "
                        + "VALUES(11,'no-retry-job','0 0/1 * * * *','emailJob','',1,0,2,1,0,'FIRE_ONCE',?,?)",
                ts, ts);

        // 1. Stale RUNNING with retry budget left -> should be requeued to WAITING (attempt=1) & published
        jdbcTemplate.update(
                "INSERT INTO job_log(id, job_id, worker, shard_index, shard_total, attempt, trigger_time, start_time_ms, status, version) "
                        + "VALUES(1001, 10, 'dead-worker', 0, 1, 0, ?, ?, ?, 1)",
                now - 20_000L, now - 20_000L, JobLogStatus.RUNNING);
        // 2. Stale RUNNING with no retry budget -> should be marked ABORTED
        jdbcTemplate.update(
                "INSERT INTO job_log(id, job_id, worker, shard_index, shard_total, attempt, trigger_time, start_time_ms, status, version) "
                        + "VALUES(1002, 11, 'dead-worker', 0, 1, 0, ?, ?, ?, 1)",
                now - 20_000L, now - 20_000L, JobLogStatus.RUNNING);
        // 3. Orphan WAITING (no INIT outbox, older than waitingOrphanGraceMs=10s) -> should be marked ABORTED
        jdbcTemplate.update(
                "INSERT INTO job_log(id, job_id, shard_index, shard_total, attempt, trigger_time, start_time_ms, status, version) "
                        + "VALUES(1003, 10, 0, 1, 1, ?, 0, ?, 1)",
                now - 30_000L, JobLogStatus.WAITING);
        // 4. Healthy WAITING that still has an INIT outbox -> MUST NOT be reaped
        jdbcTemplate.update(
                "INSERT INTO job_log(id, job_id, shard_index, shard_total, attempt, trigger_time, start_time_ms, status, version) "
                        + "VALUES(1004, 10, 0, 1, 0, ?, 0, ?, 0)",
                now - 30_000L, JobLogStatus.WAITING);
        jdbcTemplate.update(
                "INSERT INTO job_outbox(log_id, exchange, routing_key, payload, status, retry_count, next_retry_time, create_time, update_time) "
                        + "VALUES(1004, 'ex', 'rk', '{}', ?, 0, ?, ?, ?)",
                OutboxStatus.INIT, now, ts, ts);

        ZombieJobReaper reaper = new ZombieJobReaper(jdbcTemplate, txManager, outboxService, jobProducer, engineProperties);
        ZombieJobReaper.ReapSummary summary = reaper.reapOnce(now);

        assertThat(summary.reapedRunning()).isEqualTo(2);
        assertThat(summary.reapedWaiting()).isEqualTo(1);
        assertThat(published).hasSize(1);

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM job_log WHERE id = 1001", Integer.class))
                .isEqualTo(JobLogStatus.WAITING);
        assertThat(jdbcTemplate.queryForObject("SELECT attempt FROM job_log WHERE id = 1001", Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM job_log WHERE id = 1002", Integer.class))
                .isEqualTo(JobLogStatus.ABORTED);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM job_log WHERE id = 1003", Integer.class))
                .isEqualTo(JobLogStatus.ABORTED);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM job_log WHERE id = 1004", Integer.class))
                .isEqualTo(JobLogStatus.WAITING);
    }

    @Test
    void misfireStrategiesIgnoreVsFireOnceBehaveDeterministically() {
        Set<String> published = ConcurrentHashMap.newKeySet();
        stubRabbitAck(published, new AtomicBoolean(true));

        long now = System.currentTimeMillis();
        String cron = cronFarFrom(now);
        Timestamp ts = Timestamp.valueOf(LocalDateTime.now());
        // Overdue by 60s (> misfireThreshold 5s)
        jdbcTemplate.update(
                "INSERT INTO job_info(id, job_name, cron, handler_name, param, status, retry_count, timeout, "
                        + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time) "
                        + "VALUES(20,'misfire-ignore',?,'emailJob','',1,0,10,1,?,'IGNORE',?,?)",
                cron, now - 60_000L, ts, ts);
        jdbcTemplate.update(
                "INSERT INTO job_info(id, job_name, cron, handler_name, param, status, retry_count, timeout, "
                        + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time) "
                        + "VALUES(21,'misfire-fire',?,'emailJob','',1,0,10,1,?,'FIRE_ONCE',?,?)",
                cron, now - 60_000L, ts, ts);

        TimeWheelScheduleEngine engine = new TimeWheelScheduleEngine(
                jdbcTemplate, txManager, outboxService, jobProducer, engineProperties);
        try {
            List<OutboxRecord> records = engine.preReadOnce(now);
            assertThat(records).hasSize(1);
            Long triggeredJobId = jdbcTemplate.queryForObject("SELECT job_id FROM job_log", Long.class);
            assertThat(triggeredJobId).isEqualTo(21L);
            Long ignoreNext = jdbcTemplate.queryForObject(
                    "SELECT next_trigger_time FROM job_info WHERE id = 20", Long.class);
            assertThat(ignoreNext).isGreaterThan(now);
        } finally {
            engine.stop();
        }
    }

    @Test
    void unroutableMessageReturnedByBrokerIsNeverMarkedSent() {
        doAnswer(invocation -> {
            CorrelationData cd = invocation.getArgument(3);
            cd.setReturned(new ReturnedMessage(
                    new Message("{}".getBytes()),
                    312,
                    "NO_ROUTE",
                    "scheduler.job.exchange",
                    "scheduler.job.route.unknown-app"));
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(), anyString(), any(CorrelationData.class));

        long now = System.currentTimeMillis();
        Timestamp ts = Timestamp.valueOf(LocalDateTime.now());
        jdbcTemplate.update(
                "INSERT INTO job_info(job_name, app_name, cron, handler_name, param, status, retry_count, timeout, "
                        + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time) "
                        + "VALUES('app-job','unknown-app',?,'emailJob','',1,0,10,1,?,'FIRE_ONCE',?,?)",
                cronFarFrom(now), now - 100L, ts, ts);

        TimeWheelScheduleEngine engine = new TimeWheelScheduleEngine(
                jdbcTemplate, txManager, outboxService, jobProducer, engineProperties);
        try {
            List<OutboxRecord> records = engine.preReadOnce(now);
            assertThat(records).hasSize(1);
            assertThat(records.get(0).routingKey()).isEqualTo("scheduler.job.route.unknown-app");
            assertThat(jobProducer.getUnroutableCount()).isEqualTo(1L);

            Integer outboxStatus = jdbcTemplate.queryForObject(
                    "SELECT status FROM job_outbox WHERE id = ?", Integer.class, records.get(0).outboxId());
            assertThat(outboxStatus).isEqualTo(OutboxStatus.INIT);
        } finally {
            engine.stop();
        }
    }

    @Test
    void unboundedJobWithFreshHeartbeatLeaseIsNeverFalseKilledByZombieReaper() {
        Set<String> published = ConcurrentHashMap.newKeySet();
        stubRabbitAck(published, new AtomicBoolean(true));

        engineProperties.setUnboundedLeaseGraceMs(45_000L);
        long now = System.currentTimeMillis();
        Timestamp ts = Timestamp.valueOf(LocalDateTime.now());

        // timeout = 0 (unbounded batch job)
        jdbcTemplate.update(
                "INSERT INTO job_info(id, job_name, app_name, cron, handler_name, param, status, retry_count, timeout, "
                        + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time) "
                        + "VALUES(30,'long-etl','etl-svc','0 0/1 * * * *','etlJob','',1,1,0,1,0,'FIRE_ONCE',?,?)",
                ts, ts);

        // Running for 10 minutes, but heartbeat_time_ms was renewed 5s ago -> MUST stay RUNNING
        jdbcTemplate.update(
                "INSERT INTO job_log(id, job_id, app_name, worker, shard_index, shard_total, attempt, trigger_time, "
                        + "start_time_ms, heartbeat_time_ms, status, version) "
                        + "VALUES(2001, 30, 'etl-svc', 'worker-alive', 0, 1, 0, ?, ?, ?, ?, 1)",
                now - 600_000L, now - 600_000L, now - 5_000L, JobLogStatus.RUNNING);

        // Running for 10 minutes, heartbeat expired 60s ago (> 45s lease grace) -> MUST be reaped & retried
        jdbcTemplate.update(
                "INSERT INTO job_log(id, job_id, app_name, worker, shard_index, shard_total, attempt, trigger_time, "
                        + "start_time_ms, heartbeat_time_ms, status, version) "
                        + "VALUES(2002, 30, 'etl-svc', 'worker-dead', 0, 1, 0, ?, ?, ?, ?, 1)",
                now - 600_000L, now - 600_000L, now - 60_000L, JobLogStatus.RUNNING);

        ZombieJobReaper reaper = new ZombieJobReaper(jdbcTemplate, txManager, outboxService, jobProducer, engineProperties);
        ZombieJobReaper.ReapSummary summary = reaper.reapOnce(now);

        assertThat(summary.reapedRunning()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM job_log WHERE id = 2001", Integer.class))
                .isEqualTo(JobLogStatus.RUNNING);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM job_log WHERE id = 2002", Integer.class))
                .isEqualTo(JobLogStatus.WAITING);
        String recoveryRoutingKey = jdbcTemplate.queryForObject(
                "SELECT routing_key FROM job_outbox WHERE log_id = 2002", String.class);
        assertThat(recoveryRoutingKey).isEqualTo("scheduler.job.route.etl-svc");
    }

    @Test
    void dataRetentionCleanerPurgesOnlyExpiredTerminalRows() {
        long now = System.currentTimeMillis();
        Timestamp oldTs = Timestamp.valueOf(LocalDateTime.now().minusDays(40));
        Timestamp recentTs = Timestamp.valueOf(LocalDateTime.now().minusDays(2));

        // Expired terminal job_log -> delete
        jdbcTemplate.update(
                "INSERT INTO job_log(id, job_id, shard_index, shard_total, attempt, trigger_time, start_time_ms, end_time, status, version) "
                        + "VALUES(3001, 1, 0, 1, 0, ?, ?, ?, ?, 1)",
                now, now, oldTs, JobLogStatus.SUCCESS);
        // Recent terminal job_log -> keep
        jdbcTemplate.update(
                "INSERT INTO job_log(id, job_id, shard_index, shard_total, attempt, trigger_time, start_time_ms, end_time, status, version) "
                        + "VALUES(3002, 1, 0, 1, 0, ?, ?, ?, ?, 1)",
                now, now, recentTs, JobLogStatus.SUCCESS);
        // Old non-terminal job_log -> keep
        jdbcTemplate.update(
                "INSERT INTO job_log(id, job_id, shard_index, shard_total, attempt, trigger_time, start_time_ms, end_time, status, version) "
                        + "VALUES(3003, 1, 0, 1, 0, ?, ?, ?, ?, 1)",
                now, now, oldTs, JobLogStatus.RUNNING);

        // Expired SENT outbox -> delete
        jdbcTemplate.update(
                "INSERT INTO job_outbox(log_id, exchange, routing_key, payload, status, retry_count, next_retry_time, create_time, update_time) "
                        + "VALUES(3001, 'ex', 'rk', '{}', ?, 0, ?, ?, ?)",
                OutboxStatus.SENT, now, oldTs, oldTs);
        // Expired INIT outbox -> keep
        jdbcTemplate.update(
                "INSERT INTO job_outbox(log_id, exchange, routing_key, payload, status, retry_count, next_retry_time, create_time, update_time) "
                        + "VALUES(3003, 'ex', 'rk', '{}', ?, 0, ?, ?, ?)",
                OutboxStatus.INIT, now, oldTs, oldTs);

        engineProperties.setLogRetentionDays(30);
        engineProperties.setOutboxRetentionDays(7);
        DataRetentionCleaner cleaner = new DataRetentionCleaner(jdbcTemplate, engineProperties);

        DataRetentionCleaner.CleanupSummary summary = cleaner.cleanupOnce(now);
        assertThat(summary.deletedLogs()).isEqualTo(1);
        assertThat(summary.deletedOutbox()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM job_log", Long.class)).isEqualTo(2L);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM job_outbox", Long.class)).isEqualTo(1L);
    }
}
