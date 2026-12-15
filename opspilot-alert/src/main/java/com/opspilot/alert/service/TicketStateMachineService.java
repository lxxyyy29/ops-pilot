package com.opspilot.alert.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.common.enums.DiagnosisMode;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.TicketEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 工单领域与 CAS 状态机唯一入口：
 * 1. 建单并发防重：依赖 MySQL uk_active_fingerprint 条件唯一键，冲突即原子累加 alert_count
 * 2. 状态跃迁双保险：代码枚举合法矩阵强校验 + MySQL WHERE status = fromStatus 原子 CAS 更新
 * 3. 终态释放：进入任意终态自动同步置 active_fingerprint = NULL，允许未来同指纹重建新单
 */
@Service
public class TicketStateMachineService {

    private static final Logger log = LoggerFactory.getLogger(TicketStateMachineService.class);
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final OpsTicketMapper opsTicketMapper;
    private final TicketEventPublisher eventPublisher;

    public TicketStateMachineService(
            OpsTicketMapper opsTicketMapper,
            @Autowired(required = false) TicketEventPublisher eventPublisher) {
        this.opsTicketMapper = opsTicketMapper;
        this.eventPublisher = eventPublisher;
    }

    public record CreateTicketResult(OpsTicket ticket, boolean deduplicated) {
    }

    public record TransitionPatch(
            FaultDomain faultDomain,
            DiagnosisMode diagnosisMode,
            String rcaSummary,
            String evidenceSnapshot,
            String ownerNode,
            LocalDateTime heartbeatTime,
            String reason
    ) {
        public static TransitionPatch empty() {
            return new TransitionPatch(null, null, null, null, null, null, null);
        }

        public static TransitionPatch investigating(String ownerNode) {
            return new TransitionPatch(null, null, null, null, ownerNode, LocalDateTime.now(), "开始排障取证");
        }

        public static TransitionPatch resolved(FaultDomain domain, String rcaSummary, String evidenceSnapshot) {
            return new TransitionPatch(domain, DiagnosisMode.AI, rcaSummary, evidenceSnapshot, null, LocalDateTime.now(), "根因分析完成");
        }
    }

    /**
     * 创建工单或收敛至已有活跃工单（数据库条件唯一键 uk_active_fingerprint 兜底强一致）
     */
    public CreateTicketResult createOrConvergeTicket(
            String serviceName,
            String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            String alertPayloadJson) {
        OpsTicket ticket = new OpsTicket();
        ticket.setTicketNo(generateTicketNo());
        ticket.setServiceName(serviceName);
        ticket.setAlertFingerprint(alertFingerprint);
        ticket.setActiveFingerprint(alertFingerprint);
        ticket.setFaultDomain(faultDomain != null ? faultDomain.name() : FaultDomain.UNKNOWN.name());
        ticket.setSeverity(severity != null ? severity.name() : Severity.P1.name());
        ticket.setStatus(TicketStatus.PENDING.name());
        ticket.setDiagnosisMode(DiagnosisMode.AI.name());
        ticket.setAlertCount(1);
        ticket.setLastFiredAt(LocalDateTime.now());
        ticket.setAlertPayload(alertPayloadJson != null ? alertPayloadJson : "{}");
        ticket.setReinvestigateCount(0);
        ticket.setVersion(0);

        try {
            opsTicketMapper.insert(ticket);
            log.info("新建工单成功: ticketId={}, ticketNo={}, fingerprint={}",
                    ticket.getId(), ticket.getTicketNo(), alertFingerprint);
            publishStateChange(ticket.getId(), null, TicketStatus.PENDING, "收到告警并建单");
            return new CreateTicketResult(opsTicketMapper.selectById(ticket.getId()), false);
        } catch (DuplicateKeyException ex) {
            // 并发窗口下已被其他线程建出活跃工单：原子累加收敛次数并返回已有工单
            opsTicketMapper.incrementAlertCountByActiveFingerprint(alertFingerprint);
            OpsTicket existing = opsTicketMapper.selectByActiveFingerprint(alertFingerprint);
            if (existing == null) {
                throw new BizException(ErrorCode.STATE_CONCURRENT_CONFLICT,
                        "活跃工单在收敛瞬间已进入终态，请重试建单");
            }
            log.info("告警命中活跃工单并收敛: ticketId={}, ticketNo={}, alertCount={}",
                    existing.getId(), existing.getTicketNo(), existing.getAlertCount());
            return new CreateTicketResult(existing, true);
        }
    }

