package com.opspilot.agent.mq;

import com.opspilot.agent.hitl.HitlActionService;
import com.opspilot.common.mq.ApprovalTimeoutMessage;
import com.opspilot.common.mq.OpsPilotMqTopics;
import com.opspilot.common.trace.TraceContext;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * RocketMQ 5.x HITL 审批超时自动关单消费者（位于 opspilot-agent）：
 * 到达 15 分钟延时点后，调用 HitlActionService 执行双表短事务固定顺序 CAS 仲裁（WAITING -> EXPIRED & PENDING_APPROVAL -> TIMEOUT_CLOSED）。
 */
@Component
@ConditionalOnProperty(name = "opspilot.mq.consumers.enabled", havingValue = "true", matchIfMissing = true)
@RocketMQMessageListener(
        topic = OpsPilotMqTopics.APPROVAL_TIMEOUT_TOPIC,
        consumerGroup = OpsPilotMqTopics.APPROVAL_TIMEOUT_CONSUMER_GROUP
)
public class ApprovalTimeoutConsumer implements RocketMQListener<ApprovalTimeoutMessage> {

    private static final Logger log = LoggerFactory.getLogger(ApprovalTimeoutConsumer.class);

    private final HitlActionService hitlActionService;

    public ApprovalTimeoutConsumer(HitlActionService hitlActionService) {
        this.hitlActionService = hitlActionService;
    }

    @Override
    public void onMessage(ApprovalTimeoutMessage message) {
        if (message == null || message.actionId() == null || message.ticketId() == null) {
            log.warn("收到无效 HITL 超时消息，忽略 ACK");
            return;
        }
        String traceId = (message.traceId() != null && !message.traceId().isBlank())
                ? message.traceId()
                : TraceContext.newTraceId();
        TraceContext.set(traceId, message.ticketId(), null);
        try {
            boolean closed = hitlActionService.handleApprovalTimeout(message.actionId(), message.ticketId());
            log.info("HITL 延时关单消息处理完毕: actionId={}, ticketId={}, closed={}",
                    message.actionId(), message.ticketId(), closed);
        } finally {
            TraceContext.clear();
        }
    }
}
