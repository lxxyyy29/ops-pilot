package com.opspilot.standalone;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 免 Docker 单机版 H2 控制面表结构幂等初始化（仅 standalone profile 生效）：
 * - 对齐 docker/mysql/init/01~04 全部 12 张控制面表
 * - JSON 列统一存为 LONGTEXT，避免 H2 2.2.224 将 JSON 列读取为双引号转义字符串
 */
@Component
@Profile("standalone")
@Order(1)
public class StandaloneSchemaInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StandaloneSchemaInitializer.class);
    private final JdbcTemplate jdbc;

    public StandaloneSchemaInitializer(@Qualifier("opspilotJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        // 已在 StandaloneDataSourceConfig 创建 JdbcTemplate 时幂等执行，此处保留兜底
        ensureAllTables(jdbc);
    }

    public static void ensureAllTables(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_ticket (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  ticket_no VARCHAR(32) NOT NULL, service_name VARCHAR(64) NOT NULL,
                  alert_fingerprint VARCHAR(128) NOT NULL, active_fingerprint VARCHAR(128) NULL,
                  fault_domain VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN', severity VARCHAR(8) NOT NULL DEFAULT 'P1',
                  status VARCHAR(32) NOT NULL DEFAULT 'PENDING', diagnosis_mode VARCHAR(16) NOT NULL DEFAULT 'AI',
                  alert_count INT NOT NULL DEFAULT 1, last_fired_at DATETIME(3) NOT NULL,
                  alert_payload LONGTEXT NOT NULL, target_project_id BIGINT NULL,
                  rca_summary TEXT NULL, rca_verdict_json LONGTEXT NULL, evidence_snapshot LONGTEXT NULL,
                  reinvestigate_count TINYINT NOT NULL DEFAULT 0, owner_node VARCHAR(64) NULL,
                  heartbeat_time DATETIME(3) NULL, version INT NOT NULL DEFAULT 0,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                  UNIQUE KEY uk_ticket_no (ticket_no), UNIQUE KEY uk_active_fingerprint (active_fingerprint),
                  KEY idx_service_name (service_name), KEY idx_target_project (target_project_id),
                  KEY idx_fingerprint_create (alert_fingerprint, create_time), KEY idx_status_heartbeat (status, heartbeat_time))
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_target_project (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  project_key VARCHAR(64) NOT NULL, display_name VARCHAR(128) NOT NULL,
                  project_type VARCHAR(32) NOT NULL DEFAULT 'GENERIC', source_mode VARCHAR(16) NOT NULL DEFAULT 'NONE',
                  repo_root VARCHAR(512) NULL, git_repo_url VARCHAR(512) NULL, git_branch VARCHAR(64) NULL DEFAULT 'main',
                  base_package VARCHAR(128) NULL, topology_json LONGTEXT NOT NULL, log_sources_json LONGTEXT NOT NULL,
                  probe_config_json LONGTEXT NULL, patrol_enabled TINYINT(1) NOT NULL DEFAULT 0,
                  patrol_interval_sec INT NOT NULL DEFAULT 60, remediation_webhooks_json LONGTEXT NULL,
                  git_token_cipher VARCHAR(1024) NULL, signal_config_json LONGTEXT NULL,
                  enabled TINYINT(1) NOT NULL DEFAULT 1,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                  UNIQUE KEY uk_project_key (project_key))
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_ticket_action (
                  id BIGINT NOT NULL PRIMARY KEY, ticket_id BIGINT NOT NULL,
                  tool_name VARCHAR(64) NOT NULL, tool_params_json LONGTEXT NOT NULL,
                  risk_level VARCHAR(16) NOT NULL DEFAULT 'HIGH', approval_status VARCHAR(24) NOT NULL DEFAULT 'WAITING',
                  approver VARCHAR(64) NULL, reject_reason VARCHAR(255) NULL, execute_result TEXT NULL,
                  expire_time DATETIME(3) NOT NULL,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                  KEY idx_ticket_approval (ticket_id, approval_status), KEY idx_approval_expire (approval_status, expire_time))
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_ticket_event (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, ticket_id BIGINT NOT NULL,
                  event_type VARCHAR(32) NOT NULL, agent_name VARCHAR(32) NULL, payload_json LONGTEXT NOT NULL,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), KEY idx_ticket_seq (ticket_id, id))
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_audit_log (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, ticket_id BIGINT NOT NULL,
                  trace_id VARCHAR(64) NOT NULL, agent_name VARCHAR(32) NOT NULL, step_no INT NOT NULL,
                  step_type VARCHAR(16) NOT NULL, prompt_tokens INT NOT NULL DEFAULT 0,
                  completion_tokens INT NOT NULL DEFAULT 0, detail_json LONGTEXT NOT NULL,
                  cost_ms BIGINT NOT NULL DEFAULT 0,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  KEY idx_ticket_step (ticket_id, step_no), KEY idx_trace_id (trace_id))
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_mq_idempotent (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, biz_key VARCHAR(128) NOT NULL,
                  status TINYINT NOT NULL DEFAULT 0, lock_owner VARCHAR(64) NOT NULL,
                  lease_expire_time DATETIME(3) NOT NULL,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                  UNIQUE KEY uk_biz_key (biz_key))
                """);
        initAuxiliaryTables(jdbc);
        log.info("Standalone H2 控制面表结构初始化完成（12 张表）");
    }

    private static void initAuxiliaryTables(JdbcTemplate jdbc) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_signal (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, source VARCHAR(32) NOT NULL,
                  service_name VARCHAR(128) NULL, severity VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN',
                  message TEXT NULL, signal_time VARCHAR(64) NULL, attributes_json LONGTEXT NULL,
                  fingerprint VARCHAR(128) NOT NULL, ticket_id BIGINT NULL,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  KEY idx_signal_service_time (service_name, create_time),
                  KEY idx_signal_fingerprint (fingerprint, create_time), KEY idx_signal_ticket (ticket_id))
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_api_key (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, key_name VARCHAR(64) NOT NULL,
                  key_hash VARCHAR(128) NOT NULL, key_prefix VARCHAR(16) NOT NULL,
                  role VARCHAR(32) NOT NULL DEFAULT 'VIEWER', enabled TINYINT(1) NOT NULL DEFAULT 1,
                  daily_quota INT NOT NULL DEFAULT 0, last_used_at DATETIME(3) NULL,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  UNIQUE KEY uk_api_key_hash (key_hash))
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_api_audit (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, api_key_id BIGINT NULL,
                  principal VARCHAR(64) NULL, method VARCHAR(8) NOT NULL, path VARCHAR(255) NOT NULL,
                  status_code INT NULL, cost_ms BIGINT NOT NULL DEFAULT 0,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  KEY idx_audit_key_time (api_key_id, create_time), KEY idx_audit_path_time (path, create_time))
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_notify_channel (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, channel_name VARCHAR(64) NOT NULL,
                  channel_type VARCHAR(24) NOT NULL, webhook_url VARCHAR(512) NOT NULL,
                  secret_enc VARCHAR(512) NULL, callback_secret_enc VARCHAR(512) NULL,
                  interactive_enabled TINYINT(1) NOT NULL DEFAULT 0, enabled TINYINT(1) NOT NULL DEFAULT 1,
                  subscribed_events VARCHAR(255) NOT NULL DEFAULT 'TICKET_CREATED,RCA_READY,PENDING_APPROVAL,EXECUTION_RESULT,MANUAL_REQUIRED',
                  project_key VARCHAR(64) NULL, approver_allowlist VARCHAR(512) NULL,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                  KEY idx_notify_channel_type_enabled (channel_type, enabled), KEY idx_notify_channel_project (project_key))
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_notify_delivery (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, channel_id BIGINT NOT NULL,
                  ticket_id BIGINT NULL, event_type VARCHAR(32) NOT NULL, status VARCHAR(16) NOT NULL,
                  http_status INT NULL, attempts INT NOT NULL DEFAULT 1, error_msg VARCHAR(512) NULL,
                  cost_ms BIGINT NOT NULL DEFAULT 0,
                  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  KEY idx_notify_delivery_channel_time (channel_id, create_time), KEY idx_notify_delivery_ticket (ticket_id))
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ops_action_item (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, ticket_no VARCHAR(64) NOT NULL,
                  title VARCHAR(200) NOT NULL, owner VARCHAR(64) NULL, due_date DATE NULL,
                  status VARCHAR(16) NOT NULL DEFAULT 'OPEN', source VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
                  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                  done_at DATETIME(3) NULL,
                  KEY idx_action_item_ticket (ticket_no, id), KEY idx_action_item_status (status, due_date),
                  UNIQUE KEY uk_action_item_ticket_title (ticket_no, title))
                """);
    }
}
