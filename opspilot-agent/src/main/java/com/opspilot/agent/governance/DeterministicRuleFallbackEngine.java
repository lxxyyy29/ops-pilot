package com.opspilot.agent.governance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.orchestrator.RcaVerdictSynthesizer;
import com.opspilot.agent.orchestrator.RcaVerdictSynthesizer.DeterministicProjectDiagnosis;
import com.opspilot.agent.toolkit.EvidenceLedger;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.service.AuditLogService;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.StepType;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.spi.ProjectProbePort;
import com.opspilot.common.spi.ProjectProbePort.ContainerRuntimeInfo;
import com.opspilot.common.spi.ProjectProbePort.ProjectTopologyEvidence;
import com.opspilot.common.spi.ProjectProbePort.RootExceptionEvidence;
import com.opspilot.common.spi.ProjectProbePort.RuntimeMetricsEvidence;
import com.opspilot.common.spi.ProjectProbePort.SourceSnippetEvidence;
import com.opspilot.common.spi.TargetProbePort;
import com.opspilot.common.spi.TargetProbePort.AppErrorLog;
import com.opspilot.common.spi.TargetProbePort.MqConsumerLagInfo;
import com.opspilot.common.spi.TargetProbePort.PoolMetrics;
import com.opspilot.common.spi.TargetProbePort.RedisBigKeyInfo;
import com.opspilot.common.spi.TargetProbePort.SlowSqlInfo;
import com.opspilot.common.spi.TargetProbePort.ThreadPoolMetrics;
import com.opspilot.common.spi.TicketEventPublisher;
import com.opspilot.common.trace.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 确定性规则引擎降级兜底（对齐设计基线 §8.2 & 通用项目深度故障锁定 Spec）：
 * 当 LlmCircuitBreaker 处于 OPEN 态或未配置 LLM 密钥时，不拖垮工单主链路：
 * - 内置四域靶场：采集真实靶场指标写入 EvidenceLedger 产出《规则引擎降级初判报告》
 * - 通用外部接入项目（targetProjectId != null）：调用 ProjectProbePort 执行拓扑归约、容器退出码/OOM、
 *   4 语言根异常提取与脱敏源码窗口读取，产出带 [EV-x] 的结构化 RcaVerdict，由编排器落终态 DEGRADED_DONE。
 */
@Component
public class DeterministicRuleFallbackEngine {

    private static final Logger log = LoggerFactory.getLogger(DeterministicRuleFallbackEngine.class);

    private final TargetProbePort targetProbePort;
    private final ObjectMapper objectMapper;
    private final TicketEventPublisher eventPublisher;
    private final AuditLogService auditLogService;
    private final ProjectProbePort projectProbePort;
    private final RcaVerdictSynthesizer verdictSynthesizer;

    public DeterministicRuleFallbackEngine(
            TargetProbePort targetProbePort,
            ObjectMapper objectMapper,
            TicketEventPublisher eventPublisher,
            AuditLogService auditLogService) {
        this(targetProbePort, objectMapper, eventPublisher, auditLogService, null, new RcaVerdictSynthesizer(objectMapper));
    }

    @Autowired
    public DeterministicRuleFallbackEngine(
            TargetProbePort targetProbePort,
            ObjectMapper objectMapper,
            @Autowired(required = false) TicketEventPublisher eventPublisher,
            @Autowired(required = false) AuditLogService auditLogService,
            @Autowired(required = false) ProjectProbePort projectProbePort,
            @Autowired(required = false) RcaVerdictSynthesizer verdictSynthesizer) {
        this.targetProbePort = targetProbePort;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
        this.auditLogService = auditLogService;
        this.projectProbePort = projectProbePort;
        this.verdictSynthesizer = verdictSynthesizer != null ? verdictSynthesizer : new RcaVerdictSynthesizer(objectMapper);
    }

    public record FallbackReport(
            FaultDomain resolvedDomain,
            String rcaSummary,
            String evidenceSnapshotJson,
            int evidenceCount,
            String rcaVerdictJson
    ) {
        public FallbackReport(
                FaultDomain resolvedDomain,
                String rcaSummary,
                String evidenceSnapshotJson,
                int evidenceCount) {
            this(resolvedDomain, rcaSummary, evidenceSnapshotJson, evidenceCount, null);
        }
    }

