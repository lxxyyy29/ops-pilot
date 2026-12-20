package com.opspilot.notify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.spi.NotificationChannel;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 企业微信群机器人适配器（Markdown 通知 + 控制台深链，不支持卡片直接回调审批）。
 */
@Component
public class WeComNotificationChannel implements NotificationChannel {

    private final ObjectMapper objectMapper;

    public WeComNotificationChannel(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public String type() {
        return "wecom";
    }

    @Override
    public String displayName() {
        return "企业微信 (WeCom)";
    }

    @Override
    public boolean supportsInteractiveApproval() {
        return false;
    }

    @Override
    public boolean supportsWebhookSecret() {
        return false;
    }

    @Override
    public String capabilityHint() {
        return "只需填群机器人 Webhook 即可收 Markdown 通知并跳转控制台审批（群机器人本身不支持验签与按钮回调）。";
    }

    @Override
    public String buildPayload(NotificationCard card, NotificationChannelConfig config) {
        String color = switch (card.eventType()) {
            case PENDING_APPROVAL, MANUAL_REQUIRED -> "warning";
            case EXECUTION_RESULT, TEST -> "info";
            default -> "P0".equalsIgnoreCase(card.severity()) ? "warning" : "comment";
        };
        String content = "### <font color=\"" + color + "\">" + NotifyCardFormatter.headline(card) + "</font>\n"
                + NotifyCardFormatter.buildMarkdownBody(card);
        Map<String, Object> root = Map.of(
                "msgtype", "markdown",
                "markdown", Map.of("content", content)
        );
        try {
            return objectMapper.writeValueAsString(root);
        } catch (Exception ex) {
            throw new IllegalStateException("企业微信消息序列化失败", ex);
        }
    }
}
