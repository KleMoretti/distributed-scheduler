package com.example.scheduler.worker;

import com.example.scheduler.api.JobContextHolder;
import com.example.scheduler.api.JobHandler;
import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.constant.OutboxStatus;
import com.example.scheduler.common.constant.RedisKeys;
import com.example.scheduler.common.constant.RetryTier;
import com.example.scheduler.common.dto.CallbackFrame;
import com.example.scheduler.common.dto.JobMessage;
import com.example.scheduler.worker.consumer.RetryPublisher;
import com.example.scheduler.worker.executor.JobExecutor;
import com.example.scheduler.worker.lifecycle.WorkerGracefulShutdownLifecycle;
import com.example.scheduler.worker.netty.NettyResultClient;
import com.example.scheduler.worker.registry.WorkerRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkerExecutionAndLifecycleTest {

    private JdbcTemplate jdbcTemplate;
    private ThreadPoolTaskExecutor workerTaskExecutor;
    private ApplicationContext applicationContext;
    private NettyResultClient nettyResultClient;
    private RetryPublisher retryPublisher;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:worker_test_" + System.nanoTime() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa",
                "");
        jdbcTemplate = new JdbcTemplate(ds);
        String schema = Files.readString(Path.of("../sql/schema.sql"));
        for (String stmt : schema.split(";")) {
            if (!stmt.isBlank()) {
                jdbcTemplate.execute(stmt);
            }
        }

        workerTaskExecutor = new ThreadPoolTaskExecutor();
        workerTaskExecutor.setCorePoolSize(4);
        workerTaskExecutor.setMaxPoolSize(8);
        workerTaskExecutor.setQueueCapacity(32);
        workerTaskExecutor.setThreadNamePrefix("test-worker-");
        workerTaskExecutor.setWaitForTasksToCompleteOnShutdown(false);
        workerTaskExecutor.initialize();

        applicationContext = mock(ApplicationContext.class);
        nettyResultClient = mock(NettyResultClient.class);
        retryPublisher = mock(RetryPublisher.class);
        when(retryPublisher.delayMsFor(any())).thenAnswer(inv -> ((RetryTier) inv.getArgument(0)).getDelayMs());
    }

    @AfterEach
    void tearDown() {
        workerTaskExecutor.shutdown();
    }

    private long insertWaitingLog(long jobId, int shardIndex, int shardTotal, int attempt) {
        long now = System.currentTimeMillis();
        jdbcTemplate.update(
                "INSERT INTO job_log(job_id, shard_index, shard_total, attempt, trigger_time, status, version) "
                        + "VALUES(?,?,?,?,?,?,0)",
                jobId, shardIndex, shardTotal, attempt, now, JobLogStatus.WAITING);
        Long id = jdbcTemplate.queryForObject("SELECT MAX(id) FROM job_log", Long.class);
        return id == null ? -1L : id;
    }

    @Test
    void shardsExecuteInParallelAndReportProgressFrames() throws Exception {
        CountDownLatch allStarted = new CountDownLatch(4);
        JobHandler shardHandler = param -> {
            JobContextHolder.get().reportProgress("shard-" + JobContextHolder.get().getShardIndex() + "-started");
            allStarted.countDown();
            assertThat(allStarted.await(3, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(150);
        };
        when(applicationContext.getBeansOfType(JobHandler.class)).thenReturn(Map.of("shardJob", shardHandler));

        JobExecutor executor = new JobExecutor(
                applicationContext, jdbcTemplate, nettyResultClient, workerTaskExecutor, retryPublisher, "worker-1");

        ExecutorService consumers = Executors.newFixedThreadPool(4);
        try {
            long start = System.currentTimeMillis();
            List<Future<JobExecutor.JobExecutionResult>> futures = new CopyOnWriteArrayList<>();
            for (int i = 0; i < 4; i++) {
                long logId = insertWaitingLog(100L, i, 4, 0);
                JobMessage msg = new JobMessage(logId, 100L, "shardJob", "p", 5, 0, 0, i, 4, start);
                futures.add(consumers.submit(() -> executor.execute(msg)));
            }
            for (Future<JobExecutor.JobExecutionResult> f : futures) {
                assertThat(f.get(5, TimeUnit.SECONDS).status()).isEqualTo(JobLogStatus.SUCCESS);
            }
            long elapsed = System.currentTimeMillis() - start;
            assertThat(elapsed).isLessThan(1500L);
        } finally {
            consumers.shutdownNow();
        }

        ArgumentCaptor<CallbackFrame> frameCaptor = ArgumentCaptor.forClass(CallbackFrame.class);
        verify(nettyResultClient, atLeastOnce()).sendFrame(frameCaptor.capture());
        assertThat(frameCaptor.getAllValues())
                .anyMatch(f -> f.getFrameType() == CallbackFrame.FrameType.PROGRESS)
                .anyMatch(f -> f.getFrameType() == CallbackFrame.FrameType.FINAL);
    }

    @Test
    void timeoutJobIsInterruptedAndMarkedTimeoutKilled() {
        CountDownLatch interrupted = new CountDownLatch(1);
        JobHandler slowHandler = param -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException ex) {
                interrupted.countDown();
                throw ex;
            }
        };
        when(applicationContext.getBeansOfType(JobHandler.class)).thenReturn(Map.of("slowJob", slowHandler));

        JobExecutor executor = new JobExecutor(
                applicationContext, jdbcTemplate, nettyResultClient, workerTaskExecutor, retryPublisher, "worker-1");

        long logId = insertWaitingLog(200L, 0, 1, 0);
        JobMessage msg = new JobMessage(logId, 200L, "slowJob", "", 1, 0, 0, 0, 1, System.currentTimeMillis());

        long start = System.currentTimeMillis();
        JobExecutor.JobExecutionResult result = executor.execute(msg);
        long elapsed = System.currentTimeMillis() - start;

        assertThat(result.status()).isEqualTo(JobLogStatus.TIMEOUT_KILLED);
        assertThat(elapsed).isLessThan(3_000L);
        assertThat(interrupted.getCount()).isZero();

        Integer dbStatus = jdbcTemplate.queryForObject("SELECT status FROM job_log WHERE id = ?", Integer.class, logId);
        assertThat(dbStatus).isEqualTo(JobLogStatus.TIMEOUT_KILLED);
    }

    @Test
    void casPreventsDuplicateDeliveryAndStaleAttemptAbaRace() throws Exception {
        AtomicInteger executionCount = new AtomicInteger(0);
        JobHandler countingHandler = param -> {
            int n = executionCount.incrementAndGet();
            if (n == 1) {
                throw new RuntimeException("transient error on attempt 0");
            }
        };
        when(applicationContext.getBeansOfType(JobHandler.class)).thenReturn(Map.of("countJob", countingHandler));
        when(retryPublisher.publishRetry(any(), eq(RetryTier.TIER_1))).thenReturn(true);

        JobExecutor executor = new JobExecutor(
                applicationContext, jdbcTemplate, nettyResultClient, workerTaskExecutor, retryPublisher, "worker-1");

        long logId = insertWaitingLog(300L, 0, 1, 0);
        JobMessage attempt0 = new JobMessage(logId, 300L, "countJob", "", 5, 2, 0, 0, 1, System.currentTimeMillis());

        // Deliver attempt=0 5 times concurrently
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            CountDownLatch ready = new CountDownLatch(5);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<JobExecutor.JobExecutionResult>> futures = new CopyOnWriteArrayList<>();
            for (int i = 0; i < 5; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return executor.execute(attempt0);
                }));
            }
            ready.await(3, TimeUnit.SECONDS);
            go.countDown();
            for (Future<JobExecutor.JobExecutionResult> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        // Only 1 execution happened, and log was moved to WAITING with attempt=1
        assertThat(executionCount.get()).isEqualTo(1);
        Map<String, Object> row = jdbcTemplate.queryForMap("SELECT status, attempt FROM job_log WHERE id = ?", logId);
        assertThat(((Number) row.get("status")).intValue()).isEqualTo(JobLogStatus.WAITING);
        assertThat(((Number) row.get("attempt")).intValue()).isEqualTo(1);

        // Stale duplicate attempt=0 arrives while status=WAITING (attempt=1) -> MUST be rejected (no ABA)
        JobExecutor.JobExecutionResult stale = executor.execute(attempt0);
        assertThat(stale.duplicate()).isTrue();
        assertThat(executionCount.get()).isEqualTo(1);

        // Legitimate attempt=1 succeeds
        JobMessage attempt1 = new JobMessage(logId, 300L, "countJob", "", 5, 2, 1, 0, 1, System.currentTimeMillis());
        JobExecutor.JobExecutionResult retryResult = executor.execute(attempt1);
        assertThat(retryResult.status()).isEqualTo(JobLogStatus.SUCCESS);
        assertThat(executionCount.get()).isEqualTo(2);
    }

    @Test
    void retryPublishFailureKeepsLogWaitingAndOutboxInitForCoreRelayRecovery() {
        JobHandler failingHandler = param -> {
            throw new IllegalStateException("boom");
        };
        when(applicationContext.getBeansOfType(JobHandler.class)).thenReturn(Map.of("failJob", failingHandler));
        when(retryPublisher.publishRetry(any(), eq(RetryTier.TIER_1))).thenReturn(false);
        when(retryPublisher.getRetryExchange()).thenReturn("scheduler.job.retry.exchange");
        when(retryPublisher.retryRoutingKeyFor(eq(RetryTier.TIER_1), eq("order-svc")))
                .thenReturn("scheduler.job.retry.5s.order-svc");

        JobExecutor executor = new JobExecutor(
                applicationContext, jdbcTemplate, nettyResultClient, workerTaskExecutor, retryPublisher, "worker-1");

        long logId = insertWaitingLog(301L, 0, 1, 0);
        JobMessage msg = new JobMessage(
                logId, 301L, "order-svc", "failJob", "", 5, 2, 0, 0, 1, System.currentTimeMillis());

        JobExecutor.JobExecutionResult result = executor.execute(msg);
        assertThat(result.status()).isEqualTo(JobLogStatus.WAITING);

        Map<String, Object> logRow = jdbcTemplate.queryForMap("SELECT status, attempt FROM job_log WHERE id = ?", logId);
        assertThat(((Number) logRow.get("status")).intValue()).isEqualTo(JobLogStatus.WAITING);
        assertThat(((Number) logRow.get("attempt")).intValue()).isEqualTo(1);

        Map<String, Object> outboxRow = jdbcTemplate.queryForMap(
                "SELECT status, exchange, routing_key FROM job_outbox WHERE log_id = ?", logId);
        assertThat(((Number) outboxRow.get("status")).intValue()).isEqualTo(OutboxStatus.INIT);
        assertThat(outboxRow.get("exchange")).isEqualTo("scheduler.job.retry.exchange");
        assertThat(outboxRow.get("routing_key")).isEqualTo("scheduler.job.retry.5s.order-svc");
    }

    @Test
    void inFlightLeaseRenewalUpdatesHeartbeatTimeMsForLongRunningJobs() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        JobHandler longHandler = param -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
        };
        when(applicationContext.getBeansOfType(JobHandler.class)).thenReturn(Map.of("longJob", longHandler));

        JobExecutor executor = new JobExecutor(
                applicationContext, jdbcTemplate, nettyResultClient, workerTaskExecutor, retryPublisher, "worker-1");

        long logId = insertWaitingLog(302L, 0, 1, 0);
        JobMessage msg = new JobMessage(logId, 302L, "longJob", "", 0, 0, 0, 0, 1, System.currentTimeMillis());

        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<JobExecutor.JobExecutionResult> execFuture = caller.submit(() -> executor.execute(msg));
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();

            long initialBeat = jdbcTemplate.queryForObject(
                    "SELECT heartbeat_time_ms FROM job_log WHERE id = ?", Long.class, logId);
            assertThat(initialBeat).isPositive();

            long renewedAt = initialBeat + 25_000L;
            assertThat(executor.renewInFlightLeases(renewedAt)).isEqualTo(1);

            long updatedBeat = jdbcTemplate.queryForObject(
                    "SELECT heartbeat_time_ms FROM job_log WHERE id = ?", Long.class, logId);
            assertThat(updatedBeat).isEqualTo(renewedAt);

            release.countDown();
            assertThat(execFuture.get(3, TimeUnit.SECONDS).status()).isEqualTo(JobLogStatus.SUCCESS);
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void workerRegistryUsesSingleZAddAndAtomicEviction() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ZSetOperations<String, String> zset = mock(ZSetOperations.class);
        when(redisTemplate.opsForZSet()).thenReturn(zset);

        WorkerRegistry registry = new WorkerRegistry(redisTemplate, "order-svc", "worker-9", "10.0.0.9:8082", 30_000L);
        registry.heartbeatAt(100_000L);

        verify(zset).add(RedisKeys.WORKERS_ZSET, "order-svc|worker-9|10.0.0.9:8082", 130_000.0);
        verify(zset).removeRangeByScore(RedisKeys.WORKERS_ZSET, 0, 100_000L);

        registry.deregister();
        verify(zset).remove(RedisKeys.WORKERS_ZSET, "order-svc|worker-9|10.0.0.9:8082");

        // Heartbeat after deregister is ignored
        registry.heartbeatAt(110_000L);
        verify(zset, never()).add(RedisKeys.WORKERS_ZSET, "order-svc|worker-9|10.0.0.9:8082", 140_000.0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void gracefulShutdownDrainsInFlightTaskBeforeExiting() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        JobHandler gracefulHandler = param -> {
            started.countDown();
            Thread.sleep(800);
            completed.countDown();
        };
        when(applicationContext.getBeansOfType(JobHandler.class)).thenReturn(Map.of("graceJob", gracefulHandler));

        JobExecutor executor = new JobExecutor(
                applicationContext, jdbcTemplate, nettyResultClient, workerTaskExecutor, retryPublisher, "worker-1");

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ZSetOperations<String, String> zset = mock(ZSetOperations.class);
        when(redisTemplate.opsForZSet()).thenReturn(zset);
        WorkerRegistry registry = new WorkerRegistry(redisTemplate, "worker-1", "127.0.0.1:8082", 30_000L);

        RabbitListenerEndpointRegistry mqRegistry = mock(RabbitListenerEndpointRegistry.class);
        ObjectProvider<RabbitListenerEndpointRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(mqRegistry);

        WorkerGracefulShutdownLifecycle lifecycle = new WorkerGracefulShutdownLifecycle(
                provider, registry, workerTaskExecutor, executor, 5);
        lifecycle.start();

        long logId = insertWaitingLog(400L, 0, 1, 0);
        JobMessage msg = new JobMessage(logId, 400L, "graceJob", "", 10, 0, 0, 0, 1, System.currentTimeMillis());

        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<JobExecutor.JobExecutionResult> execFuture = caller.submit(() -> executor.execute(msg));
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();

            lifecycle.stop();

            assertThat(completed.getCount()).isZero();
            verify(mqRegistry).stop();
            verify(zset).remove(RedisKeys.WORKERS_ZSET, "default|worker-1|127.0.0.1:8082");
            assertThat(execFuture.get(3, TimeUnit.SECONDS).status()).isEqualTo(JobLogStatus.SUCCESS);
        } finally {
            caller.shutdownNow();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void gracefulShutdownTimeoutMarksRemainingTaskAborted() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        JobHandler stuckHandler = param -> {
            started.countDown();
            Thread.sleep(10_000);
        };
        when(applicationContext.getBeansOfType(JobHandler.class)).thenReturn(Map.of("stuckJob", stuckHandler));

        JobExecutor executor = new JobExecutor(
                applicationContext, jdbcTemplate, nettyResultClient, workerTaskExecutor, retryPublisher, "worker-1");

        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ZSetOperations<String, String> zset = mock(ZSetOperations.class);
        when(redisTemplate.opsForZSet()).thenReturn(zset);
        WorkerRegistry registry = new WorkerRegistry(redisTemplate, "worker-1", "127.0.0.1:8082", 30_000L);

        ObjectProvider<RabbitListenerEndpointRegistry> provider = mock(ObjectProvider.class);
        WorkerGracefulShutdownLifecycle lifecycle = new WorkerGracefulShutdownLifecycle(
                provider, registry, workerTaskExecutor, executor, 1);
        lifecycle.start();

        long logId = insertWaitingLog(401L, 0, 1, 0);
        JobMessage msg = new JobMessage(logId, 401L, "stuckJob", "", 30, 0, 0, 0, 1, System.currentTimeMillis());

        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            Future<JobExecutor.JobExecutionResult> execFuture = caller.submit(() -> executor.execute(msg));
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();

            lifecycle.stop();
            execFuture.get(3, TimeUnit.SECONDS);

            Integer dbStatus = jdbcTemplate.queryForObject("SELECT status FROM job_log WHERE id = ?", Integer.class, logId);
            assertThat(dbStatus).isEqualTo(JobLogStatus.ABORTED);
        } finally {
            caller.shutdownNow();
        }
    }
}
