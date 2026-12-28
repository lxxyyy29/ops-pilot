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
 * 幂等初始化复盘行动项跟踪表（与 docker/mysql/init/04-action-item.sql 对齐），
 * 不修改任何已有表结构。
 */
@Component
@ConditionalOnProperty(name = "opspilot.schema.auto-init", havingValue = "true", matchIfMissing = true)
public class ActionItemSchemaInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ActionItemSchemaInitializer.class);

    private final JdbcTemplate jdbc;

    public ActionItemSchemaInitializer(@Qualifier("opspilotJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ops_action_item (
                      id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                      ticket_no VARCHAR(64) NOT NULL,
                      title VARCHAR(200) NOT NULL,
                      owner VARCHAR(64) NULL,
                      due_date DATE NULL,
                      status VARCHAR(16) NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN/DONE',
                      source VARCHAR(16) NOT NULL DEFAULT 'MANUAL' COMMENT 'POSTMORTEM/MANUAL',
                      created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                      updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                      done_at DATETIME(3) NULL,
                      KEY idx_action_item_ticket (ticket_no, id),
                      KEY idx_action_item_status (status, due_date),
                      UNIQUE KEY uk_action_item_ticket_title (ticket_no, title)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            log.info("复盘行动项表结构校验完成（ops_action_item）");
        } catch (Exception ex) {
            log.warn("自动校验 ops_action_item 表失败（如无 DDL 权限请手动执行 docker/mysql/init/04-action-item.sql）: {}", ex.getMessage());
        }
    }
}
