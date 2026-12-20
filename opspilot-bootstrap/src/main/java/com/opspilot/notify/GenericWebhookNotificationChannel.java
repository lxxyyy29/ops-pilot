package com.opspilot.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.spi.NotificationChannel;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 通用 HTTP Webhook 适配器（兜底接任意内部系统 / 机器人）：
 * - 出站签名头：X-OpsPilot-Timestamp + X-OpsPilot-Signature: sha256=HMAC(secret, ts + "." + body)
 * - 入站审批回调：同格式验签（±5 分钟防重放），仅提取 {ticketId, actionId, decision, userId, comment}
 */
@Component
public class GenericWebhookNotificationChannel implements NotificationChannel {

    private final ObjectMapper objectMapper;

    public GenericWebhookNotificationChannel(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public String type() {
        return "webhook";
    }

    @Override
    public String displayName() {
        return "通用 Webhook (Custom)";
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
        return "推送标准 JSON（含 X-OpsPilot-Signature HMAC-SHA256）；配回调密钥与审批人白名单后支持签名审批回调。";
    }

    @Override
    public String buildPayload(NotificationCard card, NotificationChannelConfig config) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventType", card.eventType().name());
        body.put("title", NotifyCardFormatter.headline(card));
        body.put("severity", card.severity());
        body.put("ticketId", card.ticketId());
        body.put("ticketNo", card.ticketNo());
        body.put("serviceName", card.serviceName());
        body.put("status", card.status());
        body.put("summary", card.summary());
        body.put("lockLevel", card.lockLevel());
        body.put("confidence", card.confidence());
        body.put("topEvidence", card.topEvidence());
        body.put("actionId", card.actionId());
        body.put("riskLevel", card.riskLevel());
        body.put("expireTime", card.expireTime());
        body.put("consoleUrl", card.consoleUrl());
        body.put("timestamp", card.timestamp());
        try {
            return objectMapper.writeValueAsString(body);
        } catch (Exception ex) {
            throw new IllegalStateException("通用 Webhook 载荷序列化失败", ex);
        }
    }

    @Override
    public Map<String, String> extraHeaders(String rawBodyJson, NotificationChannelConfig config, long epochMillis) {
        if (!NotifyCardFormatter.hasText(config.webhookSecret())) {
            return Map.of();
        }
        String ts = String.valueOf(epochMillis / 1000L);
        String sig = NotifyCrypto.hmacSha256Hex(config.webhookSecret().trim(), ts + "." + rawBodyJson);
        return Map.of(
                "X-OpsPilot-Timestamp", ts,
                "X-OpsPilot-Signature", "sha256=" + sig
        );
    }

    @Override
    public NotifyCallbackResult parseAndVerifyCallback(
            String rawBody,
            Map<String, String> headersLowerCase,
            NotificationChannelConfig config,
            long nowEpochMillis) {
        if (!NotifyCardFormatter.hasText(config.callbackSecret())) {
            return NotifyCallbackResult.rejected("渠道未配置回调验签密钥，已拒绝回调");
        }
        String ts = headersLowerCase.get("x-opspilot-timestamp");
        String sig = headersLowerCase.get("x-opspilot-signature");
        if (!NotifyCrypto.isTimestampFresh(ts, nowEpochMillis)) {
            return NotifyCallbackResult.rejected("回调时间戳缺失或超出 5 分钟偏移");
        }
        String normalizedSig = sig == null ? "" : sig.trim();
        if (normalizedSig.startsWith("sha256=")) {
            normalizedSig = normalizedSig.substring("sha256=".length());
        }
        String safeBody = rawBody == null ? "" : rawBody;
        String expected = NotifyCrypto.hmacSha256Hex(config.callbackSecret().trim(), ts.trim() + "." + safeBody);
        if (!NotifyCrypto.safeEquals(expected.toLowerCase(Locale.ROOT), normalizedSig.toLowerCase(Locale.ROOT))) {
            return NotifyCallbackResult.rejected("Webhook HMAC-SHA256 回调签名校验失败");
        }

        try {
            JsonNode root = objectMapper.readTree(safeBody);
            long ticketId = root.path("ticketId").asLong(0L);
            long actionId = root.path("actionId").asLong(0L);
            String decision = root.path("decision").asText("").toUpperCase(Locale.ROOT);
            String userId = root.path("userId").asText("").trim();
            String comment = root.path("comment").asText("Webhook 回调审批");
            if (ticketId <= 0 || actionId <= 0 || (!"APPROVE".equals(decision) && !"REJECT".equals(decision))) {
                return NotifyCallbackResult.rejected("回调载荷缺少合法的 ticketId/actionId/decision");
            }
            return NotifyCallbackResult.decision(userId, ticketId, actionId, decision, comment);
        } catch (Exception ex) {
            return NotifyCallbackResult.rejected("Webhook 回调解析失败: " + ex.getMessage());
        }
    }
}
