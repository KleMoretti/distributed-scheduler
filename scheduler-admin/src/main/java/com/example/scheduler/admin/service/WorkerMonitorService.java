package com.example.scheduler.admin.service;

import com.example.scheduler.common.constant.RedisKeys;
import com.example.scheduler.common.constant.SchedulerRouting;
import com.example.scheduler.common.dto.WorkerNodeInfo;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

@Service
public class WorkerMonitorService {

    private final StringRedisTemplate redisTemplate;

    public WorkerMonitorService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public List<WorkerNodeInfo> listAliveWorkers(String appName) {
        return listAliveWorkers(appName, System.currentTimeMillis());
    }

    public List<WorkerNodeInfo> listAliveWorkers(String appName, long nowMs) {
        Set<ZSetOperations.TypedTuple<String>> tuples = redisTemplate.opsForZSet()
                .rangeByScoreWithScores(RedisKeys.WORKERS_ZSET, nowMs, Double.POSITIVE_INFINITY);
        if (tuples == null || tuples.isEmpty()) {
            return Collections.emptyList();
        }
        String targetApp = (appName == null || appName.isBlank()) ? null : SchedulerRouting.normalizeAppName(appName);
        List<WorkerNodeInfo> result = new ArrayList<>();
        for (ZSetOperations.TypedTuple<String> tuple : tuples) {
            if (tuple.getValue() == null) {
                continue;
            }
            long expireAt = tuple.getScore() == null ? 0L : tuple.getScore().longValue();
            WorkerNodeInfo info = WorkerNodeInfo.decodeMember(tuple.getValue(), expireAt, nowMs);
            if (targetApp == null || targetApp.equals(info.getAppName())) {
                result.add(info);
            }
        }
        result.sort(Comparator.comparing(WorkerNodeInfo::getAppName).thenComparing(WorkerNodeInfo::getWorkerId));
        return result;
    }
}
