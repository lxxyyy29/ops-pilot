package com.opspilot.alert.service;

import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.dedup.AlertStormAggregator;
import com.opspilot.alert.dedup.AlertStormAggregator.DecisionType;
import com.opspilot.alert.dedup.AlertStormAggregator.StormDecision;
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
 * 1. 写路径防重三层防线：Redis Lua 活跃指纹收敛 -> 瞬时建单短锁 -> MySQL uk_active_fingerprint 条件唯一键兜底
 * 2. 状态跃迁双保险：代码枚举合法矩阵强校验 + MySQL WHERE status = fromStatus 原子 CAS 更新
 * 3. 终态释放：进入任意终态自动同步置 active_fingerprint = NULL、显式 DEL Redis 活跃键、失效详情缓存并释放 SSE
 */
@Service
public class TicketStateMachineService {

    private static final Logger log = LoggerFactory.getLogger(TicketStateMachineService.class);
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final int MAX_LOCK_WAIT_ATTEMPTS = 30;

    private final OpsTicketMapper opsTicketMapper;
    private final TicketEventPublisher eventPublisher;
    private final AlertStormAggregator stormAggregator;
    private final TicketQueryCacheService queryCacheService;

    public TicketStateMachineService(
            OpsTicketMapper opsTicketMapper,
            @Autowired(required = false) TicketEventPublisher eventPublisher,
            @Autowired(required = false) AlertStormAggregator stormAggregator,
            @Autowired(required = false) TicketQueryCacheService queryCacheService) {
        this.opsTicketMapper = opsTicketMapper;
        this.eventPublisher = eventPublisher;
        this.stormAggregator = stormAggregator;
        this.queryCacheService = queryCacheService;
    }

    public record CreateTicketResult(OpsTicket ticket, boolean deduplicated) {
    }

    public record TransitionPatch(
            FaultDomain faultDomain,
            DiagnosisMode diagnosisMode,
            String rcaSummary,
            String rcaVerdictJson,
            String evidenceSnapshot,
            String ownerNode,
            LocalDateTime heartbeatTime,
            String reason
    ) {
        public TransitionPatch(
                FaultDomain faultDomain,
                DiagnosisMode diagnosisMode,
                String rcaSummary,
                String evidenceSnapshot,
                String ownerNode,
                LocalDateTime heartbeatTime,
                String reason) {
            this(faultDomain, diagnosisMode, rcaSummary, null, evidenceSnapshot, ownerNode, heartbeatTime, reason);
        }

        public static TransitionPatch empty() {
            return new TransitionPatch(null, null, null, null, null, null, null, null);
        }

        public static TransitionPatch investigating(String ownerNode) {
            return new TransitionPatch(null, null, null, null, null, ownerNode, LocalDateTime.now(), "开始排障取证");
        }

        public static TransitionPatch resolved(FaultDomain domain, String rcaSummary, String evidenceSnapshot) {
            return resolved(domain, rcaSummary, null, evidenceSnapshot);
        }

        public static TransitionPatch resolved(
                FaultDomain domain,
                String rcaSummary,
                String rcaVerdictJson,
                String evidenceSnapshot) {
            return new TransitionPatch(domain, DiagnosisMode.AI, rcaSummary, rcaVerdictJson,
                    evidenceSnapshot, null, LocalDateTime.now(), "根因分析完成");
        }

        public static TransitionPatch pendingApproval(FaultDomain domain, String rcaSummary, String evidenceSnapshot, String reason) {
            return pendingApproval(domain, rcaSummary, null, evidenceSnapshot, reason);
        }

        public static TransitionPatch pendingApproval(
                FaultDomain domain,
                String rcaSummary,
                String rcaVerdictJson,
                String evidenceSnapshot,
                String reason) {
            return new TransitionPatch(domain, null, rcaSummary, rcaVerdictJson,
                    evidenceSnapshot, null, LocalDateTime.now(), reason);
        }

        public static TransitionPatch degradedDone(
                FaultDomain domain,
                String rcaSummary,
                String rcaVerdictJson,
                String evidenceSnapshot,
                String reason) {
            return new TransitionPatch(domain, DiagnosisMode.RULE_DEGRADED, rcaSummary, rcaVerdictJson,
                    evidenceSnapshot, null, LocalDateTime.now(), reason);
        }

        public static TransitionPatch executing(String reason) {
            return new TransitionPatch(null, null, null, null, null, null, LocalDateTime.now(), reason);
        }

        public static TransitionPatch verifying(String reason) {
            return new TransitionPatch(null, null, null, null, null, null, LocalDateTime.now(), reason);
        }

        public static TransitionPatch terminal(String rcaSummary, String reason) {
            return new TransitionPatch(null, null, rcaSummary, null, null, null, LocalDateTime.now(), reason);
        }
    }

