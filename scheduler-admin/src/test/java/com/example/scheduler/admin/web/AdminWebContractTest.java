package com.example.scheduler.admin.web;

import com.example.scheduler.admin.controller.JobController;
import com.example.scheduler.admin.controller.WorkerController;
import com.example.scheduler.admin.service.JobManageService;
import com.example.scheduler.admin.service.WorkerMonitorService;
import com.example.scheduler.common.constant.RedisKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Set;

import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AdminWebContractTest {

    private MockMvc mockMvc;
    private JobManageService jobManageService;
    private ZSetOperations<String, String> zsetOps;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        jobManageService = mock(JobManageService.class);
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        zsetOps = mock(ZSetOperations.class);
        when(redisTemplate.opsForZSet()).thenReturn(zsetOps);

        WorkerMonitorService workerMonitorService = new WorkerMonitorService(redisTemplate);
        ApiKeyAuthFilter authFilter = new ApiKeyAuthFilter(true, "prod-secret-key");

        mockMvc = MockMvcBuilders
                .standaloneSetup(new JobController(jobManageService), new WorkerController(workerMonitorService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(authFilter)
                .build();
    }

    @Test
    void apiKeyFilterRejectsUnauthorizedAndAcceptsHeaderOrBearerToken() throws Exception {
        long future = System.currentTimeMillis() + 60_000L;
        when(zsetOps.rangeByScoreWithScores(eq(RedisKeys.WORKERS_ZSET), anyDouble(), eq(Double.POSITIVE_INFINITY)))
                .thenReturn(Set.of(
                        new DefaultTypedTuple<>("order-svc|worker-1|10.0.0.1:8082", (double) future),
                        new DefaultTypedTuple<>("default|worker-2|10.0.0.2:8082", (double) future)));

        // Missing API key -> 401
        mockMvc.perform(get("/api/workers"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        // Wrong API key -> 401
        mockMvc.perform(get("/api/workers").header(ApiKeyAuthFilter.HEADER_API_KEY, "wrong"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));

        // Valid X-API-Key with appName filter -> 200 ApiResponse
        mockMvc.perform(get("/api/workers")
                        .param("appName", "order-svc")
                        .header(ApiKeyAuthFilter.HEADER_API_KEY, "prod-secret-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].appName").value("order-svc"))
                .andExpect(jsonPath("$.data[0].workerId").value("worker-1"));

        // Valid Bearer token -> 200
        mockMvc.perform(get("/api/workers")
                        .header("Authorization", "Bearer prod-secret-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));
    }

    @Test
    void globalExceptionHandlerMapsIllegalArgumentToUnified400Response() throws Exception {
        when(jobManageService.updateCron(1L, "invalid"))
                .thenThrow(new IllegalArgumentException("Invalid 6-field Spring cron expression: invalid"));

        mockMvc.perform(put("/api/jobs/1/cron")
                        .param("cron", "invalid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(ApiKeyAuthFilter.HEADER_API_KEY, "prod-secret-key"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("Invalid 6-field Spring cron expression: invalid"));
    }
}
