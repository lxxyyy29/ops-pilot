package com.opspilot.alert.mq;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import org.apache.rocketmq.spring.annotation.RocketMQTransactionListener;
import org.apache.rocketmq.spring.core.RocketMQLocalTransactionListener;
import org.apache.rocketmq.spring.core.RocketMQLocalTransactionState;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.messaging.Message;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/**
 * RocketMQ 告警建单事务消息监听器（对应主控 MySQL 库）：
 * - executeLocalTransaction：向 MySQL 插入 ops_ticket；成功建单返回 COMMIT 投递排障消息，
 *   若触发 uk_active_fingerprint 冲突收敛则返回 ROLLBACK 丢弃 Half Message（绝不发重复排障消息）
 * - checkLocalTransaction：Broker 未收到二次确认时按 ticketNo 回查 MySQL ops_ticket
 */
@Component
@ConditionalOnProperty(name = "opspilot.mq.consumers.enabled", havingValue = "true", matchIfMissing = true)
@RocketMQTransactionListener
public class AlertTransactionListener implements RocketMQLocalTransactionListener {

    private static final Logger log = LoggerFactory.getLogger(AlertTransactionListener.class);

    private final TicketStateMachineService ticketService;
    private final OpsTicketMapper opsTicketMapper;
    private final ObjectMapper objectMapper;

    public AlertTransactionListener(
            TicketStateMachineService ticketService,
            OpsTicketMapper opsTicketMapper,
            ObjectMapper objectMapper) {
        this.ticketService = ticketService;
        this.opsTicketMapper = opsTicketMapper;
        this.objectMapper = objectMapper;
    }

    public record TxCreateArg(
            String ticketNo,
            String serviceName,
            String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            String alertPayloadJson,
            Long targetProjectId,
            AtomicReference<CreateTicketResult> resultHolder,
            AtomicReference<Throwable> errorHolder
    ) {
        public TxCreateArg(
                String ticketNo,
                String serviceName,
                String alertFingerprint,
                FaultDomain faultDomain,
                Severity severity,
                String alertPayloadJson,
                AtomicReference<CreateTicketResult> resultHolder,
                AtomicReference<Throwable> errorHolder) {
            this(ticketNo, serviceName, alertFingerprint, faultDomain, severity,
                    alertPayloadJson, null, resultHolder, errorHolder);
        }
    }

    @Override
    public RocketMQLocalTransactionState executeLocalTransaction(Message msg, Object arg) {
        if (!(arg instanceof TxCreateArg txArg)) {
            log.error("事务消息缺少 TxCreateArg 参数，回滚 Half Message");
            return RocketMQLocalTransactionState.ROLLBACK;
        }
        try {
            CreateTicketResult created = ticketService.createOrConvergeWithPresetTicketNo(
                    txArg.ticketNo(),
                    txArg.serviceName(),
                    txArg.alertFingerprint(),
                    txArg.faultDomain(),
                    txArg.severity(),
                    txArg.alertPayloadJson(),
                    txArg.targetProjectId()
            );
            txArg.resultHolder().set(created);

            if (created.deduplicated()) {
                log.info("本地事务命中并发条件唯一键收敛，回滚 Half Message 不重复发排障: ticketNo={}",
                        created.ticket().getTicketNo());
                return RocketMQLocalTransactionState.ROLLBACK;
            }
            log.info("本地事务建单成功，提交 Half Message 触发异步排障: ticketNo={}",
                    created.ticket().getTicketNo());
            return RocketMQLocalTransactionState.COMMIT;
        } catch (Throwable ex) {
            log.error("本地事务建单异常，回滚 Half Message: ticketNo={}, err={}",
                    txArg.ticketNo(), ex.getMessage(), ex);
            txArg.errorHolder().set(ex);
            return RocketMQLocalTransactionState.ROLLBACK;
        }
    }

    @Override
    public RocketMQLocalTransactionState checkLocalTransaction(Message msg) {
        String ticketNo = extractTicketNo(msg);
        if (ticketNo == null || ticketNo.isBlank()) {
            log.warn("事务回查无法提取 ticketNo，返回 ROLLBACK");
            return RocketMQLocalTransactionState.ROLLBACK;
        }
        OpsTicket existing = opsTicketMapper.selectByTicketNo(ticketNo);
        if (existing != null) {
            log.info("事务回查命中已落库工单，确认 COMMIT: ticketNo={}", ticketNo);
            return RocketMQLocalTransactionState.COMMIT;
        }
        log.info("事务回查未查到工单，确认 ROLLBACK: ticketNo={}", ticketNo);
        return RocketMQLocalTransactionState.ROLLBACK;
    }

    private String extractTicketNo(Message msg) {
        if (msg == null) {
            return null;
        }
        Object headerKey = msg.getHeaders().get(RocketMQHeaders.KEYS);
        if (headerKey != null && !headerKey.toString().isBlank()) {
            return headerKey.toString();
        }
        Object prefixedKey = msg.getHeaders().get("rocketmq_" + RocketMQHeaders.KEYS);
        if (prefixedKey != null && !prefixedKey.toString().isBlank()) {
            return prefixedKey.toString();
        }
        Object payload = msg.getPayload();
        String json = payload instanceof byte[] bytes
                ? new String(bytes, StandardCharsets.UTF_8)
                : String.valueOf(payload);
        try {
            JsonNode node = objectMapper.readTree(json);
            String ticketNo = node.path("ticketNo").asText("");
            return ticketNo.isBlank() ? null : ticketNo;
        } catch (Exception ignored) {
            return null;
        }
    }
}