    /**
     * 严格 CAS 状态跃迁（唯一合法状态变更入口）
     */
    public OpsTicket transition(
            Long ticketId,
            TicketStatus expectedFrom,
            TicketStatus targetTo,
            TransitionPatch patch) {
        if (expectedFrom == null || targetTo == null || !expectedFrom.canTransitionTo(targetTo)) {
            throw new BizException(ErrorCode.INVALID_STATE_TRANSITION,
                    "非法状态跃迁: " + expectedFrom + " -> " + targetTo);
        }

        TransitionPatch effective = patch != null ? patch : TransitionPatch.empty();
        boolean releaseActiveFingerprint = targetTo.isTerminal();

        int affected = opsTicketMapper.casTransition(
                ticketId,
                expectedFrom.name(),
                targetTo.name(),
                releaseActiveFingerprint,
                effective.faultDomain() != null ? effective.faultDomain().name() : null,
                effective.diagnosisMode() != null ? effective.diagnosisMode().name() : null,
                effective.rcaSummary(),
                effective.evidenceSnapshot(),
                effective.ownerNode(),
                effective.heartbeatTime()
        );

        if (affected == 0) {
            throw new BizException(ErrorCode.STATE_CONCURRENT_CONFLICT,
                    "CAS 状态跃迁失败（工单不存在或状态已变更）: ticketId=" + ticketId
                            + ", expected=" + expectedFrom + ", target=" + targetTo);
        }

        log.info("工单状态跃迁成功: ticketId={}, {} -> {}, releaseFingerprint={}",
                ticketId, expectedFrom, targetTo, releaseActiveFingerprint);

        publishStateChange(ticketId, expectedFrom, targetTo, effective.reason());
        if (releaseActiveFingerprint && eventPublisher != null) {
            eventPublisher.complete(ticketId);
        }
        return opsTicketMapper.selectById(ticketId);
    }

    public OpsTicket getById(Long ticketId) {
        OpsTicket ticket = opsTicketMapper.selectById(ticketId);
        if (ticket == null) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: id=" + ticketId);
        }
        return ticket;
    }

    public OpsTicket getByTicketNo(String ticketNo) {
        OpsTicket ticket = opsTicketMapper.selectByTicketNo(ticketNo);
        if (ticket == null) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: ticketNo=" + ticketNo);
        }
        return ticket;
    }

    public List<OpsTicket> listTickets(String status, String faultDomain, String severity, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        LambdaQueryWrapper<OpsTicket> wrapper = new LambdaQueryWrapper<OpsTicket>()
                .eq(status != null && !status.isBlank(), OpsTicket::getStatus, status)
                .eq(faultDomain != null && !faultDomain.isBlank(), OpsTicket::getFaultDomain, faultDomain)
                .eq(severity != null && !severity.isBlank(), OpsTicket::getSeverity, severity)
                .orderByDesc(OpsTicket::getId)
                .last("LIMIT " + safeLimit);
        return opsTicketMapper.selectList(wrapper);
    }

    private void publishStateChange(Long ticketId, TicketStatus from, TicketStatus to, String reason) {
        if (eventPublisher == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("from", from != null ? from.name() : null);
        payload.put("to", to.name());
        payload.put("terminal", to.isTerminal());
        payload.put("reason", reason != null ? reason : "");
        eventPublisher.publish(ticketId, TicketEventType.STATE_CHANGE, "StateMachine", payload);
    }

    private String generateTicketNo() {
        String datePart = LocalDateTime.now().format(DATE_FMT);
        String randomPart = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase();
        return "OPS-" + datePart + "-" + randomPart;
    }
}
