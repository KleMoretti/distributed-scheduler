package com.example.scheduler.worker.executor;

import com.example.scheduler.api.JobContext;
import com.example.scheduler.api.JobContextHolder;
import com.example.scheduler.api.JobHandler;
import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.constant.OutboxStatus;
import com.example.scheduler.common.constant.RetryTier;
import com.example.scheduler.common.constant.SchedulerRouting;
import com.example.scheduler.common.dto.CallbackFrame;
import com.example.scheduler.common.dto.JobMessage;
import com.example.scheduler.common.util.JacksonUtil;
import com.example.scheduler.worker.consumer.RetryPublisher;
import com.example.scheduler.worker.netty.NettyResultClient;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class JobExecutor {

    private static final Logger log = LoggerFactory.getLogger(JobExecutor.class);
    private static final long RETRY_OUTBOX_RELAY_GRACE_MS = 5_000L;

    private final ApplicationContext applicationContext;
    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final NettyResultClient resultClient;
    private final ThreadPoolTaskExecutor workerTaskExecutor;
    private final RetryPublisher retryPublisher;
    private final MeterRegistry meterRegistry;
    private final String workerId;

    private final ConcurrentHashMap<Long, ActiveTask> inFlightTasks = new ConcurrentHashMap<>();
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public JobExecutor(ApplicationContext applicationContext,
                       JdbcTemplate jdbcTemplate,
                       NettyResultClient resultClient,
                       ThreadPoolTaskExecutor workerTaskExecutor,
                       RetryPublisher retryPublisher,
                       String workerId) {
        this(applicationContext, jdbcTemplate, null, resultClient, workerTaskExecutor, retryPublisher, null, workerId);
    }

    @Autowired
    public JobExecutor(ApplicationContext applicationContext,
                       JdbcTemplate jdbcTemplate,
                       @Autowired(required = false) PlatformTransactionManager transactionManager,
                       NettyResultClient resultClient,
                       @Qualifier("workerTaskExecutor") ThreadPoolTaskExecutor workerTaskExecutor,
                       RetryPublisher retryPublisher,
                       @Autowired(required = false) MeterRegistry meterRegistry,
                       @Value("${scheduler.worker.id:worker-1}") String workerId) {
        this.applicationContext = applicationContext;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        this.resultClient = resultClient;
        this.workerTaskExecutor = workerTaskExecutor;
        this.retryPublisher = retryPublisher;
        this.meterRegistry = meterRegistry;
        this.workerId = workerId;

        if (meterRegistry != null) {
            Gauge.builder("scheduler.worker.inflight", inFlightTasks, Map::size)
                    .tag("worker", workerId)
                    .register(meterRegistry);
        }
    }

    public void markDraining() {
        draining.set(true);
    }

    public boolean isDraining() {
        return draining.get();
    }

    public int getInFlightCount() {
        return inFlightTasks.size();
    }

    /**
     * Periodically renews execution lease heartbeat_time_ms for all in-flight tasks so
     * ZombieJobReaper never false-kills long-running unbounded jobs (timeout = 0) while
     * still detecting crashed workers quickly.
     */
    @Scheduled(fixedDelayString = "${scheduler.worker.lease-renew-interval-ms:10000}")
    public void scheduledLeaseRenew() {
        renewInFlightLeases(System.currentTimeMillis());
    }

    public int renewInFlightLeases(long nowMs) {
        if (inFlightTasks.isEmpty()) {
            return 0;
        }
        List<ActiveTask> snapshot = new ArrayList<>(inFlightTasks.values());
        if (snapshot.isEmpty()) {
            return 0;
        }
        try {
            int[] results = jdbcTemplate.batchUpdate(
                    "UPDATE job_log SET heartbeat_time_ms = ? WHERE id = ? AND status = ? AND attempt = ?",
                    new BatchPreparedStatementSetter() {
                        @Override
                        public void setValues(PreparedStatement ps, int i) throws SQLException {
                            ActiveTask task = snapshot.get(i);
                            ps.setLong(1, nowMs);
                            ps.setLong(2, task.message().getLogId());
                            ps.setInt(3, JobLogStatus.RUNNING);
                            ps.setInt(4, task.attempt());
                        }

                        @Override
                        public int getBatchSize() {
                            return snapshot.size();
                        }
                    });
            int updated = 0;
            for (int r : results) {
                if (r > 0) {
                    updated += r;
                }
            }
            return updated;
        } catch (Exception ex) {
            log.warn("Failed renewing in-flight task leases (size={})", snapshot.size(), ex);
            return 0;
        }
    }

    public JobExecutionResult execute(JobMessage message) {
        if (message == null || message.getLogId() == null || message.getJobId() == null
                || message.getHandlerName() == null || message.getHandlerName().isBlank()) {
            log.warn("Ignore invalid job message: {}", message);
            return new JobExecutionResult(JobLogStatus.FAILED, false, "INVALID_MESSAGE");
        }
        if (draining.get()) {
            throw new RejectedExecutionException("Worker is draining, reject new job logId=" + message.getLogId());
        }

        int attempt = message.getAttempt() == null ? 0 : Math.max(0, message.getAttempt());
        int maxRetry = message.getMaxRetry() == null ? 0 : Math.max(0, message.getMaxRetry());
        int timeoutSeconds = message.getTimeoutSeconds() == null ? 0 : Math.max(0, message.getTimeoutSeconds());
        int shardIndex = message.getShardIndex() == null ? 0 : Math.max(0, message.getShardIndex());
        int shardTotal = message.getShardTotal() == null ? 1 : Math.max(1, message.getShardTotal());

        long startMs = System.currentTimeMillis();
        LocalDateTime startTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(startMs), ZoneId.systemDefault());

        // CAS claim guarded by both status = WAITING and attempt to prevent duplicate delivery & ABA races
        int claimed = jdbcTemplate.update(
                "UPDATE job_log SET status = ?, worker = ?, start_time = ?, start_time_ms = ?, "
                        + "heartbeat_time_ms = ?, version = version + 1 "
                        + "WHERE id = ? AND status = ? AND attempt = ?",
                JobLogStatus.RUNNING,
                workerId,
                Timestamp.valueOf(startTime),
                startMs,
                startMs,
                message.getLogId(),
                JobLogStatus.WAITING,
                attempt);

        if (claimed == 0) {
            log.info("Skip duplicate or already-claimed job logId={}, jobId={}, attempt={}",
                    message.getLogId(), message.getJobId(), attempt);
            return new JobExecutionResult(JobLogStatus.WAITING, true, "DUPLICATE_IGNORED");
        }

        Future<?> future;
        try {
            future = workerTaskExecutor.submit(() -> invokeHandler(message, startTime, startMs, timeoutSeconds,
                    attempt, shardIndex, shardTotal));
        } catch (RejectedExecutionException ex) {
            // Release claim back to WAITING so another healthy worker can pick it up after NACK(requeue=true)
            jdbcTemplate.update(
                    "UPDATE job_log SET status = ?, heartbeat_time_ms = 0, version = version + 1 "
                            + "WHERE id = ? AND status = ? AND attempt = ?",
                    JobLogStatus.WAITING, message.getLogId(), JobLogStatus.RUNNING, attempt);
            throw ex;
        }

        ActiveTask activeTask = new ActiveTask(message, startMs, attempt, shardIndex, shardTotal, future);
        inFlightTasks.put(message.getLogId(), activeTask);

        int finalStatus = JobLogStatus.SUCCESS;
        String detail = "SUCCESS";
        boolean abortedByShutdown = false;

        try {
            if (timeoutSeconds > 0) {
                future.get(timeoutSeconds, TimeUnit.SECONDS);
            } else {
                future.get();
            }
        } catch (TimeoutException ex) {
            future.cancel(true);
            finalStatus = JobLogStatus.TIMEOUT_KILLED;
            detail = "Execution timed out after " + timeoutSeconds + "s";
            log.warn("Job timed out and interrupted: logId={}, jobId={}, timeout={}s",
                    message.getLogId(), message.getJobId(), timeoutSeconds);
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            abortedByShutdown = draining.get();
            finalStatus = abortedByShutdown ? JobLogStatus.ABORTED : JobLogStatus.FAILED;
            detail = abortedByShutdown ? "Interrupted during worker shutdown" : "Execution interrupted";
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            if (draining.get() && hasCause(cause, InterruptedException.class)) {
                abortedByShutdown = true;
                finalStatus = JobLogStatus.ABORTED;
                detail = "Aborted due to worker shutdown";
            } else {
                finalStatus = JobLogStatus.FAILED;
                detail = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
                log.error("Job execution failed: logId={}, jobId={}, attempt={}, shard={}/{}",
                        message.getLogId(), message.getJobId(), attempt, shardIndex + 1, shardTotal, cause);
            }
        } catch (java.util.concurrent.CancellationException ex) {
            abortedByShutdown = draining.get();
            finalStatus = abortedByShutdown ? JobLogStatus.ABORTED : JobLogStatus.FAILED;
            detail = abortedByShutdown ? "Cancelled due to worker shutdown" : "Execution cancelled";
        } catch (Exception ex) {
            finalStatus = JobLogStatus.FAILED;
            detail = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            log.error("Unexpected job execution error: logId={}, jobId={}",
                    message.getLogId(), message.getJobId(), ex);
        } finally {
            inFlightTasks.remove(message.getLogId());
        }

        long endMs = System.currentTimeMillis();
        recordExecutionMetrics(finalStatus, Math.max(0L, endMs - startMs));
        return finalizeExecution(message, startMs, endMs, attempt, maxRetry, shardIndex, shardTotal,
                finalStatus, detail, abortedByShutdown);
    }

    private void recordExecutionMetrics(int finalStatus, long durationMs) {
        if (meterRegistry == null) {
            return;
        }
        String statusLabel = JobLogStatus.labelOf(finalStatus);
        meterRegistry.counter("scheduler.worker.exec.total", "worker", workerId, "status", statusLabel).increment();
        Timer.builder("scheduler.worker.exec.duration")
                .tag("worker", workerId)
                .tag("status", statusLabel)
                .register(meterRegistry)
                .record(durationMs, TimeUnit.MILLISECONDS);
    }

    private void invokeHandler(JobMessage message,
                               LocalDateTime startTime,
                               long startMs,
                               int timeoutSeconds,
                               int attempt,
                               int shardIndex,
                               int shardTotal) {
        JobContext context = new JobContext();
        context.setLogId(message.getLogId());
        context.setJobId(message.getJobId());
        context.setWorkerId(workerId);
        context.setStartTime(startTime);
        context.setTimeoutSeconds(timeoutSeconds);
        context.setAttempt(attempt);
        context.setShardIndex(shardIndex);
        context.setShardTotal(shardTotal);
        context.setProgressReporter(progressMsg -> resultClient.sendFrame(
                CallbackFrame.progress(
                        message.getLogId(),
                        message.getJobId(),
                        workerId,
                        JobLogStatus.RUNNING,
                        attempt,
                        shardIndex,
                        shardTotal,
                        startMs,
                        progressMsg)));
        JobContextHolder.set(context);
        try {
            Map<String, JobHandler> handlers = applicationContext.getBeansOfType(JobHandler.class);
            JobHandler handler = handlers.get(message.getHandlerName());
            if (handler == null) {
                throw new IllegalArgumentException("No JobHandler bean found: " + message.getHandlerName());
            }
            handler.execute(message.getParam());
        } catch (Exception ex) {
            throw new HandlerExecutionException(ex);
        } finally {
            JobContextHolder.clear();
        }
    }

    private JobExecutionResult finalizeExecution(JobMessage message,
                                                 long startMs,
                                                 long endMs,
                                                 int attempt,
                                                 int maxRetry,
                                                 int shardIndex,
                                                 int shardTotal,
                                                 int finalStatus,
                                                 String detail,
                                                 boolean abortedByShutdown) {
        LocalDateTime endTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(endMs), ZoneId.systemDefault());
        Timestamp endTs = Timestamp.valueOf(endTime);
        String formattedMessage = String.format("attempt=%d, shard=%d/%d, status=%s, detail=%s",
                attempt, shardIndex + 1, shardTotal, JobLogStatus.labelOf(finalStatus), detail);

        boolean retryable = !abortedByShutdown
                && !draining.get()
                && (finalStatus == JobLogStatus.FAILED || finalStatus == JobLogStatus.TIMEOUT_KILLED)
                && attempt < maxRetry;

        if (retryable) {
            int nextAttempt = attempt + 1;
            RetryTier tier = RetryTier.forNextAttempt(nextAttempt);
            long retryDelayMs = retryPublisher.delayMsFor(tier);
            long nextTriggerMs = endMs + retryDelayMs;
            String appName = SchedulerRouting.normalizeAppName(message.getAppName());

            JobMessage retryMessage = new JobMessage(
                    message.getLogId(),
                    message.getJobId(),
                    appName,
                    message.getHandlerName(),
                    message.getParam(),
                    message.getTimeoutSeconds(),
                    maxRetry,
                    nextAttempt,
                    shardIndex,
                    shardTotal,
                    nextTriggerMs);

            String retryExchange = retryPublisher.getRetryExchange();
            if (retryExchange == null || retryExchange.isBlank()) {
                retryExchange = "scheduler.job.retry.exchange";
            }
            String retryRoutingKey = retryPublisher.retryRoutingKeyFor(tier, appName);
            if (retryRoutingKey == null || retryRoutingKey.isBlank()) {
                retryRoutingKey = SchedulerRouting.retryRoutingKey(tier.getDefaultRoutingKey(), appName);
            }
            String retryPayload = JacksonUtil.toJson(retryMessage);
            String retryExchangeFinal = retryExchange;
            String retryRoutingKeyFinal = retryRoutingKey;

            // Atomically move job_log back to WAITING (attempt+1) AND persist INIT outbox row in one transaction.
            // Even if broker is temporarily unreachable or Worker crashes immediately after commit,
            // Core's OutboxRelayService reliably delivers the retry message.
            Boolean staged = executeInTransaction(() -> {
                int updated = jdbcTemplate.update(
                        "UPDATE job_log SET status = ?, attempt = ?, trigger_time = ?, heartbeat_time_ms = 0, "
                                + "end_time = ?, message = ?, version = version + 1 "
                                + "WHERE id = ? AND status = ? AND attempt = ?",
                        JobLogStatus.WAITING,
                        nextAttempt,
                        nextTriggerMs,
                        endTs,
                        formattedMessage + " -> scheduled retry #" + nextAttempt + " via " + tier.name(),
                        message.getLogId(),
                        JobLogStatus.RUNNING,
                        attempt);
                if (updated == 0) {
                    return false;
                }
                upsertRetryOutbox(message.getLogId(), retryExchangeFinal, retryRoutingKeyFinal,
                        retryPayload, endMs + RETRY_OUTBOX_RELAY_GRACE_MS, endTs);
                return true;
            });

            if (Boolean.TRUE.equals(staged)) {
                boolean published = retryPublisher.publishRetry(retryMessage, tier);
                if (published) {
                    jdbcTemplate.update(
                            "UPDATE job_outbox SET status = ?, update_time = ? WHERE log_id = ? AND status = ?",
                            OutboxStatus.SENT, Timestamp.valueOf(LocalDateTime.now()),
                            message.getLogId(), OutboxStatus.INIT);
                    log.warn("Job logId={} failed, published to {} (delay={}ms), attempt={}/{}",
                            message.getLogId(), tier.name(), retryDelayMs, nextAttempt, maxRetry);
                } else {
                    log.warn("Job logId={} retry publish not ACKed; kept job_outbox INIT for OutboxRelayService recovery (attempt={}/{})",
                            message.getLogId(), nextAttempt, maxRetry);
                }
                resultClient.sendFrame(CallbackFrame.progress(
                        message.getLogId(), message.getJobId(), workerId, JobLogStatus.WAITING,
                        nextAttempt, shardIndex, shardTotal, startMs,
                        "Retry #" + nextAttempt + " staged (" + tier.name() + ")"));
                return new JobExecutionResult(JobLogStatus.WAITING, false, detail);
            }
        }

        int finalized = jdbcTemplate.update(
                "UPDATE job_log SET status = ?, end_time = ?, message = ?, version = version + 1 "
                        + "WHERE id = ? AND status = ?",
                finalStatus,
                endTs,
                formattedMessage,
                message.getLogId(),
                JobLogStatus.RUNNING);

        if (finalized > 0) {
            resultClient.sendFrame(CallbackFrame.finalResult(
                    message.getLogId(),
                    message.getJobId(),
                    workerId,
                    finalStatus,
                    attempt,
                    shardIndex,
                    shardTotal,
                    startMs,
                    endMs,
                    detail));
        }

        return new JobExecutionResult(finalStatus, false, detail);
    }

    private void upsertRetryOutbox(long logId,
                                   String exchange,
                                   String routingKey,
                                   String payload,
                                   long nextRetryTimeMs,
                                   Timestamp nowTs) {
        int updated = jdbcTemplate.update(
                "UPDATE job_outbox SET exchange = ?, routing_key = ?, payload = ?, status = ?, "
                        + "retry_count = 0, next_retry_time = ?, update_time = ? WHERE log_id = ?",
                exchange, routingKey, payload, OutboxStatus.INIT, nextRetryTimeMs, nowTs, logId);
        if (updated == 0) {
            jdbcTemplate.update(
                    "INSERT INTO job_outbox(log_id, exchange, routing_key, payload, status, retry_count, "
                            + "next_retry_time, create_time, update_time) VALUES(?,?,?,?,?,0,?,?,?)",
                    logId, exchange, routingKey, payload, OutboxStatus.INIT, nextRetryTimeMs, nowTs, nowTs);
        }
    }

    private <T> T executeInTransaction(java.util.function.Supplier<T> action) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute(status -> action.get());
        }
        return action.get();
    }

    public int abortInFlightTasks(String reason) {
        int abortedCount = 0;
        long nowMs = System.currentTimeMillis();
        Timestamp endTs = Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault()));

        for (Map.Entry<Long, ActiveTask> entry : inFlightTasks.entrySet()) {
            ActiveTask task = entry.getValue();
            task.future().cancel(true);
            int updated = jdbcTemplate.update(
                    "UPDATE job_log SET status = ?, end_time = ?, message = ?, version = version + 1 "
                            + "WHERE id = ? AND status = ?",
                    JobLogStatus.ABORTED,
                    endTs,
                    reason,
                    task.message().getLogId(),
                    JobLogStatus.RUNNING);
            if (updated > 0) {
                abortedCount++;
                resultClient.sendFrame(CallbackFrame.finalResult(
                        task.message().getLogId(),
                        task.message().getJobId(),
                        workerId,
                        JobLogStatus.ABORTED,
                        task.attempt(),
                        task.shardIndex(),
                        task.shardTotal(),
                        task.startMs(),
                        nowMs,
                        reason));
            }
        }
        inFlightTasks.clear();
        return abortedCount;
    }

    private static boolean hasCause(Throwable throwable, Class<? extends Throwable> target) {
        Throwable cursor = throwable;
        while (cursor != null) {
            if (target.isInstance(cursor)) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static final class HandlerExecutionException extends RuntimeException {
        HandlerExecutionException(Throwable cause) {
            super(cause.getMessage(), cause);
        }
    }

    private record ActiveTask(JobMessage message,
                              long startMs,
                              int attempt,
                              int shardIndex,
                              int shardTotal,
                              Future<?> future) {
    }

    public record JobExecutionResult(int status, boolean duplicate, String message) {
        public boolean success() {
            return status == JobLogStatus.SUCCESS;
        }
    }
}
