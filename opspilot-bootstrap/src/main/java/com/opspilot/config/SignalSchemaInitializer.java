package com.opspilot.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 幂等初始化通用信号与 API Key 审计表（与 docker/mysql/init/02-signal-apikey.sql 对齐），
 * 避免存量 MySQL 数据卷升级后缺少新表。
 */
@Component
@ConditionalOnProperty(name = "opspilot.schema.auto-init", havingValue = "true", matchIfMissing = true)
public class SignalSchemaInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SignalSchemaInitializer.class);

    private final JdbcTemplate jdbc;

    public SignalSchemaInitializer(@Qualifier("opspilotJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ops_signal (
                      id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                      source VARCHAR(32) NOT NULL,
                      service_name VARCHAR(128) NULL,
                      severity VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN',
                      message TEXT NULL,
                      signal_time VARCHAR(64) NULL,
                      attributes_json JSON NULL,
                      fingerprint VARCHAR(128) NOT NULL,
                      ticket_id BIGINT NULL COMMENT '关联工单，可空',
                      create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                      KEY idx_signal_service_time (service_name, create_time),
                      KEY idx_signal_fingerprint (fingerprint, create_time),
                      KEY idx_signal_ticket (ticket_id)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ops_api_key (
                      id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                      key_name VARCHAR(64) NOT NULL,
                      key_hash VARCHAR(128) NOT NULL COMMENT 'SHA-256 hex，不存明文',
                      key_prefix VARCHAR(16) NOT NULL,
                      role VARCHAR(32) NOT NULL DEFAULT 'VIEWER',
                      enabled TINYINT(1) NOT NULL DEFAULT 1,
                      daily_quota INT NOT NULL DEFAULT 0 COMMENT '每日调用上限，0或空表示不限',
                      last_used_at DATETIME(3) NULL,
                      create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                      UNIQUE KEY uk_api_key_hash (key_hash)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
            Integer hasDailyQuota = jdbc.queryForObject("""
                    SELECT COUNT(*)
                    FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE()
                      AND TABLE_NAME = 'ops_api_key'
                      AND COLUMN_NAME = 'daily_quota'
                    """, Integer.class);
            if (hasDailyQuota == null || hasDailyQuota == 0) {
                jdbc.execute("ALTER TABLE ops_api_key ADD COLUMN daily_quota INT NOT NULL DEFAULT 0 COMMENT '每日调用上限，0或空表示不限' AFTER enabled");
                log.info("已幂等补充 ops_api_key.daily_quota 列");
            }
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ops_api_audit (
                      id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                      api_key_id BIGINT NULL,
                      principal VARCHAR(64) NULL,
                      method VARCHAR(8) NOT NULL,
                      path VARCHAR(255) NOT NULL,
                      status_code INT NULL,
                      cost_ms BIGINT NOT NULL DEFAULT 0,
                      create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                      KEY idx_audit_key_time (api_key_id, create_time),
                      KEY idx_audit_path_time (path, create_time)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
            log.info("通用信号与 API Key 表结构校验完成（ops_signal / ops_api_key / ops_api_audit）");
        } catch (Exception ex) {
            log.warn("自动校验 ops_signal/ops_api_key/ops_api_audit 表失败（如无 DDL 权限请手动执行 docker/mysql/init/02-signal-apikey.sql）: {}", ex.getMessage());
        }
    }
}