    public FallbackReport diagnoseByRules(OpsTicket ticket, FaultDomain domain, String triggerReason) {
        if (ticket.getTargetProjectId() != null && projectProbePort != null) {
            TraceContext.bindProjectId(ticket.getTargetProjectId());
            try {
                return diagnoseExternalProjectByRules(ticket, domain, triggerReason);
            } finally {
                TraceContext.clearProjectId();
            }
        }
        return diagnoseSimulatorByRules(ticket, domain, triggerReason);
    }

    private FallbackReport diagnoseExternalProjectByRules(OpsTicket ticket, FaultDomain domain, String triggerReason) {
        long startMs = System.currentTimeMillis();
        Long projectId = ticket.getTargetProjectId();
        FaultDomain effectiveDomain = (domain != null && domain != FaultDomain.UNKNOWN) ? domain : FaultDomain.APP;
        EvidenceLedger ledger = new EvidenceLedger();

        // 1. 拓扑归约
        publishToolCall(ticket.getId(), "probeProjectTopology", Map.of("projectId", projectId));
        ProjectTopologyEvidence topology = projectProbePort.probeProjectTopology(projectId);
        EvidenceLedger.EvidenceEntry evTopo = ledger.record(
                "probeProjectTopology", toJson(Map.of("projectId", projectId)), topology);
        publishToolResult(ticket.getId(), "probeProjectTopology", evTopo.evidenceId(), topology);

        // 2. 容器运行态
        publishToolCall(ticket.getId(), "inspectProjectContainers", Map.of("projectId", projectId, "logTailLines", 15));
        List<ContainerRuntimeInfo> containers = projectProbePort.inspectProjectContainers(projectId, 15);
        EvidenceLedger.EvidenceEntry evContainer = ledger.record(
                "inspectProjectContainers", toJson(Map.of("projectId", projectId, "logTailLines", 15)), containers);
        publishToolResult(ticket.getId(), "inspectProjectContainers", evContainer.evidenceId(), containers);

        // 3. 多源日志 4 语言根异常提取
        publishToolCall(ticket.getId(), "extractProjectRootExceptions", Map.of("projectId", projectId, "maxBlocks", 6));
        List<RootExceptionEvidence> exceptions = projectProbePort.extractProjectRootExceptions(projectId, 6);
        EvidenceLedger.EvidenceEntry evEx = ledger.record(
                "extractProjectRootExceptions", toJson(Map.of("projectId", projectId, "maxBlocks", 6)), exceptions);
        publishToolResult(ticket.getId(), "extractProjectRootExceptions", evEx.evidenceId(), exceptions);

        // 4. 可选：探查健康/运行态指标（避免规则兜底忽略 HTTP 503 / 语义断言 / 指标证据）
        RuntimeMetricsEvidence metrics = null;
        String metricsEvId = null;
        try {
            RuntimeMetricsEvidence probed = projectProbePort.probeProjectRuntimeMetrics(projectId);
            if (probed != null && (probed.actuatorReachable()
                    || probed.metricsReachable()
                    || (probed.actuatorStatus() != null && !"NOT_CONFIGURED".equalsIgnoreCase(probed.actuatorStatus())))) {
                metrics = probed;
                EvidenceLedger.EvidenceEntry evMetrics = ledger.record(
                        "probeProjectRuntimeMetrics", toJson(Map.of("projectId", projectId)), metrics);
                metricsEvId = evMetrics.evidenceId();
                publishToolResult(ticket.getId(), "probeProjectRuntimeMetrics", metricsEvId, metrics);
            }
        } catch (Exception ex) {
            log.info("降级读取运行态指标跳过（不影响主结论）: projectId={}, err={}", projectId, ex.getMessage());
        }

        // 5. 若定位到具体业务代码文件，按需截取脱敏后的 ±25 行源码窗口
        SourceSnippetEvidence snippet = null;
        String snippetEvId = null;
        RootExceptionEvidence topWithFile = exceptions.stream()
                .filter(e -> e.sourceFile() != null && !e.sourceFile().isBlank())
                .findFirst().orElse(null);
        if (topWithFile != null) {
            try {
                Map<String, Object> snipArgs = new LinkedHashMap<>();
                snipArgs.put("projectId", projectId);
                snipArgs.put("relativePath", topWithFile.sourceFile());
                if (topWithFile.lineNumber() != null) {
                    snipArgs.put("focusLine", topWithFile.lineNumber());
                }
                snipArgs.put("radiusLines", 25);
                publishToolCall(ticket.getId(), "readProjectSourceOrConfig", snipArgs);
                snippet = projectProbePort.readProjectSourceOrConfig(
                        projectId, topWithFile.sourceFile(), topWithFile.lineNumber(), 25);
                EvidenceLedger.EvidenceEntry evSnip = ledger.record(
                        "readProjectSourceOrConfig", toJson(snipArgs), snippet);
                snippetEvId = evSnip.evidenceId();
                publishToolResult(ticket.getId(), "readProjectSourceOrConfig", snippetEvId, snippet);
            } catch (Exception ex) {
                log.info("降级读取源码窗口跳过（不影响主结论）: projectId={}, file={}, err={}",
                        projectId, topWithFile.sourceFile(), ex.getMessage());
            }
        }

        String effectiveReason = triggerReason != null && !triggerReason.isBlank()
                ? RcaVerdictSynthesizer.humanizeTriggerReason(triggerReason)
                : "未填 AI Key（去设置填，可选）";

        DeterministicProjectDiagnosis diag = verdictSynthesizer.buildDeterministicProjectVerdict(
                ticket.getServiceName(),
                topology, evTopo.evidenceId(),
                containers, evContainer.evidenceId(),
                exceptions, evEx.evidenceId(),
                snippet, snippetEvId,
                metrics, metricsEvId,
                effectiveReason
        );

        String evidenceJson = toJson(ledger.snapshot());
        long costMs = System.currentTimeMillis() - startMs;

        Map<String, Object> eventPayload = new LinkedHashMap<>();
        eventPayload.put("diagnosisMode", "RULE_DEGRADED");
        eventPayload.put("summary", diag.summaryText());
        eventPayload.put("evidenceCount", ledger.size());
        eventPayload.put("triggerReason", effectiveReason);
        eventPayload.put("verdict", diag.verdict());
        if (eventPublisher != null) {
            eventPublisher.publish(ticket.getId(), TicketEventType.RCA_REPORT, "RuleFallbackEngine", eventPayload);
        }

        if (auditLogService != null) {
            Map<String, Object> auditDetail = new LinkedHashMap<>();
            auditDetail.put("diagnosisMode", "RULE_DEGRADED");
            auditDetail.put("targetProjectId", projectId);
            auditDetail.put("triggerReason", effectiveReason);
            auditDetail.put("lockLevel", diag.verdict().lockLevel());
            auditDetail.put("confidence", diag.verdict().confidence());
            auditDetail.put("evidenceCount", ledger.size());
            auditLogService.record(
                    ticket.getId(),
                    TraceContext.getTraceId(),
                    "RuleFallbackEngine",
                    0,
                    StepType.CIRCUIT,
                    0,
                    0,
                    auditDetail,
                    costMs
            );
        }

        log.warn("通用项目规则引擎深度降级完成: ticketId={}, projectId={}, lockLevel={}, evidenceCount={}",
                ticket.getId(), projectId, diag.verdict().lockLevel(), ledger.size());

        return new FallbackReport(
                effectiveDomain,
                diag.summaryText(),
                evidenceJson,
                ledger.size(),
                diag.verdictJson()
        );
    }

