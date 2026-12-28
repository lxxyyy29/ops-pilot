-- 复盘行动项跟踪表（v1.15.0）
USE opspilot;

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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
