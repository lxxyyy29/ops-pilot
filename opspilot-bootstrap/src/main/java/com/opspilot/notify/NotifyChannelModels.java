package com.opspilot.notify;

import java.util.List;

/**
 * 多渠道通知管理与投递审计 DTO
 */
public final class NotifyChannelModels {

    private NotifyChannelModels() {
    }

    public record ChannelTypeInfo(
            String type,
            String displayName,
            boolean supportsInteractiveApproval,
            boolean supportsWebhookSecret,
            String capabilityHint
    ) {
    }

    public record ChannelUpsertRequest(
            String channelName,
            String channelType,
            String webhookUrl,
            String webhookSecret,
            String callbackSecret,
            Boolean interactiveEnabled,
            Boolean enabled,
            List<String> subscribedEvents,
            String projectKey,
            String approverAllowlist
    ) {
    }

    public record ChannelView(
            Long id,
            String channelName,
            String channelType,
            String webhookUrlMasked,
            boolean hasWebhookSecret,
            boolean hasCallbackSecret,
            boolean interactiveEnabled,
            boolean enabled,
            List<String> subscribedEvents,
            String projectKey,
            String approverAllowlist,
            String callbackPath,
            long successCount,
            long failedCount,
            String createTime,
            String updateTime
    ) {
    }

    public record DeliveryRecord(
            Long id,
            Long channelId,
            String channelName,
            String channelType,
            Long ticketId,
            String eventType,
            String status,
            Integer httpStatus,
            int attempts,
            String errorMsg,
            long costMs,
            String createTime
    ) {
    }

    public record DeliveryResult(
            Long channelId,
            String channelName,
            String channelType,
            boolean success,
            Integer httpStatus,
            int attempts,
            String errorMsg,
            long costMs
    ) {
    }

    /** 服务端内部运行时记录（包含密文，严禁直接返回给 Controller/前端） */
    public record StoredChannel(
            Long id,
            String channelName,
            String channelType,
            String webhookUrl,
            String secretEnc,
            String callbackSecretEnc,
            boolean interactiveEnabled,
            boolean enabled,
            List<String> subscribedEvents,
            String projectKey,
            String approverAllowlist
    ) {
    }
}
