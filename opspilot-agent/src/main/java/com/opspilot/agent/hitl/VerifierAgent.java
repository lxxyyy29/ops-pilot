package com.opspilot.agent.hitl;

import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketAction;
import com.opspilot.alert.service.AuditLogService;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.StepType;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.spi.TargetProbePort;
import com.opspilot.common.spi.TargetProbePort.MqConsumerLagInfo;
import com.opspilot.common.spi.TargetProbePort.PoolMetrics;
import com.opspilot.common.spi.TargetProbePort.RedisBigKeyInfo;
import com.opspilot.common.spi.TargetProbePort.SlowSqlInfo;
import com.opspilot.common.spi.TargetProbePort.ThreadPoolMetrics;
import com.opspilot.common.spi.TargetRemediationPort.RemediationResult;
import com.opspilot.common.spi.TicketEventPublisher;
import com.opspilot.common.trace.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Stage 4 确定性回归验证器（VerifierAgent · 对齐设计基线 §4.3 与 §9.2）：
 * 高危修复执行完毕进入 VERIFYING 后，等待短暂稳态窗口，重新调用对应故障域的只读探针复查核心健康指标：
 * - 指标恢复正常：CAS VERIFYING -> RESOLVED（置 active_fingerprint=NULL 释放活跃指纹并完结 SSE）
 * - 指标仍未恢复：若 reinvestigate_count < 1，CAS 回退一次 VERIFYING -> INVESTIGATING；若已达上限，CAS 转 MANUAL_REQUIRED 防无限死循环！
 */
@Component
public class VerifierAgent {

    private static final Logger log = LoggerFactory.getLogger(VerifierAgent.class);
    public static final int MAX_REINVESTIGATE_COUNT = 1;
    private static final int DB_HEALTHY_MAX_ACTIVE = 2;
    private static final int DB_SLOW_SQL_CHECK_THRESHOLD_SEC = 5;

    private final TargetProbePort targetProbePort;
    private final TicketStateMachineService ticketService;
    private final TicketEventPublisher eventPublisher;
    private final AuditLogService auditLogService;
    private final long settleWaitMs;

    public VerifierAgent(
            TargetProbePort targetProbePort,
            TicketStateMachineService ticketService,
            @Autowired(required = false) TicketEventPublisher eventPublisher,
            @Autowired(required = false) AuditLogService auditLogService,
            @Value("${opspilot.verifier.settle-ms:1500}") long settleWaitMs) {
        this.targetProbePort = targetProbePort;
        this.ticketService = ticketService;
        this.eventPublisher = eventPublisher;
        this.auditLogService = auditLogService;
        this.settleWaitMs = Math.max(0L, settleWaitMs);
    }

    public record VerificationOutcome(
            boolean passed,
            boolean reinvestigateTriggered,
            String finalTicketStatus,
            String summary,
            Map<String, Object> metrics
    ) {
    }

