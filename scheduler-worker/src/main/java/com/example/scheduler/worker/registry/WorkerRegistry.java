package com.example.scheduler.worker.registry;

import com.example.scheduler.common.constant.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class WorkerRegistry {

    private static final Logger log = LoggerFactory.getLogger(WorkerRegistry.class);

    private final StringRedisTemplate redisTemplate;
    private final String workerId;
    private final String workerAddress;
    private final long heartbeatTtlMs;
    private final AtomicBoolean draining = new AtomicBoolean(false);

    public WorkerRegistry(StringRedisTemplate redisTemplate,
                          @Value("${scheduler.worker.id:worker-1}") String workerId,
                          @Value("${scheduler.worker.address:127.0.0.1:8082}") String workerAddress,
                          @Value("${scheduler.worker.heartbeat-ttl-ms:30000}") long heartbeatTtlMs) {
        this.redisTemplate = redisTemplate;
        this.workerId = workerId;
        this.workerAddress = workerAddress;
        this.heartbeatTtlMs = Math.max(1000L, heartbeatTtlMs);
    }

    @Scheduled(initialDelay = 1000, fixedDelay = 10000)
    public void heartbeat() {
        heartbeatAt(System.currentTimeMillis());
    }

    public void heartbeatAt(long nowMs) {
        if (draining.get()) {
            return;
        }
        String member = memberValue();
        double expireAt = nowMs + heartbeatTtlMs;
        redisTemplate.opsForZSet().add(RedisKeys.WORKERS_ZSET, member, expireAt);
        // Single O(log N + M) atomic range eviction instead of O(N^2) SMEMBERS + hasKey
        redisTemplate.opsForZSet().removeRangeByScore(RedisKeys.WORKERS_ZSET, 0, nowMs);
    }

    public void deregister() {
        draining.set(true);
        try {
            redisTemplate.opsForZSet().remove(RedisKeys.WORKERS_ZSET, memberValue());
            log.info("Deregistered worker {} from {}", memberValue(), RedisKeys.WORKERS_ZSET);
        } catch (Exception ex) {
            log.warn("Failed to deregister worker {} from Redis", memberValue(), ex);
        }
    }

    public Set<String> listAliveWorkers(long nowMs) {
        Set<String> members = redisTemplate.opsForZSet()
                .rangeByScore(RedisKeys.WORKERS_ZSET, nowMs, Double.POSITIVE_INFINITY);
        return members == null ? Collections.emptySet() : members;
    }

    public boolean isDraining() {
        return draining.get();
    }

    public String memberValue() {
        return workerId + ":" + workerAddress;
    }
}