    private FallbackReport diagnoseSimulatorByRules(OpsTicket ticket, FaultDomain domain, String triggerReason) {
        long startMs = System.currentTimeMillis();
        FaultDomain effectiveDomain = (domain != null && domain != FaultDomain.UNKNOWN) ? domain : FaultDomain.DB;
        EvidenceLedger ledger = new EvidenceLedger();

        StringBuilder report = new StringBuilder();
        report.append("【规则引擎降级初判报告（RULE_DEGRADED）】\n");
        report.append("- 降级触发原因：").append(RcaVerdictSynthesizer.humanizeTriggerReason(triggerReason)).append("\n");
        report.append("- 目标服务与故障域：").append(ticket.getServiceName()).append(" / ").append(effectiveDomain.name()).append("\n");

        switch (effectiveDomain) {
            case DB -> diagnoseDb(ledger, report);
            case APP -> diagnoseApp(ledger, report);
            case REDIS -> diagnoseRedis(ledger, report);
            case MQ -> diagnoseMq(ledger, report);
            default -> diagnoseDb(ledger, report);
        }

        String summary = report.toString();
        String evidenceJson = toJson(ledger.snapshot());
        long costMs = System.currentTimeMillis() - startMs;

        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("diagnosisMode", "RULE_DEGRADED");
        auditDetail.put("triggerReason", triggerReason);
        auditDetail.put("domain", effectiveDomain.name());
        auditDetail.put("evidenceCount", ledger.size());

        if (eventPublisher != null) {
            eventPublisher.publish(ticket.getId(), TicketEventType.RCA_REPORT, "RuleFallbackEngine", Map.of(
                    "diagnosisMode", "RULE_DEGRADED",
                    "summary", summary,
                    "evidenceCount", ledger.size(),
                    "triggerReason", triggerReason != null ? triggerReason : "CIRCUIT_OPEN"
            ));
        }
        if (auditLogService != null) {
            auditLogService.record(
                    ticket.getId(),
                    TraceContext.getTraceId(),
                    "RuleFallbackEngine",
                    0,
                    StepType.CIRCUIT,
                    0,
                    0,
                    auditDetail,
                    costMs
            );
        }

        log.warn("规则引擎降级初判完成: ticketId={}, domain={}, evidenceCount={}",
                ticket.getId(), effectiveDomain, ledger.size());
        return new FallbackReport(effectiveDomain, summary, evidenceJson, ledger.size(), null);
    }

