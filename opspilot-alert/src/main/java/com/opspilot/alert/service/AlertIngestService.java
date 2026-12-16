package com.opspilot.alert.service;

import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.dedup.AlertStormAggregator;
import com.opspilot.alert.dedup.AlertStormAggregator.DecisionType;
import com.opspilot.alert.dedup.AlertStormAggregator.StormDecision;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.alert.mq.AlertTransactionListener.TxCreateArg;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.mq.AlertInvestigateMessage;
import com.opspilot.common.mq.OpsPilotMqTopics;
import com.opspilot.common.trace.TraceContext;
import org.apache.rocketmq.client.producer.TransactionSendResult;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 告警接入统一编排服务（写路径三层防线 + RocketMQ Half Message 事务建单）：
 * 1. 第 1 层（Redis Lua）：命中活跃指纹直接原子累加 alert_count 返回，零 MQ 消息、零 DB 唯一键冲突
 * 2. 第 2 层（RocketMQ 事务消息）：发送 Half Message -> 本地事务插 ops_ticket -> COMMIT 投递排障 / 冲突收敛 ROLLBACK
 * 3. 第 3 层（消费侧）：TicketInvestigateConsumer 带崩溃租约幂等接管并拉起多智能体排障
 */
@Service
public class AlertIngestService {

    private static final Logger log = LoggerFactory.getLogger(AlertIngestService.class);
    private static final int MAX_LOCK_WAIT_ATTEMPTS = 30;

    private final AlertStormAggregator stormAggregator;
    private final OpsTicketMapper opsTicketMapper;
    private final TicketStateMachineService ticketService;
    private final TicketQueryCacheService queryCacheService;
    private final RocketMQTemplate rocketMQTemplate;

    public AlertIngestService(
            AlertStormAggregator stormAggregator,
            OpsTicketMapper opsTicketMapper,
            TicketStateMachineService ticketService,
            @Autowired(required = false) TicketQueryCacheService queryCacheService,
            @Autowired(required = false) RocketMQTemplate rocketMQTemplate) {
        this.stormAggregator = stormAggregator;
        this.opsTicketMapper = opsTicketMapper;
        this.ticketService = ticketService;
        this.queryCacheService = queryCacheService;
        this.rocketMQTemplate = rocketMQTemplate;
    }

    public CreateTicketResult ingestAlert(
            String serviceName,
            String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            String alertPayloadJson,
            boolean triggerInvestigateMq) {
        return ingestAlert(serviceName, alertFingerprint, faultDomain, severity, alertPayloadJson,
                triggerInvestigateMq, null);
    }

    public CreateTicketResult ingestAlert(
            String serviceName,
            String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            String alertPayloadJson,
            boolean triggerInvestigateMq,
            Long targetProjectId) {
        FaultDomain effectiveDomain = faultDomain != null ? faultDomain : FaultDomain.UNKNOWN;
        Severity effectiveSeverity = severity != null ? severity : Severity.P1;

        for (int attempt = 0; attempt < MAX_LOCK_WAIT_ATTEMPTS; attempt++) {
            StormDecision decision = stormAggregator.checkOrAcquireCreateLock(alertFingerprint);

            if (decision.type() == DecisionType.HIT_ACTIVE && decision.activeTicketId() != null) {
                int updated = opsTicketMapper.incrementAlertCountById(decision.activeTicketId());
                if (updated > 0) {
                    OpsTicket active = opsTicketMapper.selectById(decision.activeTicketId());
                    if (active != null) {
                        if (queryCacheService != null) {
                            queryCacheService.evictCache(active.getTicketNo());
                        }
                        return new CreateTicketResult(active, true);
                    }
                }
                stormAggregator.releaseActiveFingerprint(alertFingerprint);
                continue;
            }

            if (decision.type() == DecisionType.ACQUIRED_CREATE_LOCK) {
                try {
                    if (triggerInvestigateMq && rocketMQTemplate != null) {
                        return sendTransactionCreateTicket(
                                serviceName, alertFingerprint, effectiveDomain, effectiveSeverity,
                                alertPayloadJson, targetProjectId);
                    }
                    return ticketService.createOrConvergeWithPresetTicketNo(
                            ticketService.generateTicketNo(),
                            serviceName, alertFingerprint, effectiveDomain, effectiveSeverity,
                            alertPayloadJson, targetProjectId);
                } finally {
                    stormAggregator.releaseCreateLock(alertFingerprint, decision.lockToken());
                }
            }

            try {
                Thread.sleep(20);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        // 自旋超时兜底：直接走事务消息（仍受 MySQL uk_active_fingerprint 兜底强一致）
        if (triggerInvestigateMq && rocketMQTemplate != null) {
            return sendTransactionCreateTicket(
                    serviceName, alertFingerprint, effectiveDomain, effectiveSeverity,
                    alertPayloadJson, targetProjectId);
        }
        return ticketService.createOrConvergeTicket(
                serviceName, alertFingerprint, effectiveDomain, effectiveSeverity,
                alertPayloadJson, targetProjectId);
    }

    private CreateTicketResult sendTransactionCreateTicket(
            String serviceName,
            String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            String alertPayloadJson,
            Long targetProjectId) {
        String ticketNo = ticketService.generateTicketNo();
        String traceId = TraceContext.ensureTraceId();

        AlertInvestigateMessage mqBody = new AlertInvestigateMessage(
                ticketNo,
                serviceName,
                alertFingerprint,
                faultDomain.name(),
                severity.name(),
                traceId
        );

        Message<AlertInvestigateMessage> message = MessageBuilder.withPayload(mqBody)
                .setHeader(RocketMQHeaders.KEYS, ticketNo)
                .setHeader("traceId", traceId)
                .build();

        AtomicReference<CreateTicketResult> resultHolder = new AtomicReference<>();
        AtomicReference<Throwable> errorHolder = new AtomicReference<>();
        TxCreateArg txArg = new TxCreateArg(
                ticketNo, serviceName, alertFingerprint, faultDomain, severity,
                alertPayloadJson, targetProjectId, resultHolder, errorHolder);

        TransactionSendResult sendResult = rocketMQTemplate.sendMessageInTransaction(
                OpsPilotMqTopics.ALERT_INVESTIGATE_TOPIC,
                message,
                txArg
        );

        log.info("RocketMQ 事务建单执行完成: ticketNo={}, localTxState={}, msgId={}",
                ticketNo, sendResult.getLocalTransactionState(), sendResult.getMsgId());

        if (errorHolder.get() != null) {
            Throwable cause = errorHolder.get();
            if (cause instanceof BizException biz) {
                throw biz;
            }
            throw new BizException(ErrorCode.INTERNAL_ERROR, "事务建单失败: " + cause.getMessage(), cause);
        }

        CreateTicketResult result = resultHolder.get();
        if (result == null) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "事务建单未返回工单结果: ticketNo=" + ticketNo);
        }
        return result;
    }
}
