-- 多渠道 IM 通知配置与投递审计表（2026-12-20 P0-2）
USE opspilot;

CREATE TABLE IF NOT EXISTS ops_notify_channel (
    id                  BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    channel_name        VARCHAR(64)  NOT NULL,
    channel_type        VARCHAR(24)  NOT NULL COMMENT 'feishu/dingtalk/wecom/slack/webhook',
    webhook_url         VARCHAR(512) NOT NULL,
    secret_enc          VARCHAR(512) NULL COMMENT 'AES-256-GCM 加密的推送签名密钥，不存明文',
    callback_secret_enc VARCHAR(512) NULL COMMENT 'AES-256-GCM 加密的卡片回调验签密钥，不存明文',
    interactive_enabled TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否启用卡片内审批回调',
    enabled             TINYINT(1)   NOT NULL DEFAULT 1,
    subscribed_events   VARCHAR(255) NOT NULL DEFAULT 'TICKET_CREATED,RCA_READY,PENDING_APPROVAL,EXECUTION_RESULT,MANUAL_REQUIRED',
    project_key         VARCHAR(64)  NULL COMMENT '为空表示接收全部项目通知',
    approver_allowlist  VARCHAR(512) NULL COMMENT '允许在卡片内审批的外部用户 ID（逗号分隔；空表示默认全部拒绝）',
    create_time         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY idx_notify_channel_type_enabled (channel_type, enabled),
    KEY idx_notify_channel_project (project_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS ops_notify_delivery (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    channel_id  BIGINT       NOT NULL,
    ticket_id   BIGINT       NULL,
    event_type  VARCHAR(32)  NOT NULL,
    status      VARCHAR(16)  NOT NULL COMMENT 'SUCCESS/FAILED',
    http_status INT          NULL,
    attempts    INT          NOT NULL DEFAULT 1,
    error_msg   VARCHAR(512) NULL,
    cost_ms     BIGINT       NOT NULL DEFAULT 0,
    create_time DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_notify_delivery_channel_time (channel_id, create_time),
    KEY idx_notify_delivery_ticket (ticket_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