    /**
     * 创建工单或收敛至已有活跃工单（Redis Lua 前置收敛 + MySQL uk_active_fingerprint 兜底强一致）
     */
    public CreateTicketResult createOrConvergeTicket(
            String serviceName,
            String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            String alertPayloadJson) {
        return createOrConvergeTicket(serviceName, alertFingerprint, faultDomain, severity, alertPayloadJson, null);
    }

    public CreateTicketResult createOrConvergeTicket(
            String serviceName,
            String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            String alertPayloadJson,
            Long targetProjectId) {
        if (stormAggregator == null) {
            return insertOrConvergeInDatabase(
                    serviceName, alertFingerprint, faultDomain, severity, alertPayloadJson, targetProjectId);
        }

        for (int attempt = 0; attempt < MAX_LOCK_WAIT_ATTEMPTS; attempt++) {
            StormDecision decision = stormAggregator.checkOrAcquireCreateLock(alertFingerprint);

            if (decision.type() == DecisionType.HIT_ACTIVE && decision.activeTicketId() != null) {
                int updated = opsTicketMapper.incrementAlertCountById(decision.activeTicketId());
                if (updated > 0) {
                    OpsTicket active = opsTicketMapper.selectById(decision.activeTicketId());
                    if (active != null) {
                        evictCache(active.getTicketNo());
                        return new CreateTicketResult(active, true);
                    }
                }
                // 极端竞态：DB 已先进入终态而 Redis 键尚未删净，清掉陈旧键后重试建新单
                stormAggregator.releaseActiveFingerprint(alertFingerprint);
                continue;
            }

            if (decision.type() == DecisionType.ACQUIRED_CREATE_LOCK) {
                try {
                    return insertOrConvergeInDatabase(
                            serviceName, alertFingerprint, faultDomain, severity, alertPayloadJson, targetProjectId);
                } finally {
                    stormAggregator.releaseCreateLock(alertFingerprint, decision.lockToken());
                }
            }

            // BUSY_RETRY：另一线程正在毫秒级建单，短暂退避后立即命中 HIT_ACTIVE
            try {
                Thread.sleep(20);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        // 自旋超时兜底：直接交由 MySQL uk_active_fingerprint 强一致仲裁
        return insertOrConvergeInDatabase(
                serviceName, alertFingerprint, faultDomain, severity, alertPayloadJson, targetProjectId);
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
                effective.rcaVerdictJson(),
                effective.evidenceSnapshot(),
                effective.ownerNode(),
                effective.heartbeatTime()
        );

        if (affected == 0) {
            throw new BizException(ErrorCode.STATE_CONCURRENT_CONFLICT,
                    "CAS 状态跃迁失败（工单不存在或状态已变更）: ticketId=" + ticketId
                            + ", expected=" + expectedFrom + ", target=" + targetTo);
        }

        OpsTicket updated = opsTicketMapper.selectById(ticketId);
        if (updated != null) {
            evictCache(updated.getTicketNo());
            if (releaseActiveFingerprint && stormAggregator != null) {
                stormAggregator.releaseActiveFingerprint(updated.getAlertFingerprint());
            }
        }

        log.info("工单状态跃迁成功: ticketId={}, {} -> {}, releaseFingerprint={}",
                ticketId, expectedFrom, targetTo, releaseActiveFingerprint);

        publishStateChange(ticketId, expectedFrom, targetTo, effective.reason());
        if (releaseActiveFingerprint && eventPublisher != null) {
            eventPublisher.complete(ticketId);
        }
        return updated;
    }

    public OpsTicket getById(Long ticketId) {
        OpsTicket ticket = opsTicketMapper.selectById(ticketId);
        if (ticket == null) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: id=" + ticketId);
        }
        return ticket;
    }

    /**
     * 回归验证失败后尝试 CAS 回退 INVESTIGATING（硬性限制 reinvestigate_count < maxReinvestigateCount，严禁无限循环）
     */
    public boolean tryReinvestigate(Long ticketId, int maxReinvestigateCount, String reason) {
        int affected = opsTicketMapper.casReinvestigate(ticketId, maxReinvestigateCount);
        if (affected == 0) {
            return false;
        }
        OpsTicket updated = opsTicketMapper.selectById(ticketId);
        if (updated != null) {
            evictCache(updated.getTicketNo());
        }
        log.warn("回归验证未通过，工单回退重查: ticketId={}, reinvestigateCount={}",
                ticketId, updated != null ? updated.getReinvestigateCount() : -1);
        publishStateChange(ticketId, TicketStatus.VERIFYING, TicketStatus.INVESTIGATING, reason);
        return true;
    }

    public List<OpsTicket> findZombieTickets(LocalDateTime heartbeatBefore, int limit) {
        return opsTicketMapper.selectZombieTickets(heartbeatBefore, Math.max(1, Math.min(limit, 100)));
    }

