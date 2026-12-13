ALTER TABLE job_info
    ADD COLUMN app_name VARCHAR(64) NOT NULL DEFAULT 'default' COMMENT '执行器分组/应用名' AFTER job_name,
    ADD INDEX idx_app_status_next_trigger (app_name, status, next_trigger_time);

ALTER TABLE job_log
    ADD COLUMN app_name VARCHAR(64) NOT NULL DEFAULT 'default' COMMENT '执行器分组/应用名' AFTER job_id,
    ADD COLUMN heartbeat_time_ms BIGINT NOT NULL DEFAULT 0 COMMENT '执行心跳租约时间戳(epoch ms)' AFTER start_time_ms,
    ADD INDEX idx_status_heartbeat_ms (status, heartbeat_time_ms),
    ADD INDEX idx_end_time (end_time);

ALTER TABLE job_outbox
    ADD INDEX idx_outbox_status_update (status, update_time);
