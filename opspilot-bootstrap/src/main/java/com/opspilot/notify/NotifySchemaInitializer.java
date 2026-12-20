package com.opspilot.notify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 幂等初始化多渠道通知表（与 docker/mysql/init/03-notify-channel.sql 对齐），
 * 避免存量 MySQL 数据卷升级后缺少新表。
 */
@Component
@ConditionalOnProperty(name = "opspilot.schema.auto-init", havingValue = "true", matchIfMissing = true)
public class NotifySchemaInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(NotifySchemaInitializer.class);

    private final JdbcTemplate jdbc;

    public NotifySchemaInitializer(@Qualifier("opspilotJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ops_notify_channel (
                        id                  BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
                        channel_name        VARCHAR(64)  NOT NULL,
                        channel_type        VARCHAR(24)  NOT NULL COMMENT 'feishu/dingtalk/wecom/slack/webhook',
                        webhook_url         VARCHAR(512) NOT NULL,
                        secret_enc          VARCHAR(512) NULL COMMENT 'AES-256-GCM 加密的推送签名密钥，不存明文',
                        callback_secret_enc VARCHAR(512) NULL COMMENT 'AES-256-GCM 加密的卡片回调验签密钥，不存明文',
                        interactive_enabled TINYINT(1)   NOT NULL DEFAULT 0,
                        enabled             TINYINT(1)   NOT NULL DEFAULT 1,
                        subscribed_events   VARCHAR(255) NOT NULL DEFAULT 'TICKET_CREATED,RCA_READY,PENDING_APPROVAL,EXECUTION_RESULT,MANUAL_REQUIRED',
                        project_key         VARCHAR(64)  NULL,
                        approver_allowlist  VARCHAR(512) NULL,
                        create_time         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                        update_time         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                        KEY idx_notify_channel_type_enabled (channel_type, enabled),
                        KEY idx_notify_channel_project (project_key)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ops_notify_delivery (
                        id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
                        channel_id  BIGINT       NOT NULL,
                        ticket_id   BIGINT       NULL,
                        event_type  VARCHAR(32)  NOT NULL,
                        status      VARCHAR(16)  NOT NULL,
                        http_status INT          NULL,
                        attempts    INT          NOT NULL DEFAULT 1,
                        error_msg   VARCHAR(512) NULL,
                        cost_ms     BIGINT       NOT NULL DEFAULT 0,
                        create_time DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                        KEY idx_notify_delivery_channel_time (channel_id, create_time),
                        KEY idx_notify_delivery_ticket (ticket_id)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            log.info("通知渠道表结构校验完成（ops_notify_channel / ops_notify_delivery）");
        } catch (Exception ex) {
            log.warn("自动校验 ops_notify_channel/ops_notify_delivery 表失败（请手动执行 docker/mysql/init/03-notify-channel.sql）: {}", ex.getMessage());
        }
    }
}
