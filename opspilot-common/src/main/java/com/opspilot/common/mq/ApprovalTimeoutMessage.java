package com.opspilot.common.mq;

import java.io.Serializable;

/**
 * RocketMQ 5.x HITL 审批超时自动关单延时消息载荷
 */
public record ApprovalTimeoutMessage(
        Long actionId,
        Long ticketId,
        String traceId
) implements Serializable {
}
