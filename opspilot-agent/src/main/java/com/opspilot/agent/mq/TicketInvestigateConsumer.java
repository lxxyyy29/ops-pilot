package com.opspilot.agent.mq;

import com.opspilot.agent.orchestrator.InvestigationOrchestrator;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.alert.mq.MqIdempotentLeaseService;
import com.opspilot.alert.mq.MqIdempotentLeaseService.LeaseAcquireResult;
import com.opspilot.alert.mq.MqIdempotentLeaseService.LeaseDecision;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.mq.AlertInvestigateMessage;
import com.opspilot.common.mq.OpsPilotMqTopics;
import com.opspilot.common.trace.TraceContext;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * RocketMQ 排障消费触发器（位于 opspilot-agent，保持严格单向无环依赖）：
 * - 通过 ops_mq_idempotent 抢占 180s 崩溃租约实现分布式幂等与宕机自动接管
 * - 跨 MQ 恢复 traceId 到 TraceContext/MDC，保证全链路日志不中断
 */
@Component
@ConditionalOnProperty(name = "opspilot.mq.consumers.enabled", havingValue = "true", matchIfMissing = true)
@RocketMQMessageListener(
        topic = OpsPilotMqTopics.ALERT_INVESTIGATE_TOPIC,
        consumerGroup = OpsPilotMqTopics.ALERT_INVESTIGATE_CONSUMER_GROUP
)
public class TicketInvestigateConsumer implements RocketMQListener<AlertInvestigateMessage> {

    private static final Logger log = LoggerFactory.getLogger(TicketInvestigateConsumer.class);
    private static final Duration LEASE_DURATION = Duration.ofSeconds(180);

    private final MqIdempotentLeaseService leaseService;
    private final OpsTicketMapper opsTicketMapper;
    private final InvestigationOrchestrator orchestrator;

    public TicketInvestigateConsumer(
            MqIdempotentLeaseService leaseService,
            OpsTicketMapper opsTicketMapper,
            InvestigationOrchestrator orchestrator) {
        this.leaseService = leaseService;
        this.opsTicketMapper = opsTicketMapper;
        this.orchestrator = orchestrator;
    }

    @Override
    public void onMessage(AlertInvestigateMessage message) {
        if (message == null || message.ticketNo() == null || message.ticketNo().isBlank()) {
            log.warn("收到无效排障消息，忽略 ACK");
            return;
        }

        String bizKey = "ALERT_INVESTIGATE:" + message.ticketNo();
        String traceId = message.traceId() != null && !message.traceId().isBlank()
                ? message.traceId()
                : TraceContext.newTraceId();
        TraceContext.set(traceId, null, message.ticketNo());

        try {
            LeaseAcquireResult lease = leaseService.tryAcquireLease(bizKey, LEASE_DURATION);

            if (lease.decision() == LeaseDecision.ALREADY_COMPLETED) {
                log.info("消费幂等命中已完成记录，直接 ACK: bizKey={}", bizKey);
                return;
            }
            if (lease.decision() == LeaseDecision.IN_PROGRESS_BY_OTHER) {
                log.warn("另一节点正持有有效消费租约，触发稍后重试 RECONSUME_LATER: bizKey={}", bizKey);
                throw new IllegalStateException("Lease held by another node: " + bizKey);
            }

            String lockOwner = lease.lockOwner();
            try {
                OpsTicket ticket = opsTicketMapper.selectByTicketNo(message.ticketNo());
                if (ticket == null) {
                    log.warn("排障消费未找到对应工单，标记幂等完成跳过: ticketNo={}", message.ticketNo());
                    leaseService.markCompleted(bizKey, lockOwner);
                    return;
                }

                TraceContext.bindTicket(ticket.getId(), ticket.getTicketNo());
                if (TicketStatus.valueOf(ticket.getStatus()).isTerminal()) {
                    log.info("工单已处于终态 {}，无需重复排障: ticketNo={}", ticket.getStatus(), ticket.getTicketNo());
                    leaseService.markCompleted(bizKey, lockOwner);
                    return;
                }

                log.info("消费租约抢占成功(takeOver={})，拉起多智能体排障: ticketNo={}, owner={}",
                        lease.takenOverExpiredLease(), ticket.getTicketNo(), lockOwner);
                orchestrator.investigateSync(ticket.getId());
                leaseService.markCompleted(bizKey, lockOwner);
            } catch (Exception ex) {
                // 意外未捕获异常：释放当前尝试租约，交给 MQ 重试
                leaseService.releaseLeaseOnFailure(bizKey, lockOwner);
                throw ex;
            }
        } finally {
            TraceContext.clear();
        }
    }
}
