package com.opspilot.common.mq;

/**
 * 告警建单事务消息体（Commit 后投递至 TicketInvestigateConsumer 拉起智能排障）
 */
public record AlertInvestigateMessage(
        String ticketNo,
        String serviceName,
        String alertFingerprint,
        String faultDomain,
        String severity,
        String traceId
) {
}
