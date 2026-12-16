package com.example.scheduler.core.integration;

import com.example.scheduler.common.constant.OutboxStatus;
import com.example.scheduler.core.config.RabbitMqConfig;
import com.example.scheduler.core.config.SchedulerEngineProperties;
import com.example.scheduler.core.config.SchedulerRabbitProperties;
import com.example.scheduler.core.engine.TimeWheelScheduleEngine;
import com.example.scheduler.core.outbox.OutboxService;
import com.example.scheduler.core.producer.JobProducer;
import org.awaitility.Awaitility;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class RealMiddlewareIntegrationIT {

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("distributed_scheduler")
            .withUsername("root")
            .withPassword("root");

    @Container
    static final RabbitMQContainer RABBITMQ = new RabbitMQContainer("rabbitmq:3.13-management");

    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbcTemplate;
    private DataSourceTransactionManager txManager;
    private CachingConnectionFactory connectionFactory;
    private RabbitTemplate rabbitTemplate;
    private SchedulerRabbitProperties rabbitProps;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = new DriverManagerDataSource(
                MYSQL.getJdbcUrl() + "?useUnicode=true&characterEncoding=utf8&rewriteBatchedStatements=true",
                MYSQL.getUsername(),
                MYSQL.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
        txManager = new DataSourceTransactionManager(dataSource);

        String schema = Files.readString(Path.of("../sql/schema.sql"));
        for (String stmt : schema.split(";")) {
            if (!stmt.isBlank()) {
                jdbcTemplate.execute(stmt);
            }
        }
        jdbcTemplate.execute("TRUNCATE TABLE job_outbox");
        jdbcTemplate.execute("TRUNCATE TABLE job_log");
        jdbcTemplate.execute("TRUNCATE TABLE job_info");

        rabbitProps = new SchedulerRabbitProperties();
        // Shorter tier TTLs for fast integration verification while preserving queue-level TTL separation
        rabbitProps.setRetry5sDelayMs(1_500L);
        rabbitProps.setRetry15sDelayMs(6_000L);
        rabbitProps.setRetry60sDelayMs(12_000L);

        connectionFactory = new CachingConnectionFactory(RABBITMQ.getHost(), RABBITMQ.getAmqpPort());
        connectionFactory.setUsername(RABBITMQ.getAdminUsername());
        connectionFactory.setPassword(RABBITMQ.getAdminPassword());
        connectionFactory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);

        RabbitAdmin admin = new RabbitAdmin(connectionFactory);
        RabbitMqConfig cfg = new RabbitMqConfig();
        declareTopology(admin, cfg, rabbitProps);
        admin.purgeQueue(rabbitProps.getQueue(), true);

        rabbitTemplate = new RabbitTemplate(connectionFactory);
    }

    private void declareTopology(AmqpAdmin admin, RabbitMqConfig cfg, SchedulerRabbitProperties p) {
        var jobEx = cfg.schedulerJobExchange(p);
        var retryEx = cfg.schedulerRetryExchange(p);
        var jobQ = cfg.schedulerJobQueue(p);
        var q5 = cfg.schedulerRetry5sQueue(p);
        var q15 = cfg.schedulerRetry15sQueue(p);
        var q60 = cfg.schedulerRetry60sQueue(p);

        admin.declareExchange(jobEx);
        admin.declareExchange(retryEx);
        admin.declareQueue(jobQ);
        admin.declareQueue(q5);
        admin.declareQueue(q15);
        admin.declareQueue(q60);
        admin.declareBinding(cfg.schedulerJobBinding(jobQ, jobEx, p));
        admin.declareBinding(cfg.schedulerRetry5sBinding(q5, retryEx, p));
        admin.declareBinding(cfg.schedulerRetry15sBinding(q15, retryEx, p));
        admin.declareBinding(cfg.schedulerRetry60sBinding(q60, retryEx, p));
    }

    @Test
    void tieredRetryQueuesEliminateHeadOfLineBlockingOnRealRabbitMq() {
        try {
            // Publish slower tier (6s) FIRST, then faster tier (1.5s) SECOND
            rabbitTemplate.convertAndSend(rabbitProps.getRetryExchange(), rabbitProps.getRetry15sRouteKey(), "slow-tier");
            rabbitTemplate.convertAndSend(rabbitProps.getRetryExchange(), rabbitProps.getRetry5sRouteKey(), "fast-tier");

            List<String> arrivedOrder = new ArrayList<>();
            Awaitility.await().atMost(Duration.ofSeconds(12)).untilAsserted(() -> {
                Message msg = rabbitTemplate.receive(rabbitProps.getQueue(), 200);
                if (msg != null) {
                    arrivedOrder.add(new String(msg.getBody(), StandardCharsets.UTF_8));
                }
                assertThat(arrivedOrder).hasSize(2);
            });

            // Fast-tier message MUST arrive BEFORE slow-tier message (zero HOL blocking)
            assertThat(arrivedOrder).containsExactly("fast-tier", "slow-tier");
        } finally {
            connectionFactory.destroy();
        }
    }

    private static String cronFarFrom(long nowMs) {
        LocalDateTime dt = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault());
        int targetMinute = (dt.getMinute() + 30) % 60;
        return String.format("0 %d * * * *", targetMinute);
    }

    @Test
    void flywayBaselineVersion2SucceedsOnSchemaSqlPreloadedMysql() {
        try {
            jdbcTemplate.execute("DROP TABLE IF EXISTS flyway_schema_history");
            Flyway flyway = Flyway.configure()
                    .dataSource(dataSource)
                    .baselineOnMigrate(true)
                    .baselineVersion("2")
                    .locations("classpath:db/migration")
                    .load();
            var result = flyway.migrate();
            assertThat(result.success).isTrue();
            assertThat(flyway.info().current()).isNotNull();
            assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("2");
        } finally {
            connectionFactory.destroy();
        }
    }

    @Test
    void realMysqlSkipLockedAndOutboxPublisherConfirmAchieveZeroDuplicatesAndAllSent() throws Exception {
        OutboxService outboxService = new OutboxService(jdbcTemplate, rabbitProps);
        JobProducer producer = new JobProducer(rabbitTemplate, outboxService);
        SchedulerEngineProperties engineProps = new SchedulerEngineProperties();
        engineProps.setEnabled(false);
        engineProps.setPreReadBatchSize(60);

        long now = System.currentTimeMillis();
        String cron = cronFarFrom(now);
        Timestamp ts = Timestamp.valueOf(LocalDateTime.now());
        for (int i = 0; i < 100; i++) {
            jdbcTemplate.update(
                    "INSERT INTO job_info(job_name, cron, handler_name, param, status, retry_count, timeout, "
                            + "shard_total, next_trigger_time, misfire_strategy, create_time, update_time) "
                            + "VALUES(?,?,?,?,1,0,10,1,?,'FIRE_ONCE',?,?)",
                    "it-job-" + i, cron, "emailJob", "p-" + i, now - 200, ts, ts);
        }

        TimeWheelScheduleEngine core1 = new TimeWheelScheduleEngine(
                jdbcTemplate, txManager, outboxService, producer, engineProps);
        TimeWheelScheduleEngine core2 = new TimeWheelScheduleEngine(
                jdbcTemplate, txManager, outboxService, producer, engineProps);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            Future<Integer> f1 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return core1.preReadOnce(now).size();
            });
            Future<Integer> f2 = pool.submit(() -> {
                ready.countDown();
                go.await();
                return core2.preReadOnce(now).size();
            });

            ready.await(5, TimeUnit.SECONDS);
            go.countDown();
            int firstRound = f1.get(15, TimeUnit.SECONDS) + f2.get(15, TimeUnit.SECONDS);
            int remainder = core1.preReadOnce(now).size();
            assertThat(firstRound + remainder).isEqualTo(100);

            Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                Long sentCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM job_outbox WHERE status = ?", Long.class, OutboxStatus.SENT);
                assertThat(sentCount).isEqualTo(100L);
            });

            int receivedFromBroker = 0;
            while (rabbitTemplate.receive(rabbitProps.getQueue(), 300) != null) {
                receivedFromBroker++;
            }
            assertThat(receivedFromBroker).isEqualTo(100);
        } finally {
            core1.stop();
            core2.stop();
            pool.shutdownNow();
            connectionFactory.destroy();
        }
    }
}
