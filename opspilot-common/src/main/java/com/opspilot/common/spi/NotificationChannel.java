package com.opspilot.common.spi;

import com.opspilot.common.enums.NotifyEventType;

import java.util.List;
import java.util.Map;

/**
 * 可插拔多渠道通知 SPI（与 SignalAdapter 同构）：
 * - 新增通知渠道（飞书 / 钉钉 / 企业微信 / Slack / 通用 Webhook 等）只需新增实现并注册为 Spring Bean；
 * - common 模块保持零网络依赖：适配器负责消息体拼装、Webhook 签名参数与回调验签解析；
 * - 实际 HTTP 发送、SSRF 校验、异步队列与重试由 bootstrap 层 NotificationDispatchService 统一执行。
 */
public interface NotificationChannel {

    /** 渠道唯一标识，如 feishu / dingtalk / wecom / slack / webhook */
    String type();

    /** 界面展示名称，如 "飞书机器人 (Feishu)" */
    String displayName();

    /** 是否支持在 IM 卡片内点击按钮回调审批（需额外配置回调验签密钥与审批人白名单） */
    boolean supportsInteractiveApproval();

    /** 是否支持 Webhook 推送签名密钥（如飞书 sign / 钉钉 sign / 通用 HMAC） */
    boolean supportsWebhookSecret();

    /** 界面能力提示（白话中文） */
    String capabilityHint();

    /** 生成待发送的请求体 JSON（纯函数，便于单测） */
    String buildPayload(NotificationCard card, NotificationChannelConfig config);

    /** 生成最终请求地址（例如钉钉需要在 URL 上拼 timestamp/sign 查询参数） */
    default String resolveTargetUrl(NotificationChannelConfig config, long epochMillis) {
        return config.webhookUrl();
    }

    /** 附加请求头（例如通用 Webhook 的 X-OpsPilot-Signature） */
    default Map<String, String> extraHeaders(String rawBodyJson, NotificationChannelConfig config, long epochMillis) {
        return Map.of();
    }

    /** 校验并解析 IM 平台的交互回调（失败或不支持必须 fail-closed 返回 verified=false） */
    default NotifyCallbackResult parseAndVerifyCallback(
            String rawBody,
            Map<String, String> headersLowerCase,
            NotificationChannelConfig config,
            long nowEpochMillis) {
        return NotifyCallbackResult.rejected("当前渠道暂不支持卡片内审批回调，请前往控制台操作");
    }

    /** 统一通知卡片模型（绝不包含 alertPayload 原文或内部指纹） */
    record NotificationCard(
            NotifyEventType eventType,
            String title,
            String severity,
            Long ticketId,
            String ticketNo,
            String serviceName,
            String status,
            String summary,
            String lockLevel,
            String confidence,
            List<String> topEvidence,
            Long actionId,
            String toolName,
            String riskLevel,
            String expireTime,
            String consoleUrl,
            String timestamp
    ) {
        public NotificationCard {
            topEvidence = topEvidence == null ? List.of() : List.copyOf(topEvidence);
        }
    }

    /** 渠道运行时配置（密钥仅在服务端内存中解密使用，严禁回传前端） */
    record NotificationChannelConfig(
            Long id,
            String channelName,
            String channelType,
            String webhookUrl,
            String webhookSecret,
            String callbackSecret,
            boolean interactiveEnabled
    ) {
    }

    /** 交互回调解析结果（零信任：仅携带 ticketId / actionId / decision，不含 toolName 或参数） */
    record NotifyCallbackResult(
            boolean verified,
            boolean challengeOnly,
            String challengeResponseJson,
            String reason,
            String externalUserId,
            Long ticketId,
            Long actionId,
            String decision,
            String comment
    ) {
        public static NotifyCallbackResult rejected(String reason) {
            return new NotifyCallbackResult(false, false, null, reason, null, null, null, null, null);
        }

        public static NotifyCallbackResult challenge(String responseJson) {
            return new NotifyCallbackResult(true, true, responseJson, "url_verification", null, null, null, null, null);
        }

        public static NotifyCallbackResult decision(
                String externalUserId, Long ticketId, Long actionId, String decision, String comment) {
            return new NotifyCallbackResult(true, false, null, "ok", externalUserId, ticketId, actionId, decision, comment);
        }
    }
}
