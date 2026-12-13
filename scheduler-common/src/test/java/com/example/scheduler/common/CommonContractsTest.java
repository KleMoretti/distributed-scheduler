package com.example.scheduler.common;

import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.constant.MisfireStrategy;
import com.example.scheduler.common.constant.RetryTier;
import com.example.scheduler.common.constant.SchedulerRouting;
import com.example.scheduler.common.dto.ApiResponse;
import com.example.scheduler.common.dto.CallbackFrame;
import com.example.scheduler.common.dto.JobMessage;
import com.example.scheduler.common.dto.WorkerNodeInfo;
import com.example.scheduler.common.util.CronUtils;
import com.example.scheduler.common.util.JacksonUtil;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CommonContractsTest {

    @Test
    void cronUtilsComputesNextTriggerDeterministically() {
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        long base = ZonedDateTime.of(2026, 12, 13, 10, 0, 0, 0, zone).toInstant().toEpochMilli();
        long next = CronUtils.nextTriggerTimeMillis("*/5 * * * * *", base, zone);
        assertThat(next).isEqualTo(base + 5_000L);
        assertThatThrownBy(() -> CronUtils.validate("invalid cron"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retryTierMapsAttemptsWithoutHeadOfLineBlocking() {
        assertThat(RetryTier.forNextAttempt(1)).isEqualTo(RetryTier.TIER_1);
        assertThat(RetryTier.forNextAttempt(2)).isEqualTo(RetryTier.TIER_2);
        assertThat(RetryTier.forNextAttempt(3)).isEqualTo(RetryTier.TIER_3);
        assertThat(RetryTier.forNextAttempt(9)).isEqualTo(RetryTier.TIER_3);
    }

    @Test
    void callbackFramePreservesCommasNewlinesAndUnicode() {
        CallbackFrame frame = CallbackFrame.finalResult(
                101L, 7L, "worker-1", JobLogStatus.FAILED, 1, 0, 4,
                1_000L, 2_000L, "err,line1\nline2,\"quoted\",中文");
        byte[] bytes = JacksonUtil.toJsonBytes(frame);
        CallbackFrame decoded = JacksonUtil.fromJsonBytes(bytes, CallbackFrame.class);

        assertThat(decoded.getFrameType()).isEqualTo(CallbackFrame.FrameType.FINAL);
        assertThat(decoded.getLogId()).isEqualTo(101L);
        assertThat(decoded.getMessage()).isEqualTo("err,line1\nline2,\"quoted\",中文");
    }

    @Test
    void jobMessageRoundTripsAllContractFields() {
        JobMessage message = new JobMessage(
                1001L, 42L, "emailJob", "p1", 30, 3, 0, 1, 4, 1_700_000_000_000L);
        JobMessage restored = JacksonUtil.fromJson(JacksonUtil.toJson(message), JobMessage.class);
        assertThat(restored.getLogId()).isEqualTo(1001L);
        assertThat(restored.getTimeoutSeconds()).isEqualTo(30);
        assertThat(restored.getMaxRetry()).isEqualTo(3);
        assertThat(restored.getTriggerTimeMillis()).isEqualTo(1_700_000_000_000L);
        assertThat(MisfireStrategy.fromString("ignore")).isEqualTo(MisfireStrategy.IGNORE);
        assertThat(MisfireStrategy.fromString(null)).isEqualTo(MisfireStrategy.FIRE_ONCE);
    }

    @Test
    void schedulerRoutingAndWorkerMemberEncodingWorkDeterministically() {
        assertThat(SchedulerRouting.normalizeAppName(null)).isEqualTo("default");
        assertThat(SchedulerRouting.normalizeAppName(" order-svc ")).isEqualTo("order-svc");
        assertThat(SchedulerRouting.jobRoutingKey("scheduler.job.route", "default")).isEqualTo("scheduler.job.route");
        assertThat(SchedulerRouting.jobRoutingKey("scheduler.job.route", "order-svc")).isEqualTo("scheduler.job.route.order-svc");
        assertThat(SchedulerRouting.jobQueueName("scheduler.job.queue", "order-svc")).isEqualTo("scheduler.job.queue.order-svc");
        assertThat(SchedulerRouting.retryRoutingKey("scheduler.job.retry.5s", "order-svc")).isEqualTo("scheduler.job.retry.5s.order-svc");
        assertThatThrownBy(() -> SchedulerRouting.normalizeAppName("bad/app name"))
                .isInstanceOf(IllegalArgumentException.class);

        String encoded = WorkerNodeInfo.encodeMember("order-svc", "worker-1", "10.0.0.1:8082");
        assertThat(encoded).isEqualTo("order-svc|worker-1|10.0.0.1:8082");
        WorkerNodeInfo decoded = WorkerNodeInfo.decodeMember(encoded, 200_000L, 100_000L);
        assertThat(decoded.getAppName()).isEqualTo("order-svc");
        assertThat(decoded.getWorkerId()).isEqualTo("worker-1");
        assertThat(decoded.getAddress()).isEqualTo("10.0.0.1:8082");
        assertThat(decoded.isAlive()).isTrue();

        // Backward compatible with legacy format
        WorkerNodeInfo legacy = WorkerNodeInfo.decodeMember("worker-9:10.0.0.9:8082", 50_000L, 100_000L);
        assertThat(legacy.getAppName()).isEqualTo("default");
        assertThat(legacy.getWorkerId()).isEqualTo("worker-9");
        assertThat(legacy.getAddress()).isEqualTo("10.0.0.9:8082");
        assertThat(legacy.isAlive()).isFalse();

        ApiResponse<String> ok = ApiResponse.ok("done");
        assertThat(ok.getCode()).isEqualTo(200);
        assertThat(ok.getData()).isEqualTo("done");
    }
}
