-- 通用信号落库 + API Key + 调用审计（2026-12-19 深改）
USE opspilot;
CREATE TABLE IF NOT EXISTS ops_signal (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 source VARCHAR(32) NOT NULL, service_name VARCHAR(128) NULL,
 severity VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN',
 message TEXT NULL, signal_time VARCHAR(64) NULL,
 attributes_json JSON NULL, fingerprint VARCHAR(128) NOT NULL,
 ticket_id BIGINT NULL COMMENT '关联工单，可空',
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 KEY idx_signal_service_time (service_name, create_time),
 KEY idx_signal_fingerprint (fingerprint, create_time),
 KEY idx_signal_ticket (ticket_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS ops_api_key (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 key_name VARCHAR(64) NOT NULL, key_hash VARCHAR(128) NOT NULL COMMENT 'SHA-256 hex，不存明文',
 key_prefix VARCHAR(16) NOT NULL, role VARCHAR(32) NOT NULL DEFAULT 'VIEWER',
 enabled TINYINT(1) NOT NULL DEFAULT 1,
 daily_quota INT NOT NULL DEFAULT 0 COMMENT '每日调用上限，0或空表示不限',
 last_used_at DATETIME(3) NULL,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 UNIQUE KEY uk_api_key_hash (key_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS ops_api_audit (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
 api_key_id BIGINT NULL, principal VARCHAR(64) NULL,
 method VARCHAR(8) NOT NULL, path VARCHAR(255) NOT NULL,
 status_code INT NULL, cost_ms BIGINT NOT NULL DEFAULT 0,
 create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 KEY idx_audit_key_time (api_key_id, create_time),
 KEY idx_audit_path_time (path, create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
