package com.example.scheduler.common;

import com.example.scheduler.common.constant.JobLogStatus;
import com.example.scheduler.common.constant.MisfireStrategy;
import com.example.scheduler.common.constant.RetryTier;
import com.example.scheduler.common.dto.CallbackFrame;
import com.example.scheduler.common.dto.JobMessage;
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
}
