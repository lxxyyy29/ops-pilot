package com.opspilot.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.enums.NotifyEventType;
import com.opspilot.common.spi.NotificationChannel;
import org.springframework.stereotype.Component;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Slack Incoming Webhook + Block Kit 交互审批适配器：
 * - 按钮 value 仅传 "<ticketId>:<actionId>:<decision>"（零信任）
 * - 回调验签严格按 Slack v0 规范：v0=HMAC_SHA256(signingSecret, "v0:" + ts + ":" + rawBody)，带 ±5 分钟防重放窗口
 */
@Component
public class SlackNotificationChannel implements NotificationChannel {

    private final ObjectMapper objectMapper;

    public SlackNotificationChannel(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public String type() {
        return "slack";
    }

    @Override
    public String displayName() {
        return "Slack (Block Kit)";
    }

    @Override
    public boolean supportsInteractiveApproval() {
        return true;
    }

    @Override
    public boolean supportsWebhookSecret() {
        return false;
    }

    @Override
    public String capabilityHint() {
        return "填 Incoming Webhook 可接收 Block Kit 通知；配置 Slack Signing Secret 与审批人 user_id 白名单可开启卡片审批。";
    }

    @Override
    public String buildPayload(NotificationCard card, NotificationChannelConfig config) {
        List<Map<String, Object>> blocks = new ArrayList<>();
        blocks.add(Map.of(
                "type", "header",
                "text", Map.of("type", "plain_text", "text", NotifyCardFormatter.truncate(NotifyCardFormatter.headline(card), 140))
        ));
        blocks.add(Map.of(
                "type", "section",
                "text", Map.of("type", "mrkdwn", "text", NotifyCardFormatter.buildMarkdownBody(card))
        ));

        List<Map<String, Object>> elements = new ArrayList<>();
        if (card.eventType() == NotifyEventType.PENDING_APPROVAL
                && config.interactiveEnabled()
                && card.actionId() != null) {
            elements.add(Map.of(
                    "type", "button",
                    "style", "primary",
                    "action_id", "opspilot_hitl_approve",
                    "text", Map.of("type", "plain_text", "text", "Approve"),
                    "value", card.ticketId() + ":" + card.actionId() + ":APPROVE"
            ));
            elements.add(Map.of(
                    "type", "button",
                    "style", "danger",
                    "action_id", "opspilot_hitl_reject",
                    "text", Map.of("type", "plain_text", "text", "Reject"),
                    "value", card.ticketId() + ":" + card.actionId() + ":REJECT"
            ));
        }
        if (NotifyCardFormatter.hasText(card.consoleUrl())) {
            elements.add(Map.of(
                    "type", "button",
                    "text", Map.of("type", "plain_text", "text", "Open Console"),
                    "url", card.consoleUrl()
            ));
        }
        if (!elements.isEmpty()) {
            blocks.add(Map.of("type", "actions", "elements", elements));
        }

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("text", NotifyCardFormatter.headline(card));
        root.put("blocks", blocks);
        try {
            return objectMapper.writeValueAsString(root);
        } catch (Exception ex) {
            throw new IllegalStateException("Slack 消息序列化失败", ex);
        }
    }

    @Override
    public NotifyCallbackResult parseAndVerifyCallback(
            String rawBody,
            Map<String, String> headersLowerCase,
            NotificationChannelConfig config,
            long nowEpochMillis) {
        if (!NotifyCardFormatter.hasText(config.callbackSecret())) {
            return NotifyCallbackResult.rejected("渠道未配置 Slack Signing Secret，已拒绝回调");
        }
        String ts = headersLowerCase.get("x-slack-request-timestamp");
        String sig = headersLowerCase.get("x-slack-signature");
        if (!NotifyCrypto.isTimestampFresh(ts, nowEpochMillis)) {
            return NotifyCallbackResult.rejected("Slack 回调时间戳缺失或超出 5 分钟偏移");
        }
        String safeBody = rawBody == null ? "" : rawBody;
        String expected = "v0=" + NotifyCrypto.hmacSha256Hex(config.callbackSecret().trim(), "v0:" + ts.trim() + ":" + safeBody);
        if (!NotifyCrypto.safeEquals(expected.toLowerCase(Locale.ROOT), sig == null ? "" : sig.trim().toLowerCase(Locale.ROOT))) {
            return NotifyCallbackResult.rejected("Slack v0 签名校验失败");
        }

        try {
            String jsonText = safeBody;
            if (safeBody.startsWith("payload=")) {
                jsonText = URLDecoder.decode(safeBody.substring("payload=".length()), StandardCharsets.UTF_8);
            }
            JsonNode root = objectMapper.readTree(jsonText);
            if ("url_verification".equals(root.path("type").asText(""))) {
                return NotifyCallbackResult.challenge(
                        objectMapper.writeValueAsString(Map.of("challenge", root.path("challenge").asText(""))));
            }
            JsonNode firstAction = root.path("actions").isArray() && !root.path("actions").isEmpty()
                    ? root.path("actions").get(0)
                    : objectMapper.createObjectNode();
            String value = firstAction.path("value").asText("");
            String[] parts = value.split(":");
            if (parts.length != 3) {
                return NotifyCallbackResult.rejected("Slack action value 格式非法");
            }
            long ticketId = Long.parseLong(parts[0]);
            long actionId = Long.parseLong(parts[1]);
            String decision = parts[2].toUpperCase(Locale.ROOT);
            if (ticketId <= 0 || actionId <= 0 || (!"APPROVE".equals(decision) && !"REJECT".equals(decision))) {
                return NotifyCallbackResult.rejected("Slack 审批参数非法");
            }
            String userId = root.path("user").path("id").asText("").trim();
            return NotifyCallbackResult.decision(userId, ticketId, actionId, decision, "Slack 卡片审批");
        } catch (Exception ex) {
            return NotifyCallbackResult.rejected("Slack 回调解析失败: " + ex.getMessage());
        }
    }
}
