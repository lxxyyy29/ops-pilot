-- ============================================================
-- OpsPilot MySQL 8.0 初始化脚本（控制面库 + 靶场数据面隔离库）
-- ============================================================

CREATE DATABASE IF NOT EXISTS opspilot DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE IF NOT EXISTS opspilot_sim DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

USE opspilot;

-- 1. 排障工单主表（含 active_fingerprint 条件唯一键）
CREATE TABLE IF NOT EXISTS ops_ticket (
    id                  BIGINT        NOT NULL AUTO_INCREMENT PRIMARY KEY,
    ticket_no           VARCHAR(32)   NOT NULL,
    service_name        VARCHAR(64)   NOT NULL,
    alert_fingerprint   VARCHAR(128)  NOT NULL,
    active_fingerprint  VARCHAR(128)  NULL COMMENT '活跃态填指纹，终态置NULL，利用UNIQUE允许多个NULL实现活跃唯一+终态重建',
    fault_domain        VARCHAR(16)   NOT NULL DEFAULT 'UNKNOWN',
    severity            VARCHAR(8)    NOT NULL DEFAULT 'P1',
    status              VARCHAR(32)   NOT NULL DEFAULT 'PENDING',
    diagnosis_mode      VARCHAR(16)   NOT NULL DEFAULT 'AI',
    alert_count         INT           NOT NULL DEFAULT 1,
    last_fired_at       DATETIME(3)   NOT NULL,
    alert_payload       JSON          NOT NULL,
    target_project_id   BIGINT        NULL COMMENT '关联通用接入项目ID，内置四域靶场工单为NULL',
    rca_summary         TEXT          NULL,
    rca_verdict_json    TEXT          NULL COMMENT '结构化故障锁定结论（RcaVerdict JSON）',
    evidence_snapshot   JSON          NULL,
    reinvestigate_count TINYINT       NOT NULL DEFAULT 0,
    owner_node          VARCHAR(64)   NULL,
    heartbeat_time      DATETIME(3)   NULL,
    version             INT           NOT NULL DEFAULT 0,
    create_time         DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time         DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_ticket_no (ticket_no),
    UNIQUE KEY uk_active_fingerprint (active_fingerprint),
    KEY idx_service_name (service_name),
    KEY idx_target_project (target_project_id),
    KEY idx_fingerprint_create (alert_fingerprint, create_time),
    KEY idx_status_heartbeat (status, heartbeat_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 1.1 通用接入项目档案表（支持本地自动发现、远端日志HTTP、Git沙箱、定时巡检与自愈Webhook）
CREATE TABLE IF NOT EXISTS ops_target_project (
    id                        BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    project_key               VARCHAR(64)  NOT NULL,
    display_name              VARCHAR(128) NOT NULL,
    project_type              VARCHAR(32)  NOT NULL DEFAULT 'GENERIC',
    source_mode               VARCHAR(16)  NOT NULL DEFAULT 'NONE',
    repo_root                 VARCHAR(512) NULL,
    git_repo_url              VARCHAR(512) NULL,
    git_branch                VARCHAR(64)  NULL DEFAULT 'main',
    base_package              VARCHAR(128) NULL,
    topology_json             JSON         NOT NULL,
    log_sources_json          JSON         NOT NULL,
    probe_config_json         JSON         NULL,
    patrol_enabled            TINYINT(1)   NOT NULL DEFAULT 0,
    patrol_interval_sec       INT          NOT NULL DEFAULT 60,
    remediation_webhooks_json JSON         NULL,
    git_token_cipher          VARCHAR(1024) NULL COMMENT '私有仓库令牌 AES-256-GCM 密文（永不回显）',
    signal_config_json        JSON         NULL COMMENT '服务器信号配置 health/logs/metrics',
    enabled                   TINYINT(1)   NOT NULL DEFAULT 1,
    create_time               DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time               DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_project_key (project_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 2. HITL 高危动作服务端固化表
CREATE TABLE IF NOT EXISTS ops_ticket_action (
    id               BIGINT       NOT NULL PRIMARY KEY COMMENT '雪花ID，下发前端的actionId',
    ticket_id        BIGINT       NOT NULL,
    tool_name        VARCHAR(64)  NOT NULL,
    tool_params_json JSON         NOT NULL COMMENT '服务端固化参数，前端不可修改',
    risk_level       VARCHAR(16)  NOT NULL DEFAULT 'HIGH',
    approval_status  VARCHAR(24)  NOT NULL DEFAULT 'WAITING',
    approver         VARCHAR(64)  NULL,
    reject_reason    VARCHAR(255) NULL,
    execute_result   TEXT         NULL,
    expire_time      DATETIME(3)  NOT NULL,
    create_time      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY idx_ticket_approval (ticket_id, approval_status),
    KEY idx_approval_expire (approval_status, expire_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 3. SSE 事件流持久化表（支撑 Last-Event-ID 断线回放）
CREATE TABLE IF NOT EXISTS ops_ticket_event (
    id           BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    ticket_id    BIGINT      NOT NULL,
    event_type   VARCHAR(32) NOT NULL,
    agent_name   VARCHAR(32) NULL,
    payload_json JSON        NOT NULL,
    create_time  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_ticket_seq (ticket_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 4. 全链路轨迹与 Token 成本审计表
CREATE TABLE IF NOT EXISTS ops_audit_log (
    id                BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    ticket_id         BIGINT      NOT NULL,
    trace_id          VARCHAR(64) NOT NULL,
    agent_name        VARCHAR(32) NOT NULL,
    step_no           INT         NOT NULL,
    step_type         VARCHAR(16) NOT NULL,
    prompt_tokens     INT         NOT NULL DEFAULT 0,
    completion_tokens INT         NOT NULL DEFAULT 0,
    detail_json       JSON        NOT NULL,
    cost_ms           BIGINT      NOT NULL DEFAULT 0,
    create_time       DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_ticket_step (ticket_id, step_no),
    KEY idx_trace_id (trace_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 5. RocketMQ 带租约消费幂等表（防节点宕机死锁）
CREATE TABLE IF NOT EXISTS ops_mq_idempotent (
    id                BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    biz_key           VARCHAR(128) NOT NULL,
    status            TINYINT      NOT NULL DEFAULT 0 COMMENT '0-处理中, 1-已完成',
    lock_owner        VARCHAR(64)  NOT NULL,
    lease_expire_time DATETIME(3)  NOT NULL,
    create_time       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_biz_key (biz_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 靶场数据面隔离库示例表（专供 FaultSimulator 制造真实慢 SQL / 锁等待）
USE opspilot_sim;

CREATE TABLE IF NOT EXISTS sim_order (
    id          BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_no    VARCHAR(64) NOT NULL,
    user_id     BIGINT      NOT NULL,
    amount      DECIMAL(12, 2) NOT NULL DEFAULT 0.00,
    status      VARCHAR(32) NOT NULL DEFAULT 'CREATED',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_order_no (order_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
