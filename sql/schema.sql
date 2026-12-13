CREATE TABLE IF NOT EXISTS job_info (
    id BIGINT PRIMARY KEY AUTO_INCREMENT COMMENT '任务ID',
    job_name VARCHAR(128) NOT NULL COMMENT '任务名称',
    app_name VARCHAR(64) NOT NULL DEFAULT 'default' COMMENT '执行器分组/应用名',
    cron VARCHAR(64) NOT NULL COMMENT '6位Spring Cron表达式',
    handler_name VARCHAR(128) NOT NULL COMMENT '执行器名称',
    param VARCHAR(255) DEFAULT '' COMMENT '任务参数',
    status INT NOT NULL DEFAULT 1 COMMENT '任务状态: 0停止 1运行',
    retry_count INT NOT NULL DEFAULT 0 COMMENT '最大失败重试次数',
    timeout INT NOT NULL DEFAULT 0 COMMENT '超时时间(秒, 0表示不限)',
    shard_total INT NOT NULL DEFAULT 1 COMMENT '分片总数(>=1)',
    next_trigger_time BIGINT NOT NULL DEFAULT 0 COMMENT '下次触发时间戳(epoch ms)',
    misfire_strategy VARCHAR(16) NOT NULL DEFAULT 'FIRE_ONCE' COMMENT '过期策略: IGNORE / FIRE_ONCE',
    create_time DATETIME COMMENT '创建时间',
    update_time DATETIME COMMENT '更新时间',
    INDEX idx_status_next_trigger (status, next_trigger_time),
    INDEX idx_app_status_next_trigger (app_name, status, next_trigger_time)
) COMMENT='任务定义表';

CREATE TABLE IF NOT EXISTS job_log (
    id BIGINT PRIMARY KEY AUTO_INCREMENT COMMENT '日志主键ID(全局幂等凭证)',
    job_id BIGINT NOT NULL COMMENT '任务ID',
    app_name VARCHAR(64) NOT NULL DEFAULT 'default' COMMENT '执行器分组/应用名',
    worker VARCHAR(128) COMMENT '执行节点标识',
    shard_index INT NOT NULL DEFAULT 0 COMMENT '分片索引(0-based)',
    shard_total INT NOT NULL DEFAULT 1 COMMENT '分片总数',
    attempt INT NOT NULL DEFAULT 0 COMMENT '当前重试次数(0为首次)',
    trigger_time BIGINT NOT NULL DEFAULT 0 COMMENT '计划触发时间戳(epoch ms)',
    start_time DATETIME COMMENT '开始执行时间',
    start_time_ms BIGINT NOT NULL DEFAULT 0 COMMENT '开始执行时间戳(epoch ms)',
    heartbeat_time_ms BIGINT NOT NULL DEFAULT 0 COMMENT '执行心跳租约时间戳(epoch ms)',
    end_time DATETIME COMMENT '执行结束时间',
    status INT NOT NULL DEFAULT 0 COMMENT '0:WAITING 1:RUNNING 2:SUCCESS 3:FAILED 4:TIMEOUT_KILLED 5:ABORTED',
    version INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    message TEXT COMMENT '执行日志详情',
    INDEX idx_job_id_id (job_id, id),
    INDEX idx_status_start_ms (status, start_time_ms),
    INDEX idx_status_heartbeat_ms (status, heartbeat_time_ms),
    INDEX idx_status_trigger (status, trigger_time),
    INDEX idx_end_time (end_time)
) COMMENT='任务执行日志表';

CREATE TABLE IF NOT EXISTS job_outbox (
    id BIGINT PRIMARY KEY AUTO_INCREMENT COMMENT 'Outbox主键ID',
    log_id BIGINT NOT NULL COMMENT '关联job_log.id',
    exchange VARCHAR(128) NOT NULL COMMENT '目标Exchange',
    routing_key VARCHAR(128) NOT NULL COMMENT '目标RoutingKey',
    payload TEXT NOT NULL COMMENT '消息JSON载荷',
    status TINYINT NOT NULL DEFAULT 0 COMMENT '0:INIT 1:SENT 2:DEAD',
    retry_count INT NOT NULL DEFAULT 0 COMMENT '补偿重投次数',
    next_retry_time BIGINT NOT NULL DEFAULT 0 COMMENT '下次补偿扫描时间(epoch ms)',
    create_time DATETIME COMMENT '创建时间',
    update_time DATETIME COMMENT '更新时间',
    UNIQUE KEY uk_outbox_log_id (log_id),
    INDEX idx_outbox_status_next_retry (status, next_retry_time),
    INDEX idx_outbox_status_update (status, update_time)
) COMMENT='本地事务消息发件箱表';