    private void publishToolCall(Long ticketId, String toolName, Map<String, Object> args) {
        if (eventPublisher != null) {
            eventPublisher.publish(ticketId, TicketEventType.TOOL_CALL, "RuleFallbackEngine", Map.of(
                    "toolName", toolName,
                    "arguments", toJson(args)
            ));
        }
    }

    private void publishToolResult(Long ticketId, String toolName, String evidenceId, Object result) {
        if (eventPublisher != null) {
            eventPublisher.publish(ticketId, TicketEventType.TOOL_RESULT, "RuleFallbackEngine", Map.of(
                    "toolName", toolName,
                    "evidenceId", evidenceId,
                    "result", result != null ? result : Map.of()
            ));
        }
    }

    private void diagnoseDb(EvidenceLedger ledger, StringBuilder report) {
        PoolMetrics pool = targetProbePort.getHikariPoolMetrics();
        EvidenceLedger.EvidenceEntry evPool = ledger.record("getHikariPoolMetrics", "{}", pool);

        List<SlowSqlInfo> slowSqls = targetProbePort.queryActiveSlowSql(1);
        EvidenceLedger.EvidenceEntry evSql = ledger.record("queryActiveSlowSql", "{\"minDurationSec\":1}", slowSqls);

        boolean poolFull = pool.maxPoolSize() > 0 && pool.activeConnections() >= pool.maxPoolSize();
        report.append("- 【核心初判】：");
        if (poolFull && !slowSqls.isEmpty()) {
            report.append("命中规则 R-DB-01：靶场连接池已打满（")
                    .append(pool.activeConnections()).append("/").append(pool.maxPoolSize())
                    .append("，依据 [").append(evPool.evidenceId()).append("]），同时捕获 ")
                    .append(slowSqls.size()).append(" 条活跃慢 SQL（首条 processId=")
                    .append(slowSqls.get(0).processId()).append("，依据 [").append(evSql.evidenceId()).append("]）。\n");
            report.append("- 【建议动作】：建议值班 SRE 复核后通过 HITL 审批终止阻塞慢 SQL 或触发靶场 DB 恢复。");
        } else if (!slowSqls.isEmpty()) {
            report.append("命中规则 R-DB-02：发现 ").append(slowSqls.size())
                    .append(" 条慢 SQL（依据 [").append(evSql.evidenceId()).append("]），连接池水位 ")
                    .append(pool.activeConnections()).append("/").append(pool.maxPoolSize())
                    .append("（依据 [").append(evPool.evidenceId()).append("]）。");
        } else {
            report.append("DB 连接池水位 ").append(pool.activeConnections()).append("/").append(pool.maxPoolSize())
                    .append("（[").append(evPool.evidenceId()).append("]），当前未见活跃慢 SQL（[")
                    .append(evSql.evidenceId()).append("]），建议人工结合历史日志复查。");
        }
    }

