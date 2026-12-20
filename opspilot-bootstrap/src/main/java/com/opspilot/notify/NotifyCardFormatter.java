package com.opspilot.notify;

import com.opspilot.common.enums.NotifyEventType;
import com.opspilot.common.spi.NotificationChannel.NotificationCard;

/**
 * 通知卡片公共文本排版辅助类（确保五渠道信息密度一致、不泄露敏感原始报文）
 */
public final class NotifyCardFormatter {

    private NotifyCardFormatter() {
    }

    public static String headline(NotificationCard card) {
        String sev = nonBlank(card.severity(), "INFO");
        String title = nonBlank(card.title(), card.eventType().getLabel());
        return "[" + sev + "] " + title;
    }

    public static String buildMarkdownBody(NotificationCard card) {
        StringBuilder sb = new StringBuilder();
        if (hasText(card.ticketNo())) {
            sb.append("- **工单号**：").append(card.ticketNo()).append('\n');
        }
        if (hasText(card.serviceName())) {
            sb.append("- **服务/项目**：").append(card.serviceName()).append('\n');
        }
        if (hasText(card.status())) {
            sb.append("- **当前状态**：").append(card.status()).append('\n');
        }
        if (hasText(card.lockLevel()) || hasText(card.confidence())) {
            sb.append("- **锁定层级/置信度**：")
                    .append(nonBlank(card.lockLevel(), "-"))
                    .append(" / ")
                    .append(nonBlank(card.confidence(), "-"))
                    .append('\n');
        }
        if (hasText(card.summary())) {
            sb.append("\n**摘要**：").append(truncate(card.summary(), 450)).append('\n');
        }
        if (!card.topEvidence().isEmpty()) {
            sb.append("\n**关键证据**：\n");
            for (int i = 0; i < Math.min(3, card.topEvidence().size()); i++) {
                sb.append("- ").append(truncate(card.topEvidence().get(i), 180)).append('\n');
            }
        }
        if (card.eventType() == NotifyEventType.PENDING_APPROVAL && card.actionId() != null) {
            sb.append("\n**待审批高危动作**：`").append(nonBlank(card.toolName(), "-"))
                    .append("`（风险：").append(nonBlank(card.riskLevel(), "HIGH"))
                    .append("，审批单：`").append(card.actionId()).append("`");
            if (hasText(card.expireTime())) {
                sb.append("，过期：").append(card.expireTime());
            }
            sb.append("）\n");
        }
        if (hasText(card.consoleUrl())) {
            sb.append("\n[打开 OpsPilot 控制台](").append(card.consoleUrl()).append(')');
        }
        return sb.toString().trim();
    }

    public static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String single = s.replace("\r", " ").trim();
        return single.length() > max ? single.substring(0, max) + "…" : single;
    }

    public static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    public static String nonBlank(String s, String fallback) {
        return hasText(s) ? s.trim() : fallback;
    }
}
