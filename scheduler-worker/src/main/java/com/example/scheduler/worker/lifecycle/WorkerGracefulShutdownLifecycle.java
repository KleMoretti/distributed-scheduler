package com.example.scheduler.worker.lifecycle;

import com.example.scheduler.worker.executor.JobExecutor;
import com.example.scheduler.worker.registry.WorkerRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class WorkerGracefulShutdownLifecycle implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WorkerGracefulShutdownLifecycle.class);

    private final ObjectProvider<RabbitListenerEndpointRegistry> listenerRegistryProvider;
    private final WorkerRegistry workerRegistry;
    private final ThreadPoolTaskExecutor workerTaskExecutor;
    private final JobExecutor jobExecutor;
    private final long shutdownTimeoutSeconds;

    private final AtomicBoolean running = new AtomicBoolean(false);

    public WorkerGracefulShutdownLifecycle(
            ObjectProvider<RabbitListenerEndpointRegistry> listenerRegistryProvider,
            WorkerRegistry workerRegistry,
            @Qualifier("workerTaskExecutor") ThreadPoolTaskExecutor workerTaskExecutor,
            JobExecutor jobExecutor,
            @Value("${scheduler.worker.graceful-shutdown-timeout-seconds:30}") long shutdownTimeoutSeconds) {
        this.listenerRegistryProvider = listenerRegistryProvider;
        this.workerRegistry = workerRegistry;
        this.workerTaskExecutor = workerTaskExecutor;
        this.jobExecutor = jobExecutor;
        this.shutdownTimeoutSeconds = Math.max(1L, shutdownTimeoutSeconds);
    }

    @Override
    public void start() {
        running.set(true);
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        log.info("Worker graceful shutdown started (timeout={}s)", shutdownTimeoutSeconds);

        // Step 1: Reject new work and stop RabbitMQ listener containers
        jobExecutor.markDraining();
        RabbitListenerEndpointRegistry listenerRegistry = listenerRegistryProvider.getIfAvailable();
        if (listenerRegistry != null) {
            try {
                listenerRegistry.stop();
                log.info("Stopped RabbitMQ listener containers");
            } catch (Exception ex) {
                log.warn("Error stopping RabbitMQ listener containers", ex);
            }
        }

        // Step 2: Deregister worker heartbeat immediately from Redis ZSET
        workerRegistry.deregister();

        // Step 3: Drain in-flight worker tasks gracefully
        ThreadPoolExecutor executor = workerTaskExecutor.getThreadPoolExecutor();
        executor.shutdown();
        try {
            boolean terminated = executor.awaitTermination(shutdownTimeoutSeconds, TimeUnit.SECONDS);
            if (terminated) {
                log.info("All in-flight worker tasks completed cleanly before shutdown");
            } else {
                log.error("Worker graceful shutdown timed out after {}s with {} in-flight task(s), aborting remaining",
                        shutdownTimeoutSeconds, jobExecutor.getInFlightCount());
                // Mark ABORTED in DB and cancel futures BEFORE shutdownNow() so interrupted handlers cannot race to FAILED
                int aborted = jobExecutor.abortInFlightTasks(
                        "Terminated by worker graceful shutdown timeout (" + shutdownTimeoutSeconds + "s)");
                executor.shutdownNow();
                log.error("Marked {} in-flight task(s) as ABORTED", aborted);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
            jobExecutor.abortInFlightTasks("Interrupted during worker graceful shutdown");
        }
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        // Highest phase ensures this lifecycle stops FIRST while DataSource / Redis / Netty are still alive
        return Integer.MAX_VALUE;
    }
}
