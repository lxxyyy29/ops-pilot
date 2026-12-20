package com.opspilot.notify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.spi.NotificationChannel;
import org.springframework.stereotype.Component;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 钉钉自定义群机器人适配器（仅通知，跳转控制台审批）：
 * - URL 加签：sign = URLEncoder(Base64(HmacSHA256(key = secret, msg = tsMs + "\n" + secret)))
 */
@Component
public class DingTalkNotificationChannel implements NotificationChannel {

    private final ObjectMapper objectMapper;

    public DingTalkNotificationChannel(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public String type() {
        return "dingtalk";
    }

    @Override
    public String displayName() {
        return "钉钉 (DingTalk)";
    }

    @Override
    public boolean supportsInteractiveApproval() {
        return false;
    }

    @Override
    public boolean supportsWebhookSecret() {
        return true;
    }

    @Override
    public String capabilityHint() {
        return "支持加签 ActionCard 通知与跳转控制台链接；自定义群机器人暂不支持卡片内直接回调审批。";
    }

    @Override
    public String resolveTargetUrl(NotificationChannelConfig config, long epochMillis) {
        String url = config.webhookUrl();
        if (!NotifyCardFormatter.hasText(config.webhookSecret())) {
            return url;
        }
        String ts = String.valueOf(epochMillis);
        String rawSign = NotifyCrypto.hmacSha256Base64(config.webhookSecret().trim(), ts + "\n" + config.webhookSecret().trim());
        String encoded = URLEncoder.encode(rawSign, StandardCharsets.UTF_8);
        String sep = url.contains("?") ? "&" : "?";
        return url + sep + "timestamp=" + ts + "&sign=" + encoded;
    }

    @Override
    public String buildPayload(NotificationCard card, NotificationChannelConfig config) {
        String title = NotifyCardFormatter.headline(card);
        String body = NotifyCardFormatter.buildMarkdownBody(card);
        Map<String, Object> root = new LinkedHashMap<>();
        if (NotifyCardFormatter.hasText(card.consoleUrl())) {
            root.put("msgtype", "actionCard");
            root.put("actionCard", Map.of(
                    "title", title,
                    "text", "### " + title + "\n\n" + body,
                    "singleTitle", "前往 OpsPilot 控制台",
                    "singleURL", card.consoleUrl()
            ));
        } else {
            root.put("msgtype", "markdown");
            root.put("markdown", Map.of(
                    "title", title,
                    "text", "### " + title + "\n\n" + body
            ));
        }
        try {
            return objectMapper.writeValueAsString(root);
        } catch (Exception ex) {
            throw new IllegalStateException("钉钉消息序列化失败", ex);
        }
    }
}