    public VerificationOutcome verifyAfterRemediation(
            OpsTicket ticket,
            OpsTicketAction action,
            RemediationResult remediationResult) {
        long startMs = System.currentTimeMillis();
        if (settleWaitMs > 0) {
            try {
                Thread.sleep(settleWaitMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }

        FaultDomain domain = parseDomain(ticket.getFaultDomain());
        HealthCheckResult check = evaluateDomainHealth(domain, remediationResult);
        long costMs = System.currentTimeMillis() - startMs;

        Map<String, Object> verifyPayload = new LinkedHashMap<>();
        verifyPayload.put("actionId", action.getId());
        verifyPayload.put("toolName", action.getToolName());
        verifyPayload.put("domain", domain.name());
        verifyPayload.put("passed", check.passed());
        verifyPayload.put("summary", check.summary());
        verifyPayload.put("metrics", check.metrics());

        if (eventPublisher != null) {
            eventPublisher.publish(ticket.getId(), TicketEventType.VERIFY_RESULT, "VerifierAgent", verifyPayload);
        }
        if (auditLogService != null) {
            auditLogService.record(
                    ticket.getId(),
                    TraceContext.getTraceId(),
                    "VerifierAgent",
                    99,
                    StepType.STATE,
                    0,
                    0,
                    verifyPayload,
                    costMs
            );
        }

        if (check.passed()) {
            String summary = "【回归验证通过】" + check.summary() + "（修复动作：" + action.getToolName() + "）";
            OpsTicket resolved = ticketService.transition(
                    ticket.getId(),
                    TicketStatus.VERIFYING,
                    TicketStatus.RESOLVED,
                    TransitionPatch.terminal(appendSummary(ticket.getRcaSummary(), summary), "回归验证通过，工单闭环")
            );
            log.info("VerifierAgent 回归验证通过，工单已闭环 RESOLVED: ticketId={}, domain={}", ticket.getId(), domain);
            return new VerificationOutcome(true, false, resolved.getStatus(), summary, check.metrics());
        }

        // 指标未恢复：严格限制最多回退重查 1 次，超限则转 MANUAL_REQUIRED
        boolean canReinvestigate = ticketService.tryReinvestigate(
                ticket.getId(),
                MAX_REINVESTIGATE_COUNT,
                "回归验证未通过（" + check.summary() + "），触发第 1 次受限重查"
        );
        if (canReinvestigate) {
            String summary = "【回归验证未通过·已回退重查】" + check.summary();
            log.warn("VerifierAgent 验证未通过，工单已回退 INVESTIGATING 重查: ticketId={}", ticket.getId());
            return new VerificationOutcome(false, true, TicketStatus.INVESTIGATING.name(), summary, check.metrics());
        }

        String manualSummary = "【回归验证未通过·转人工接管】已达最大重查上限(" + MAX_REINVESTIGATE_COUNT + "次)，原因：" + check.summary();
        OpsTicket manual = ticketService.transition(
                ticket.getId(),
                TicketStatus.VERIFYING,
                TicketStatus.MANUAL_REQUIRED,
                TransitionPatch.terminal(appendSummary(ticket.getRcaSummary(), manualSummary), "回归验证持续失败，升级人工接管")
        );
        log.error("VerifierAgent 多次验证未通过，工单已转 MANUAL_REQUIRED: ticketId={}", ticket.getId());
        return new VerificationOutcome(false, false, manual.getStatus(), manualSummary, check.metrics());
    }

    private HealthCheckResult evaluateDomainHealth(FaultDomain domain, RemediationResult remediationResult) {
        Map<String, Object> metrics = new LinkedHashMap<>();
        switch (domain) {
            case DB -> {
                PoolMetrics pool = targetProbePort.getHikariPoolMetrics();
                List<SlowSqlInfo> slowSqls = targetProbePort.queryActiveSlowSql(DB_SLOW_SQL_CHECK_THRESHOLD_SEC);
                metrics.put("activeConnections", pool.activeConnections());
                metrics.put("maxPoolSize", pool.maxPoolSize());
                metrics.put("threadsAwaiting", pool.threadsAwaitingConnection());
                metrics.put("activeSlowSqlOver5s", slowSqls.size());

                boolean healthy = pool.activeConnections() <= DB_HEALTHY_MAX_ACTIVE && slowSqls.isEmpty();
                String summary = healthy
                        ? String.format("DB 连接池活跃数=%d/%d (<=%d) 且无超 5s 活跃慢 SQL",
                                pool.activeConnections(), pool.maxPoolSize(), DB_HEALTHY_MAX_ACTIVE)
                        : String.format("DB 尚未恢复：活跃连接=%d/%d, 仍存在 %d 条超 5s 慢 SQL",
                                pool.activeConnections(), pool.maxPoolSize(), slowSqls.size());
                return new HealthCheckResult(healthy, summary, metrics);
            }
            case APP -> {
                ThreadPoolMetrics tp = targetProbePort.getJvmThreadPoolMetrics();
                metrics.put("activeCount", tp.activeCount());
                metrics.put("queueSize", tp.queueSize());
                metrics.put("queueCapacity", tp.queueCapacity());
                metrics.put("rejectedCount", tp.rejectedCount());

                boolean healthy = tp.queueSize() == 0 && (remediationResult == null || remediationResult.success());
                String summary = healthy
                        ? String.format("APP 线程池队列积压已清空(queue=%d/%d)，降级/修复生效",
                                tp.queueSize(), tp.queueCapacity())
                        : String.format("APP 线程池仍有积压(queue=%d/%d)", tp.queueSize(), tp.queueCapacity());
                return new HealthCheckResult(healthy, summary, metrics);
            }
            case REDIS -> {
                List<RedisBigKeyInfo> bigKeys = targetProbePort.scanBigKeys("sim:biz:bigkey:", 10);
                metrics.put("remainingBigKeys", bigKeys.size());
                boolean healthy = bigKeys.isEmpty() && (remediationResult == null || remediationResult.success());
                String summary = healthy
                        ? "REDIS 靶场大 Key 已清理完毕（remainingBigKeys=0）"
                        : "REDIS 靶场仍存在 " + bigKeys.size() + " 个大 Key 未清理";
                return new HealthCheckResult(healthy, summary, metrics);
            }
            case MQ -> {
                MqConsumerLagInfo lag = targetProbePort.getMqConsumerLag(
                        "SIM_ORDER_EVENT_TOPIC", "SIM_ORDER_CONSUMER_GROUP");
                metrics.put("consumerLag", lag.consumerLag());
                metrics.put("consumerPaused", lag.consumerPaused());
                metrics.put("dlqCount", lag.dlqCount());
                boolean healthy = !lag.consumerPaused() && lag.consumerLag() == 0;
                String summary = healthy
                        ? "MQ 消费组已恢复正常消费且积压归零（consumerLag=0）"
                        : String.format("MQ 消费仍异常：paused=%s, consumerLag=%d", lag.consumerPaused(), lag.consumerLag());
                return new HealthCheckResult(healthy, summary, metrics);
            }
            default -> {
                boolean ok = remediationResult != null && remediationResult.success();
                metrics.put("remediationSuccess", ok);
                return new HealthCheckResult(
                        ok,
                        ok ? domain.name() + " 域修复执行成功，基础回归校验通过" : domain.name() + " 域修复未生效",
                        metrics
                );
            }
        }
    }

    private static FaultDomain parseDomain(String raw) {
        if (raw == null || raw.isBlank()) {
            return FaultDomain.UNKNOWN;
        }
        try {
            return FaultDomain.valueOf(raw.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return FaultDomain.UNKNOWN;
        }
    }

    private static String appendSummary(String existing, String addition) {
        if (existing == null || existing.isBlank()) {
            return addition;
        }
        return existing + "\n\n" + addition;
    }

    private record HealthCheckResult(boolean passed, String summary, Map<String, Object> metrics) {
    }
}