    public void refreshHeartbeat(Long ticketId) {
        opsTicketMapper.refreshHeartbeat(ticketId);
    }

    public OpsTicket getByTicketNo(String ticketNo) {
        OpsTicket ticket = opsTicketMapper.selectByTicketNo(ticketNo);
        if (ticket == null) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: ticketNo=" + ticketNo);
        }
        return ticket;
    }

    public List<OpsTicket> listTickets(String status, String faultDomain, String severity, int limit) {
        return listTickets(status, faultDomain, severity, limit, DataIsolationRules.TicketDataScope.REAL);
    }

    public List<OpsTicket> listTickets(
            String status,
            String faultDomain,
            String severity,
            int limit,
            DataIsolationRules.TicketDataScope scope) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        DataIsolationRules.TicketDataScope effectiveScope = scope != null ? scope : DataIsolationRules.TicketDataScope.REAL;
        return opsTicketMapper.selectTicketsByScope(
                status != null && !status.isBlank() ? status.trim() : null,
                faultDomain != null && !faultDomain.isBlank() ? faultDomain.trim() : null,
                severity != null && !severity.isBlank() ? severity.trim() : null,
                effectiveScope.name(),
                safeLimit
        );
    }

    /**
     * 供 RocketMQ 本地事务监听器使用：用预先生成的 ticketNo 落库建单，或冲突收敛至已有活跃工单
     */
    public CreateTicketResult createOrConvergeWithPresetTicketNo(
            String presetTicketNo,
            String serviceName,
            String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            String alertPayloadJson) {
        return createOrConvergeWithPresetTicketNo(
                presetTicketNo, serviceName, alertFingerprint, faultDomain, severity, alertPayloadJson, null);
    }

    public CreateTicketResult createOrConvergeWithPresetTicketNo(
            String presetTicketNo,
            String serviceName,
            String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            String alertPayloadJson,
            Long targetProjectId) {
        return insertOrConvergeInDatabase(
                presetTicketNo, serviceName, alertFingerprint, faultDomain, severity, alertPayloadJson, targetProjectId);
    }

    private CreateTicketResult insertOrConvergeInDatabase(
            String serviceName,
            String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            String alertPayloadJson,
            Long targetProjectId) {
        return insertOrConvergeInDatabase(
                generateTicketNo(), serviceName, alertFingerprint, faultDomain, severity, alertPayloadJson, targetProjectId);
    }

    private CreateTicketResult insertOrConvergeInDatabase(
            String ticketNo,
            String serviceName,
            String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            String alertPayloadJson,
            Long targetProjectId) {
        OpsTicket ticket = new OpsTicket();
        ticket.setTicketNo(ticketNo != null && !ticketNo.isBlank() ? ticketNo : generateTicketNo());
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
        ticket.setTargetProjectId(targetProjectId);
        ticket.setReinvestigateCount(0);
        ticket.setVersion(0);

        try {
            opsTicketMapper.insert(ticket);
            if (stormAggregator != null) {
                stormAggregator.bindActiveFingerprint(alertFingerprint, ticket.getId());
            }
            if (queryCacheService != null) {
                queryCacheService.registerTicketNo(ticket.getTicketNo());
            }
            log.info("新建工单成功: ticketId={}, ticketNo={}, fingerprint={}",
                    ticket.getId(), ticket.getTicketNo(), alertFingerprint);
            publishStateChange(ticket.getId(), null, TicketStatus.PENDING, "收到告警并建单");
            return new CreateTicketResult(opsTicketMapper.selectById(ticket.getId()), false);
        } catch (DuplicateKeyException ex) {
            opsTicketMapper.incrementAlertCountByActiveFingerprint(alertFingerprint);
            OpsTicket existing = opsTicketMapper.selectByActiveFingerprint(alertFingerprint);
            if (existing == null) {
                throw new BizException(ErrorCode.STATE_CONCURRENT_CONFLICT,
                        "活跃工单在收敛瞬间已进入终态，请重试建单");
            }
            if (stormAggregator != null) {
                stormAggregator.bindActiveFingerprint(alertFingerprint, existing.getId());
            }
            evictCache(existing.getTicketNo());
            log.info("告警命中 MySQL 条件唯一键并收敛: ticketId={}, ticketNo={}, alertCount={}",
                    existing.getId(), existing.getTicketNo(), existing.getAlertCount());
            return new CreateTicketResult(existing, true);
        }
    }

    private void evictCache(String ticketNo) {
        if (queryCacheService != null) {
            queryCacheService.evictCache(ticketNo);
        }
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

    public String generateTicketNo() {
        String datePart = LocalDateTime.now().format(DATE_FMT);
        String randomPart = UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase();
        return "OPS-" + datePart + "-" + randomPart;
    }
}
