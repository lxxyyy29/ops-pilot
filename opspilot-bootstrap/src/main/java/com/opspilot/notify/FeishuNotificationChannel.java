package com.opspilot.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.enums.NotifyEventType;
import com.opspilot.common.spi.NotificationChannel;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 飞书自定义机器人 / 交互式卡片适配器：
 * - Webhook 签名：sign = Base64(HmacSHA256(key = timestampSec + "\n" + secret, msg = ""))
 * - 交互卡片按钮仅回传 {ticketId, actionId, decision}（零信任，不含工具名或参数）
 * - 回调验签：支持 url_verification 挑战响应、X-Lark-Signature (SHA256(ts+nonce+secret+body)) 与 verification token 校验
 */
@Component
public class FeishuNotificationChannel implements NotificationChannel {

    private final ObjectMapper objectMapper;

    public FeishuNotificationChannel(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public String type() {
        return "feishu";
    }

    @Override
    public String displayName() {
        return "飞书 (Feishu / Lark)";
    }

    @Override
    public boolean supportsInteractiveApproval() {
        return true;
    }

    @Override
    public boolean supportsWebhookSecret() {
        return true;
    }

    @Override
    public String capabilityHint() {
        return "仅填 Webhook 可接收卡片通知；再填回调验签密钥 + 审批人 open_id 白名单即可在飞书卡片内直接审批。";
    }

    @Override
    public String buildPayload(NotificationCard card, NotificationChannelConfig config) {
        String headerColor = switch (card.eventType()) {
            case PENDING_APPROVAL, MANUAL_REQUIRED -> "red";
            case EXECUTION_RESULT -> "green";
            case TEST -> "blue";
            default -> "P0".equalsIgnoreCase(card.severity()) ? "red" : "orange";
        };

        List<Map<String, Object>> elements = new ArrayList<>();
        elements.add(Map.of(
                "tag", "div",
                "text", Map.of("tag", "lark_md", "content", NotifyCardFormatter.buildMarkdownBody(card))
        ));

        List<Map<String, Object>> actions = new ArrayList<>();
        if (card.eventType() == NotifyEventType.PENDING_APPROVAL
                && config.interactiveEnabled()
                && card.actionId() != null) {
            Map<String, Object> approveVal = new LinkedHashMap<>();
            approveVal.put("ticketId", card.ticketId());
            approveVal.put("actionId", card.actionId());
            approveVal.put("decision", "APPROVE");

            Map<String, Object> rejectVal = new LinkedHashMap<>();
            rejectVal.put("ticketId", card.ticketId());
            rejectVal.put("actionId", card.actionId());
            rejectVal.put("decision", "REJECT");

            actions.add(Map.of(
                    "tag", "button",
                    "text", Map.of("tag", "plain_text", "content", "批准执行"),
                    "type", "primary",
                    "value", approveVal
            ));
            actions.add(Map.of(
                    "tag", "button",
                    "text", Map.of("tag", "plain_text", "content", "驳回"),
                    "type", "danger",
                    "value", rejectVal
            ));
        }
        if (NotifyCardFormatter.hasText(card.consoleUrl())) {
            actions.add(Map.of(
                    "tag", "button",
                    "text", Map.of("tag", "plain_text", "content", "打开控制台"),
                    "type", "default",
                    "url", card.consoleUrl()
            ));
        }
        if (!actions.isEmpty()) {
            elements.add(Map.of("tag", "action", "actions", actions));
        }

        Map<String, Object> cardObj = new LinkedHashMap<>();
        cardObj.put("header", Map.of(
                "title", Map.of("tag", "plain_text", "content", NotifyCardFormatter.headline(card)),
                "template", headerColor
        ));
        cardObj.put("elements", elements);

        Map<String, Object> root = new LinkedHashMap<>();
        if (NotifyCardFormatter.hasText(config.webhookSecret())) {
            String ts = String.valueOf(System.currentTimeMillis() / 1000L);
            String sign = NotifyCrypto.hmacSha256Base64(ts + "\n" + config.webhookSecret().trim(), "");
            root.put("timestamp", ts);
            root.put("sign", sign);
        }
        root.put("msg_type", "interactive");
        root.put("card", cardObj);
        try {
            return objectMapper.writeValueAsString(root);
        } catch (Exception ex) {
            throw new IllegalStateException("飞书卡片序列化失败", ex);
        }
    }

    @Override
    public NotifyCallbackResult parseAndVerifyCallback(
            String rawBody,
            Map<String, String> headersLowerCase,
            NotificationChannelConfig config,
            long nowEpochMillis) {
        if (!NotifyCardFormatter.hasText(config.callbackSecret())) {
            return NotifyCallbackResult.rejected("渠道未配置飞书回调验签密钥，已拒绝回调");
        }
        try {
            JsonNode root = objectMapper.readTree(rawBody == null ? "{}" : rawBody);
            String secret = config.callbackSecret().trim();

            // 1. 优先校验 X-Lark-Signature（新版回调签名）或 verification token（旧版卡片回调）
            String sig = headersLowerCase.get("x-lark-signature");
            String ts = headersLowerCase.get("x-lark-request-timestamp");
            String nonce = headersLowerCase.getOrDefault("x-lark-request-nonce", "");

            boolean sigOk = false;
            if (NotifyCardFormatter.hasText(sig) && NotifyCardFormatter.hasText(ts)) {
                if (!NotifyCrypto.isTimestampFresh(ts, nowEpochMillis)) {
                    return NotifyCallbackResult.rejected("飞书回调时间戳超出允许偏移（5 分钟）");
                }
                String expected = NotifyCrypto.sha256Hex(ts.trim() + nonce + secret + (rawBody == null ? "" : rawBody));
                sigOk = NotifyCrypto.safeEquals(expected.toLowerCase(Locale.ROOT), sig.trim().toLowerCase(Locale.ROOT));
            } else {
                String token = root.path("token").asText(root.path("header").path("token").asText(""));
                if (NotifyCardFormatter.hasText(token)) {
                    sigOk = NotifyCrypto.safeEquals(secret, token.trim());
                }
            }
            if (!sigOk) {
                return NotifyCallbackResult.rejected("飞书回调签名/Token 校验失败");
            }

            // 2. 处理飞书回调地址首次校验挑战
            if ("url_verification".equals(root.path("type").asText(""))) {
                String challenge = root.path("challenge").asText("");
                return NotifyCallbackResult.challenge(objectMapper.writeValueAsString(Map.of("challenge", challenge)));
            }

            // 3. 兼容旧版 action.value 与新版 event.action.value 两种结构
            JsonNode valueNode = root.path("action").path("value");
            if (valueNode.isMissingNode() || valueNode.isNull()) {
                valueNode = root.path("event").path("action").path("value");
            }
            String decision = valueNode.path("decision").asText("").toUpperCase(Locale.ROOT);
            long actionId = valueNode.path("actionId").asLong(0L);
            long ticketId = valueNode.path("ticketId").asLong(0L);
            if (actionId <= 0 || ticketId <= 0 || (!"APPROVE".equals(decision) && !"REJECT".equals(decision))) {
                return NotifyCallbackResult.rejected("回调载荷缺少合法的 ticketId/actionId/decision");
            }

            String userId = root.path("open_id").asText("");
            if (userId.isBlank()) {
                userId = root.path("event").path("operator").path("open_id").asText("");
            }
            if (userId.isBlank()) {
                userId = root.path("user_id").asText("");
            }
            return NotifyCallbackResult.decision(userId.trim(), ticketId, actionId, decision, "飞书卡片审批");
        } catch (Exception ex) {
            return NotifyCallbackResult.rejected("飞书回调解析失败: " + ex.getMessage());
        }
    }
}
