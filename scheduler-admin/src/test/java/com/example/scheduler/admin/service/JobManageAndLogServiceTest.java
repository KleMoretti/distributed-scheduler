package com.example.scheduler.admin.service;

import com.example.scheduler.admin.dto.PageResult;
import com.example.scheduler.admin.dto.UpdateJobBasicRequest;
import com.example.scheduler.admin.entity.JobInfo;
import com.example.scheduler.admin.entity.JobLog;
import com.example.scheduler.common.constant.JobLogStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JobManageAndLogServiceTest {

    private JdbcTemplate jdbcTemplate;
    private JobManageService jobManageService;
    private JobLogService jobLogService;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:admin_test_" + System.nanoTime() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa",
                "");
        jdbcTemplate = new JdbcTemplate(ds);
        String schema = Files.readString(Path.of("../sql/schema.sql"));
        for (String stmt : schema.split(";")) {
            if (!stmt.isBlank()) {
                jdbcTemplate.execute(stmt);
            }
        }
        jobManageService = new JobManageService(jdbcTemplate);
        jobLogService = new JobLogService(jdbcTemplate);
    }

    @Test
    void createUsesGeneratedKeyHolderAndMaintainsNextTriggerTimeOnLifecycleChanges() {
        JobInfo job = new JobInfo();
        job.setJobName("email-sync");
        job.setCron("*/5 * * * * *");
        job.setHandlerName("emailJob");
        job.setParam("hello");
        job.setStatus(1);
        job.setRetryCount(2);
        job.setTimeout(10);
        job.setShardTotal(3);
        job.setMisfireStrategy("IGNORE");

        Long id = jobManageService.create(job);
        assertThat(id).isPositive();

        List<JobInfo> list = jobManageService.list();
        assertThat(list).hasSize(1);
        assertThat(list.get(0).getNextTriggerTime()).isGreaterThan(System.currentTimeMillis() - 1000L);
        assertThat(list.get(0).getMisfireStrategy()).isEqualTo("IGNORE");

        // Pause clears next_trigger_time
        assertThat(jobManageService.updateStatus(id, 0)).isEqualTo(1);
        assertThat(jobManageService.list().get(0).getNextTriggerTime()).isEqualTo(0L);

        // Resume recalculates next_trigger_time
        assertThat(jobManageService.updateStatus(id, 1)).isEqualTo(1);
        assertThat(jobManageService.list().get(0).getNextTriggerTime()).isGreaterThan(0L);

        // Update cron recalculates next_trigger_time
        assertThat(jobManageService.updateCron(id, "0 */1 * * * *")).isEqualTo(1);
        assertThat(jobManageService.list().get(0).getCron()).isEqualTo("0 */1 * * * *");

        // Update basic info
        UpdateJobBasicRequest req = new UpdateJobBasicRequest();
        req.setJobName("email-sync-v2");
        req.setHandlerName("emailJob");
        req.setParam("world");
        req.setRetryCount(3);
        req.setTimeout(30);
        req.setShardTotal(4);
        req.setMisfireStrategy("FIRE_ONCE");
        assertThat(jobManageService.updateBasicInfo(id, req)).isEqualTo(1);
        assertThat(jobManageService.list().get(0).getShardTotal()).isEqualTo(4);

        // Invalid cron rejected
        assertThatThrownBy(() -> jobManageService.updateCron(id, "bad-cron"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void manualTriggerEnqueuesIndependentOutboxWithoutMutatingCronSchedule() {
        JobInfo job = new JobInfo();
        job.setJobName("report-gen");
        job.setAppName("billing-svc");
        job.setCron("0 0 2 * * *");
        job.setHandlerName("reportJob");
        job.setParam("date=2026-12-13");
        job.setStatus(0); // Stopped job can still be manually triggered
        job.setRetryCount(2);
        job.setTimeout(60);
        job.setShardTotal(3);

        Long id = jobManageService.create(job);
        assertThat(jobManageService.list("billing-svc")).hasSize(1);
        assertThat(jobManageService.list("other-svc")).isEmpty();

        int shardsEnqueued = jobManageService.triggerNow(id);
        assertThat(shardsEnqueued).isEqualTo(3);

        // next_trigger_time remains untouched (still 0 because job is stopped)
        assertThat(jobManageService.list("billing-svc").get(0).getNextTriggerTime()).isEqualTo(0L);

        Long logCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM job_log WHERE job_id = ? AND app_name = 'billing-svc'", Long.class, id);
        Long outboxCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM job_outbox WHERE routing_key = 'scheduler.job.route.billing-svc'", Long.class);
        assertThat(logCount).isEqualTo(3L);
        assertThat(outboxCount).isEqualTo(3L);
    }

    @Test
    void jobLogServiceReturnsV2FieldsAndFiltersByStatus() {
        long nowMs = System.currentTimeMillis();
        Timestamp nowTs = Timestamp.valueOf(LocalDateTime.now());
        jdbcTemplate.update(
                "INSERT INTO job_log(job_id, worker, shard_index, shard_total, attempt, trigger_time, "
                        + "start_time, start_time_ms, end_time, status, version, message) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                10L, "worker-1", 1, 4, 2, nowMs - 1000, nowTs, nowMs - 500, nowTs,
                JobLogStatus.TIMEOUT_KILLED, 3, "timed out after 5s");

        PageResult<JobLog> page = jobLogService.page(10L, JobLogStatus.TIMEOUT_KILLED, null, null, 1, 10);
        assertThat(page.getTotal()).isEqualTo(1);
        JobLog record = page.getRecords().get(0);
        assertThat(record.getShardIndex()).isEqualTo(1);
        assertThat(record.getShardTotal()).isEqualTo(4);
        assertThat(record.getAttempt()).isEqualTo(2);
        assertThat(record.getStatusLabel()).isEqualTo("TIMEOUT_KILLED");
        assertThat(record.getVersion()).isEqualTo(3);
    }
}
