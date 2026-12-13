package com.example.scheduler.worker.executor;

import com.example.scheduler.api.JobContext;
import com.example.scheduler.api.JobContextHolder;
import com.example.scheduler.api.JobHandler;
import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.constant.RetryTier;
import com.example.scheduler.common.dto.CallbackFrame;
import com.example.scheduler.common.dto.JobMessage;
import com.example.scheduler.worker.consumer.RetryPublisher;
import com.example.scheduler.worker.netty.NettyResultClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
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

    private final ApplicationContext applicationContext;
    private final JdbcTemplate jdbcTemplate;
    private final NettyResultClient resultClient;
    private final ThreadPoolTaskExecutor workerTaskExecutor;
    private final RetryPublisher retryPublisher;
    private final String workerId;

    private final ConcurrentHashMap<Long, ActiveTask> inFlightTasks = new ConcurrentHashMap<>();
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public JobExecutor(ApplicationContext applicationContext,
                       JdbcTemplate jdbcTemplate,
                       NettyResultClient resultClient,
                       @Qualifier("workerTaskExecutor") ThreadPoolTaskExecutor workerTaskExecutor,
                       RetryPublisher retryPublisher,
                       @Value("${scheduler.worker.id:worker-1}") String workerId) {
        this.applicationContext = applicationContext;
        this.jdbcTemplate = jdbcTemplate;
        this.resultClient = resultClient;
        this.workerTaskExecutor = workerTaskExecutor;
        this.retryPublisher = retryPublisher;
        this.workerId = workerId;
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
                "UPDATE job_log SET status = ?, worker = ?, start_time = ?, start_time_ms = ?, version = version + 1 "
                        + "WHERE id = ? AND status = ? AND attempt = ?",
                JobLogStatus.RUNNING,
                workerId,
                Timestamp.valueOf(startTime),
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
                    "UPDATE job_log SET status = ?, version = version + 1 WHERE id = ? AND status = ? AND attempt = ?",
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
        return finalizeExecution(message, startMs, endMs, attempt, maxRetry, shardIndex, shardTotal,
                finalStatus, detail, abortedByShutdown);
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

            int updated = jdbcTemplate.update(
                    "UPDATE job_log SET status = ?, attempt = ?, trigger_time = ?, end_time = ?, "
                            + "message = ?, version = version + 1 "
                            + "WHERE id = ? AND status = ? AND attempt = ?",
                    JobLogStatus.WAITING,
                    nextAttempt,
                    nextTriggerMs,
                    Timestamp.valueOf(endTime),
                    formattedMessage + " -> scheduled retry #" + nextAttempt + " via " + tier.name(),
                    message.getLogId(),
                    JobLogStatus.RUNNING,
                    attempt);

            if (updated > 0) {
                JobMessage retryMessage = new JobMessage(
                        message.getLogId(),
                        message.getJobId(),
                        message.getHandlerName(),
                        message.getParam(),
                        message.getTimeoutSeconds(),
                        maxRetry,
                        nextAttempt,
                        shardIndex,
                        shardTotal,
                        nextTriggerMs);

                boolean published = retryPublisher.publishRetry(retryMessage, tier);
                if (published) {
                    log.warn("Job logId={} failed, published to {} (delay={}ms), attempt={}/{}",
                            message.getLogId(), tier.name(), retryDelayMs, nextAttempt, maxRetry);
                    resultClient.sendFrame(CallbackFrame.progress(
                            message.getLogId(), message.getJobId(), workerId, JobLogStatus.WAITING,
                            nextAttempt, shardIndex, shardTotal, startMs,
                            "Retry #" + nextAttempt + " enqueued (" + tier.name() + ")"));
                    return new JobExecutionResult(JobLogStatus.WAITING, false, detail);
                }

                // Compensate immediately if broker confirm failed so log never stalls in WAITING
                jdbcTemplate.update(
                        "UPDATE job_log SET status = ?, end_time = ?, message = ?, version = version + 1 "
                                + "WHERE id = ? AND status = ? AND attempt = ?",
                        finalStatus,
                        Timestamp.valueOf(endTime),
                        formattedMessage + " | retry publish failed",
                        message.getLogId(),
                        JobLogStatus.WAITING,
                        nextAttempt);
            }
        }

        int finalized = jdbcTemplate.update(
                "UPDATE job_log SET status = ?, end_time = ?, message = ?, version = version + 1 "
                        + "WHERE id = ? AND status = ?",
                finalStatus,
                Timestamp.valueOf(endTime),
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