    private void diagnoseApp(EvidenceLedger ledger, StringBuilder report) {
        ThreadPoolMetrics tp = targetProbePort.getJvmThreadPoolMetrics();
        EvidenceLedger.EvidenceEntry evTp = ledger.record("getJvmThreadPoolMetrics", "{}", tp);

        List<AppErrorLog> logs = targetProbePort.tailAppErrorLogs(null, 5);
        EvidenceLedger.EvidenceEntry evLog = ledger.record("tailAppErrorLogs", "{\"limit\":5}", logs);

        report.append("- 【核心初判】：");
        if (tp.queueSize() > 0 || tp.rejectedCount() > 0 || !logs.isEmpty()) {
            report.append("命中规则 R-APP-01：业务线程池队列积压=").append(tp.queueSize())
                    .append("/").append(tp.queueCapacity()).append("，累计拒绝=").append(tp.rejectedCount())
                    .append("（依据 [").append(evTp.evidenceId()).append("]），近期异常日志 ")
                    .append(logs.size()).append(" 条（依据 [").append(evLog.evidenceId()).append("]）。\n");
            report.append("- 【建议动作】：建议值班 SRE 通过 HITL 开启端点降级开关 `/api/simulator/order` 止血。");
        } else {
            report.append("线程池当前水位正常（[").append(evTp.evidenceId()).append("]），无最新异常日志（[")
                    .append(evLog.evidenceId()).append("]）。");
        }
    }

    private void diagnoseRedis(EvidenceLedger ledger, StringBuilder report) {
        List<RedisBigKeyInfo> bigKeys = targetProbePort.scanBigKeys("sim:biz:", 10);
        EvidenceLedger.EvidenceEntry evKey = ledger.record("scanBigKeys", "{\"prefix\":\"sim:biz:\"}", bigKeys);

        report.append("- 【核心初判】：");
        if (!bigKeys.isEmpty()) {
            RedisBigKeyInfo top = bigKeys.get(0);
            report.append("命中规则 R-REDIS-01：非阻塞 SCAN 检出 ").append(bigKeys.size())
                    .append(" 个靶场大 Key，最大 Key=").append(top.key())
                    .append("（size=").append(top.sizeBytes()).append(" bytes，依据 [").append(evKey.evidenceId()).append("]）。\n");
            report.append("- 【建议动作】：建议值班 SRE 通过 HITL 审批执行 `deleteOrExpireKey` 清理目标大 Key。");
        } else {
            report.append("未检出 sim:biz:* 大 Key（[").append(evKey.evidenceId()).append("]）。");
        }
    }

    private void diagnoseMq(EvidenceLedger ledger, StringBuilder report) {
        MqConsumerLagInfo lag = targetProbePort.getMqConsumerLag("SIM_ORDER_EVENT_TOPIC", "SIM_ORDER_CONSUMER_GROUP");
        EvidenceLedger.EvidenceEntry evLag = ledger.record("getMqConsumerLag", "{}", lag);

        report.append("- 【核心初判】：");
        if (lag.consumerPaused() || lag.consumerLag() > 0) {
            report.append("命中规则 R-MQ-01：消费组 ").append(lag.consumerGroup())
                    .append(" paused=").append(lag.consumerPaused())
                    .append("，积压量=").append(lag.consumerLag())
                    .append("，死信数=").append(lag.dlqCount())
                    .append("（依据 [").append(evLag.evidenceId()).append("]）。\n");
            report.append("- 【建议动作】：建议值班 SRE 通过 HITL 审批执行 `resumeOrResetConsumer` 恢复消费。");
        } else {
            report.append("MQ 消费组运行正常且积压为 0（[").append(evLag.evidenceId()).append("]）。");
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "[]";
        }
    }
}
