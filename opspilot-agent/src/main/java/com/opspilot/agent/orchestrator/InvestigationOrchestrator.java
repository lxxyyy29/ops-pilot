package com.opspilot.agent.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.governance.DeterministicRuleFallbackEngine;
import com.opspilot.agent.governance.DeterministicRuleFallbackEngine.FallbackReport;
import com.opspilot.agent.orchestrator.HybridTriageRouter.TriagePlan;
import com.opspilot.agent.runtime.AgentRuntime;
import com.opspilot.agent.runtime.AgentRuntime.AgentContext;
import com.opspilot.agent.runtime.AgentRuntime.AgentExecutionResult;
import com.opspilot.agent.runtime.AgentRuntime.AgentSpec;
import com.opspilot.agent.toolkit.EvidenceLedger;
import com.opspilot.agent.toolkit.ReadOnlyToolkitRegistry;
import com.opspilot.agent.toolkit.RemediationToolRegistry;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.service.AuditLogService;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.DiagnosisMode;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.enums.StepType;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.model.RcaVerdict;
import com.opspilot.common.spi.TicketEventPublisher;
import com.opspilot.common.trace.TraceContext;
import com.opspilot.gov.circuit.LlmCircuitBreaker;
import com.opspilot.rag.retrieval.HybridSearchService;
import com.opspilot.rag.retrieval.HybridSearchService.SearchHit;
import com.opspilot.rag.retrieval.HybridSearchService.SearchResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * OpsPilot 确定性多智能体 DAG 排障编排器（Phase 3 收官版 · 对齐设计基线 §4.2）：
 * - Stage 1：HybridTriageRouter（规则预筛 + LLM 语义兜底），产出单域或多域 TriagePlan
 * - Stage 2：
 *   - 单域告警：低延迟直达本域专家 Agent（含本域只读探针 + 高危修复工具，受双切面洋葱护栏保护）
 *   - 多域复合告警：在隔离线程池 investigationExecutor（TTL 透传 TraceContext）并发扇出各域只读专家，
 *     支持单域超时（默认 15s）与部分失败容错（Partial Success），汇总写入共享线程安全 EvidenceLedger
 * - Stage 3：混合 RAG 召回历史 SOP + RcaSynthesizerAgent 综合归因（受证据防线与 HITL 高危闸门双约束）
 */
@Service
public class InvestigationOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(InvestigationOrchestrator.class);
    private static final int DEFAULT_MAX_STEPS = 6;
    private static final int EXTERNAL_PROJECT_MAX_STEPS = 8;
    private static final int SPECIALIST_MAX_STEPS = 4;
    private static final int SYNTHESIZER_MAX_STEPS = 4;
    private static final int RAG_TOP_K = 3;

    private final TicketStateMachineService ticketService;
    private final AgentRuntime agentRuntime;
    private final ReadOnlyToolkitRegistry toolkitRegistry;
    private final RemediationToolRegistry remediationToolRegistry;
    private final HybridTriageRouter triageRouter;
    private final DeterministicRuleFallbackEngine ruleFallbackEngine;
    private final LlmCircuitBreaker circuitBreaker;
    private final TicketEventPublisher eventPublisher;
    private final HybridSearchService hybridSearchService;
    private final AuditLogService auditLogService;
    private final RcaVerdictSynthesizer verdictSynthesizer;
    private final Executor investigationExecutor;
    private final long perDomainTimeoutMs;
    private final String ownerNode;

    public InvestigationOrchestrator(
            TicketStateMachineService ticketService,
            AgentRuntime agentRuntime,
            ReadOnlyToolkitRegistry toolkitRegistry,
            RemediationToolRegistry remediationToolRegistry,
            HybridTriageRouter triageRouter,
            DeterministicRuleFallbackEngine ruleFallbackEngine,
            LlmCircuitBreaker circuitBreaker,
            TicketEventPublisher eventPublisher,
            HybridSearchService hybridSearchService,
            AuditLogService auditLogService,
            Executor investigationExecutor,
            long perDomainTimeoutMs) {
        this(ticketService, agentRuntime, toolkitRegistry, remediationToolRegistry, triageRouter,
                ruleFallbackEngine, circuitBreaker, eventPublisher, hybridSearchService, auditLogService,
                new RcaVerdictSynthesizer(new ObjectMapper()), investigationExecutor, perDomainTimeoutMs);
    }

    @Autowired
    public InvestigationOrchestrator(
            TicketStateMachineService ticketService,
            AgentRuntime agentRuntime,
            ReadOnlyToolkitRegistry toolkitRegistry,
            @Autowired(required = false) RemediationToolRegistry remediationToolRegistry,
            @Autowired(required = false) HybridTriageRouter triageRouter,
            @Autowired(required = false) DeterministicRuleFallbackEngine ruleFallbackEngine,
            @Autowired(required = false) LlmCircuitBreaker circuitBreaker,
            @Autowired(required = false) TicketEventPublisher eventPublisher,
            @Autowired(required = false) HybridSearchService hybridSearchService,
            @Autowired(required = false) AuditLogService auditLogService,
            @Autowired(required = false) RcaVerdictSynthesizer verdictSynthesizer,
            @Qualifier("investigationExecutor") Executor investigationExecutor,
            @Value("${opspilot.dag.domain-timeout-ms:15000}") long perDomainTimeoutMs) {
        this.ticketService = ticketService;
        this.agentRuntime = agentRuntime;
        this.toolkitRegistry = toolkitRegistry;
        this.remediationToolRegistry = remediationToolRegistry;
        this.triageRouter = triageRouter != null ? triageRouter : new HybridTriageRouter(null);
        this.ruleFallbackEngine = ruleFallbackEngine;
        this.circuitBreaker = circuitBreaker;
        this.eventPublisher = eventPublisher;
        this.hybridSearchService = hybridSearchService;
        this.auditLogService = auditLogService;
        this.verdictSynthesizer = verdictSynthesizer != null
                ? verdictSynthesizer
                : new RcaVerdictSynthesizer(new ObjectMapper());
        this.investigationExecutor = investigationExecutor;
        this.perDomainTimeoutMs = Math.max(500L, perDomainTimeoutMs);
        this.ownerNode = resolveOwnerNode();
    }

    /**
     * 异步提交至控制面隔离线程池（挂载了 TraceTaskDecorator 自动透传 MDC）
     */
    public void investigateAsync(Long ticketId) {
        investigationExecutor.execute(() -> investigateSync(ticketId));
    }

    /**
     * 同步执行完整排障闭环，返回最新工单快照
     */
    public OpsTicket investigateSync(Long ticketId) {
        OpsTicket ticket = ticketService.getById(ticketId);
        TraceContext.bindTicket(ticket.getId(), ticket.getTicketNo());

        try {
            // 1. CAS 抢占：PENDING -> INVESTIGATING
            ticket = ticketService.transition(
                    ticketId,
                    TicketStatus.PENDING,
                    TicketStatus.INVESTIGATING,
                    TransitionPatch.investigating(ownerNode)
            );

            // 2. 分支判定：通用外部接入项目（targetProjectId != null）vs 内置四域靶场
            if (ticket.getTargetProjectId() != null) {
                return investigateExternalProject(ticket);
            }

            // 3. 内置四域靶场 Stage 1：混合分诊路由
            TriagePlan plan = triageRouter.route(ticket);
            if (eventPublisher != null) {
                eventPublisher.publish(ticketId, TicketEventType.THOUGHT, "HybridTriageRouter", Map.of(
                        "routeSource", plan.routeSource(),
                        "targetDomains", plan.targetDomains().stream().map(Enum::name).toList(),
                        "multiDomainDag", plan.isMultiDomain(),
                        "hypothesis", plan.initialHypothesis()
                ));
            }

            // 4. 分发执行：单域直通 vs 多域并发取证 DAG
            AgentExecutionResult result;
            FaultDomain finalDomain = plan.primaryDomain();

            if (plan.isMultiDomain()) {
                result = runMultiDomainDag(ticket, plan);
            } else {
                result = runSingleDomainFastPath(ticket, finalDomain);
            }

            // 5. 若 HITL 高危闸门拦截挂起，工单跃迁至 PENDING_APPROVAL（保留 active_fingerprint 防止风暴重复建单）
            if (result.suspendedForHitl()) {
                return ticketService.transition(
                        ticketId,
                        TicketStatus.INVESTIGATING,
                        TicketStatus.PENDING_APPROVAL,
                        TransitionPatch.pendingApproval(finalDomain, result.finalReport(),
                                result.evidenceSnapshotJson(), "HITL 高危修复等待人工审批 actionId=" + result.hitlActionId())
                );
            }

            // 6. CAS 落终态 RESOLVED（同步置 active_fingerprint=NULL 并释放 SSE）
            return ticketService.transition(
                    ticketId,
                    TicketStatus.INVESTIGATING,
                    TicketStatus.RESOLVED,
                    TransitionPatch.resolved(finalDomain, result.finalReport(), result.evidenceSnapshotJson())
            );
        } catch (Exception ex) {
            // 若命中 LLM 熔断（OPEN）、限流降级或未配置 API Key 且规则兜底引擎已装配 -> 优雅降级产出 DEGRADED_DONE
            if (ruleFallbackEngine != null && shouldTriggerRuleDegradation(ex)) {
                FaultDomain fallbackDomain = ticket.getTargetProjectId() != null
                        ? parseDomainOrDefault(ticket.getFaultDomain(), FaultDomain.APP)
                        : triageRouter.route(ticket).primaryDomain();
                FallbackReport degraded = ruleFallbackEngine.diagnoseByRules(ticket, fallbackDomain, ex.getMessage());
                return ticketService.transition(
                        ticketId,
                        TicketStatus.INVESTIGATING,
                        TicketStatus.DEGRADED_DONE,
                        TransitionPatch.degradedDone(
                                degraded.resolvedDomain(),
                                degraded.rcaSummary(),
                                degraded.rcaVerdictJson(),
                                degraded.evidenceSnapshotJson(),
                                "LLM 熔断或未配置密钥，触发确定性规则引擎深度降级锁定"
                        )
                );
            }

            log.error("智能排障执行异常: ticketId={}, err={}", ticketId, ex.getMessage(), ex);
            if (eventPublisher != null) {
                eventPublisher.publish(ticketId, TicketEventType.ERROR, "Orchestrator", Map.of(
                        "error", ex.getClass().getSimpleName(),
                        "message", ex.getMessage() != null ? ex.getMessage() : "unknown error"
                ));
            }
            try {
                return ticketService.transition(
                        ticketId,
                        TicketStatus.INVESTIGATING,
                        TicketStatus.FAILED,
                        new TransitionPatch(null, null, "排障异常中止: " + ex.getMessage(), null, null, null, "排障异常")
                );
            } catch (Exception transitionEx) {
                log.warn("异常回落 FAILED 跳过（可能尚未进入 INVESTIGATING）: {}", transitionEx.getMessage());
                return ticketService.getById(ticketId);
            }
        }
    }

    // ==================== 通用外部项目深度故障锁定通道 ====================

    private OpsTicket investigateExternalProject(OpsTicket ticket) {
        Long projectId = ticket.getTargetProjectId();
        FaultDomain targetDomain = parseDomainOrDefault(ticket.getFaultDomain(), FaultDomain.UNKNOWN);
        List<ToolDefinition> projectTools = new ArrayList<>(toolkitRegistry.projectTools());
        if (remediationToolRegistry != null) {
            projectTools.addAll(remediationToolRegistry.projectHighRiskTools());
        }

        if (eventPublisher != null) {
            eventPublisher.publish(ticket.getId(), TicketEventType.THOUGHT, "ProjectFaultLocalizer", Map.of(
                    "thought", "识别为通用外部接入项目（projectId=" + projectId + "），启动「拓扑归约 → 容器运行态 → 4 语言根异常 → 脱敏源码/配置窗口」深度下钻锁定流程。",
                    "targetProjectId", projectId,
                    "tools", projectTools.stream().map(ToolDefinition::name).toList()
            ));
        }

        List<SearchHit> ragHits = recallSopFromRag(ticket, FaultDomain.UNKNOWN, "ProjectFaultLocalizer");
        String ragEmbeddingMode = lastRagEmbeddingMode.get();
        EvidenceLedger ledger = new EvidenceLedger();

        AgentSpec spec = new AgentSpec(
                "ProjectFaultLocalizer",
                buildExternalProjectSystemPrompt(),
                EXTERNAL_PROJECT_MAX_STEPS,
                FaultDomain.UNKNOWN
        );

        AgentContext context = new AgentContext(
                ticket.getId(),
                ticket.getTicketNo(),
                TraceContext.getTraceId(),
                FaultDomain.UNKNOWN,
                parseSeverity(ticket.getSeverity()),
                buildExternalProjectUserPrompt(ticket, projectId, ragHits, ragEmbeddingMode),
                ledger
        );

        log.info("启动通用外部项目深度故障锁定: ticketId={}, ticketNo={}, projectId={}, tools={}",
                ticket.getId(), ticket.getTicketNo(), projectId,
                projectTools.stream().map(ToolDefinition::name).toList());

        AgentExecutionResult result;
        TraceContext.bindProjectId(projectId);
        try {
            result = agentRuntime.run(spec, context, projectTools);
        } finally {
            TraceContext.clearProjectId();
            lastRagEmbeddingMode.remove();
        }
        RcaVerdict verdict = verdictSynthesizer.extractOrSynthesize(result.finalReport(), ledger, ticket);
        if (result.suspendedForHitl() && verdict != null
                && RemediationToolRegistry.TOOL_PROJECT_REMEDIATION_WEBHOOK.equals(result.hitlToolName())) {
            verdict = new RcaVerdict(
                    verdict.lockLevel(),
                    verdict.confidence(),
                    verdict.primaryRootCause(),
                    verdict.cascadingImpacts(),
                    verdict.codeOrConfigLocation(),
                    new RcaVerdict.RecommendedAction(
                            RcaVerdict.ACTION_HITL_REMOTE_WEBHOOK,
                            "已生成白名单远端自愈 Webhook 提案（actionId=" + result.hitlActionId() + "），等待人工确认后执行并自动复查健康。"
                    )
            );
        }
        String verdictJson = verdictSynthesizer.toJson(verdict);
        String cleanSummary = verdictSynthesizer.stripVerdictJsonBlock(result.finalReport());

        if (eventPublisher != null && verdict != null) {
            Map<String, Object> verdictEvent = new LinkedHashMap<>();
            verdictEvent.put("thought", "已完成结构化故障锁定结论校验（lockLevel=" + verdict.lockLevel()
                    + ", confidence=" + verdict.confidence() + "）");
            verdictEvent.put("verdict", verdict);
            eventPublisher.publish(ticket.getId(), TicketEventType.THOUGHT, "RcaVerdictValidator", verdictEvent);
        }

        if (result.suspendedForHitl()) {
            return ticketService.transition(
                    ticket.getId(),
                    TicketStatus.INVESTIGATING,
                    TicketStatus.PENDING_APPROVAL,
                    TransitionPatch.pendingApproval(
                            targetDomain,
                            cleanSummary,
                            verdictJson,
                            result.evidenceSnapshotJson(),
                            "HITL 高危修复等待人工审批 actionId=" + result.hitlActionId()
                    )
            );
        }

        return ticketService.transition(
                ticket.getId(),
                TicketStatus.INVESTIGATING,
                TicketStatus.RESOLVED,
                TransitionPatch.resolved(targetDomain, cleanSummary, verdictJson, result.evidenceSnapshotJson())
        );
    }

    private final ThreadLocal<String> lastRagEmbeddingMode = new ThreadLocal<>();

    private String buildExternalProjectSystemPrompt() {
        return """
                你是 OpsPilot 企业级通用项目深度故障锁定专家（ProjectFaultLocalizer）。
                你的任务是对接入的真实外部项目（Java / Python / Node / Go / PHP / Docker Compose）逐层下钻并精准锁定故障根因，严禁只给泛泛排障思路。
                严格遵守以下铁律：
                1. 必须先调用系统提供的通用只读深度探针采集真实证据（传入工单中的 projectId）：
                   - 第一步优先调用 `probeProjectTopology` 获取拓扑状态与「一级根因候选 / 连带受影响」归约结果；
                   - 第二步调用 `inspectProjectContainers` 核查白名单 Docker 容器的 ExitCode / OOMKilled / 尾部日志；只能将拓扑根因候选节点通过 `containerNamesByNodeId` 绑定的容器作为根因容器证据，严禁把未参与拓扑的长期 Exited 容器当作根因；ExitCode=137 仅在 OOMKilled=true 时才可判定为 OOM，否则只表述为 SIGKILL/人工停止待确认；
                   - 第三步调用 `extractProjectRootExceptions` 提取去噪后的 5 语言底层根异常与业务代码 文件:行号；
                   - 第四步按需调用 `probeProjectRuntimeMetrics` 获取健康检查摘要、组件级状态与指标；若提取到具体业务代码或配置文件与行号且项目有关联源码，进一步调用 `readProjectSourceOrConfig`（radiusLines=25）获取脱敏上下文；需要时可查 `inspectProjectRecentGitChanges`。
                2. 特殊健康检查语义识别：
                   - 若拓扑或 `probeProjectRuntimeMetrics` 返回 `DEPENDENCY_TIMEOUT` 或提示「服务进程在线但健康检查超时、根路径 / 可达」，说明**应用进程存活**，切勿误判为"服务不可达"；必须结合日志/根异常定位是哪个下游依赖（如 Redis / DB / 上游支付网关）DNS 或连接超时阻塞了 `/health`。
                   - 若健康检查 HTTP 200 但语义断言触发异常（含 `[语义断言覆写]` 或 `worker_heartbeat_age_seconds` 陈旧、`queue_depth` 积压、`batch.last_success_age_seconds` 超龄），即使原 JSON 内 `status=ok`、`up=1`、`consumer=UP` 也属靶机硬编码盲区，**绝非探针判定冲突**；必须直接判定为异步 worker/批处理静默停滞（`RESOURCE` 或 `EXTERNAL_DEP`，置信度 `MEDIUM`/`HIGH`），明确点出 `queue` 与/或 `batch` 子系统，不得误判为 `INCONCLUSIVE` 探针口径冲突。
                3. 多故障/级联（cascade）主次排序规则：
                   - 当同时存在 >=2 个 DOWN/DEGRADED 子系统或多种活跃故障时，禁止只写"无单一根因"或笼统混列历史与当前异常；
                   - 必须结合 `multi_fault_ranking` 并按「严重度（DOWN > DEGRADED）→ 依赖影响面（基础存储/缓存依赖如 redis/db > 异步队列/批处理/核心服务如 queue/batch/api > 外部/边缘/资源如 upstream/ws/tls）→ 证据新鲜度（最新时间戳优先，历史过期异常显式剔除）」排出 **主因 #1 / 次因 #2 / 次因 #3**，在 `primaryRootCause.summary` 写明主次与联动关系，并在 `cascadingImpacts` 中按顺序列出受连带或独立的故障。
                4. 每次工具返回都会登记真实证据编号（EV-1、EV-2...），你在最终结论与 JSON 的 `evidenceIds` 中必须严格引用真实存在的 [EV-x]，严禁伪造编号。
                5. 严禁建议自动修改源码或自动改盘；代码/配置问题只输出精确文件、行号与修改建议，绝不调用修复工具。
                6. 若已拿到明确证据证明一级根因是可自愈的离线容器或依赖容器（包括 `DEPENDENCY_TIMEOUT` 或根异常日志点名某下游容器不可达/拒绝连接）：
                   - 先核查 `probeProjectTopology` 返回的 `remediationWebhooks` 白名单摘要（每项含 `id`/`name`/`targetNodeId`/`method`）；若存在与根因对象/依赖容器匹配的预登记 Webhook（例如名称或 `id` 对应 `redis`、`worker`、`app`），**必须**直接发起 `invokeProjectRemediationWebhook(projectId=<工单 projectId>, webhookId=<匹配的 id>)` 提案（HITL 闸门会自动拦截挂起等待人工审批，绝不会绕过审批直接执行）；
                   - 否则若存在绑定的本机白名单容器且已确认离线，可发起 `startOrRestartProjectContainer` 提案。
                7. 收集足够证据后，先输出简洁的中文《故障锁定分析报告》，然后在报告末尾附上**严格符合以下结构的 ```json 代码块**（用于前端「故障锁定结论卡」直接渲染）：
                ```json
                {
                  "lockLevel": "INFRA_CONTAINER | CONFIG | CODE_LINE | RESOURCE | EXTERNAL_DEP | INCONCLUSIVE",
                  "confidence": "HIGH | MEDIUM | LOW",
                  "primaryRootCause": {
                    "target": "一级根因对象（如容器名:端口 或 文件:行号 或 配置键）",
                    "summary": "一句话明确根因结论，必须显式引用 [EV-x]",
                    "evidenceIds": ["EV-1", "EV-2"]
                  },
                  "cascadingImpacts": ["被上游拖垮的连带受影响节点描述（无则空数组）"],
                  "codeOrConfigLocation": {
                    "language": "JAVA | PYTHON | NODE | GO | PHP | CONFIG",
                    "file": "相对项目根路径（无则 null）",
                    "line": 42,
                    "snippet": "脱敏后的关键代码或配置上下文（无则 null）"
                  },
                  "recommendedAction": {
                    "type": "HITL_CONTAINER_START | HITL_REMOTE_WEBHOOK | CODE_FIX | CONFIG_FIX | MANUAL_CHECK",
                    "summary": "最小可执行处置建议"
                  }
                }
                ```
                """;
    }

    private String buildExternalProjectUserPrompt(OpsTicket ticket, Long projectId, List<SearchHit> ragHits, String embeddingMode) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                收到一条通用接入项目的故障锁定工单，请你立即使用项目深度探针取证并锁定一级根因：
                - 工单编号：%s
                - 接入项目档案 ID（调用工具时必填 projectId）：%d
                - 目标项目名称：%s
                - 告警级别：%s
                - 告警指纹：%s
                - 聚合告警次数：%d
                - 触发上下文与原始报文：%s
                """.formatted(
                ticket.getTicketNo(),
                projectId,
                ticket.getServiceName(),
                ticket.getSeverity(),
                ticket.getAlertFingerprint(),
                ticket.getAlertCount(),
                ticket.getAlertPayload()
        ));
        appendRagHits(sb, ragHits, embeddingMode);
        return sb.toString();
    }

    // ==================== 单域快速通道 ====================

    private AgentExecutionResult runSingleDomainFastPath(OpsTicket ticket, FaultDomain targetDomain) {
        List<ToolDefinition> allowedTools = new ArrayList<>(toolkitRegistry.toolsForDomain(targetDomain));
        if (remediationToolRegistry != null) {
            allowedTools.addAll(remediationToolRegistry.highRiskToolsForDomain(targetDomain));
        }

        String agentName = targetDomain == FaultDomain.UNKNOWN
                ? "General-Investigator"
                : targetDomain.name() + "-Investigator";

        List<SearchHit> ragHits = recallSopFromRag(ticket, targetDomain, agentName);

        AgentSpec spec = new AgentSpec(
                agentName,
                buildSystemPrompt(targetDomain),
                DEFAULT_MAX_STEPS,
                targetDomain
        );

        AgentContext context = new AgentContext(
                ticket.getId(),
                ticket.getTicketNo(),
                TraceContext.getTraceId(),
                targetDomain,
                parseSeverity(ticket.getSeverity()),
                buildUserPrompt(ticket, targetDomain, ragHits),
                new EvidenceLedger()
        );

        log.info("启动单域排障通道: ticketId={}, ticketNo={}, domain={}, ragHits={}, tools={}",
                ticket.getId(), ticket.getTicketNo(), targetDomain, ragHits.size(),
                allowedTools.stream().map(ToolDefinition::name).toList());

        return agentRuntime.run(spec, context, allowedTools);
    }

    // ==================== 多智能体并发取证 DAG（Stage 2 并行 + 部分失败容错 + Stage 3 综合归因） ====================

    private record DomainInvestigationOutcome(
            FaultDomain domain,
            String agentName,
            boolean success,
            String findings,
            String errorMessage,
            int promptTokens,
            int completionTokens
    ) {
    }

    private AgentExecutionResult runMultiDomainDag(OpsTicket ticket, TriagePlan plan) {
        List<FaultDomain> domains = plan.targetDomains();
        EvidenceLedger sharedLedger = new EvidenceLedger();
        String traceId = TraceContext.getTraceId();

        log.info("启动多智能体并发取证 DAG: ticketId={}, ticketNo={}, domains={}, perDomainTimeoutMs={}",
                ticket.getId(), ticket.getTicketNo(), domains, perDomainTimeoutMs);

        // Stage 2：隔离线程池并发扇出，各专家上下文物理隔离、仅见本域只读探针、共享线程安全 EvidenceLedger
        List<CompletableFuture<DomainInvestigationOutcome>> futures = new ArrayList<>(domains.size());
        for (FaultDomain domain : domains) {
            CompletableFuture<DomainInvestigationOutcome> future = CompletableFuture
                    .supplyAsync(() -> executeDomainSpecialist(ticket, domain, traceId, sharedLedger), investigationExecutor)
                    .orTimeout(perDomainTimeoutMs, TimeUnit.MILLISECONDS)
                    .exceptionally(ex -> {
                        Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                        String errMsg = cause.getClass().getSimpleName() + ": "
                                + (cause.getMessage() != null ? cause.getMessage() : "domain investigation timeout/error");
                        log.warn("多域并发取证部分失败容错触发: ticketId={}, domain={}, err={}",
                                ticket.getId(), domain, errMsg);
                        if (eventPublisher != null) {
                            eventPublisher.publish(ticket.getId(), TicketEventType.ERROR, domain.name() + "-Investigator", Map.of(
                                    "domain", domain.name(),
                                    "partialFailure", true,
                                    "message", errMsg
                            ));
                        }
                        return new DomainInvestigationOutcome(
                                domain, domain.name() + "-Investigator", false, null, errMsg, 0, 0);
                    });
            futures.add(future);
        }

        // 汇聚所有并行分支（单域超时已由 orTimeout 兜底，不会永久阻塞）
        List<DomainInvestigationOutcome> outcomes = futures.stream()
                .map(CompletableFuture::join)
                .toList();

        long successCount = outcomes.stream().filter(DomainInvestigationOutcome::success).count();
        if (successCount == 0) {
            throw new IllegalStateException("多域并发取证全部失败，无法产出归因报告");
        }

        int specialistPromptTokens = outcomes.stream().mapToInt(DomainInvestigationOutcome::promptTokens).sum();
        int specialistCompletionTokens = outcomes.stream().mapToInt(DomainInvestigationOutcome::completionTokens).sum();

        // Stage 3：检索 PG 混合 RAG SOP + RcaSynthesizerAgent 跨证据台账综合归因
        List<SearchHit> ragHits = recallSopFromRag(ticket, FaultDomain.UNKNOWN, "RcaSynthesizerAgent");
        List<ToolDefinition> synthesizerTools = new ArrayList<>();
        if (remediationToolRegistry != null) {
            for (FaultDomain d : domains) {
                synthesizerTools.addAll(remediationToolRegistry.highRiskToolsForDomain(d));
            }
        }

        AgentSpec synthSpec = new AgentSpec(
                "RcaSynthesizerAgent",
                buildSynthesizerSystemPrompt(domains),
                SYNTHESIZER_MAX_STEPS,
                FaultDomain.UNKNOWN
        );
        AgentContext synthContext = new AgentContext(
                ticket.getId(),
                ticket.getTicketNo(),
                traceId,
                FaultDomain.UNKNOWN,
                parseSeverity(ticket.getSeverity()),
                buildSynthesizerUserPrompt(ticket, outcomes, sharedLedger, ragHits),
                sharedLedger
        );

        AgentExecutionResult synthResult = agentRuntime.run(synthSpec, synthContext, synthesizerTools);
        return new AgentExecutionResult(
                synthResult.success(),
                synthResult.finalReport(),
                synthResult.stepsExecuted() + outcomes.size(),
                specialistPromptTokens + synthResult.totalPromptTokens(),
                specialistCompletionTokens + synthResult.totalCompletionTokens(),
                synthResult.evidenceSnapshotJson(),
                synthResult.errorMessage(),
                synthResult.suspendedForHitl(),
                synthResult.hitlActionId(),
                synthResult.hitlToolName()
        );
    }

    private DomainInvestigationOutcome executeDomainSpecialist(
            OpsTicket ticket,
            FaultDomain domain,
            String traceId,
            EvidenceLedger sharedLedger) {
        String agentName = domain.name() + "-Investigator";
        // 多域取证阶段仅开放本域只读探针（不给高危修复工具，修复决策统一收口至 Stage 3 RcaSynthesizerAgent）
        List<ToolDefinition> readOnlyTools = toolkitRegistry.toolsForDomain(domain);
        AgentSpec spec = new AgentSpec(
                agentName,
                buildSpecialistSystemPrompt(domain),
                SPECIALIST_MAX_STEPS,
                domain
        );
        AgentContext context = new AgentContext(
                ticket.getId(),
                ticket.getTicketNo(),
                traceId,
                domain,
                parseSeverity(ticket.getSeverity()),
                buildUserPrompt(ticket, domain, List.of()),
                sharedLedger
        );

        AgentExecutionResult res = agentRuntime.run(spec, context, readOnlyTools);
        return new DomainInvestigationOutcome(
                domain,
                agentName,
                res.success(),
                res.finalReport(),
                res.errorMessage(),
                res.totalPromptTokens(),
                res.totalCompletionTokens()
        );
    }

    private List<SearchHit> recallSopFromRag(OpsTicket ticket, FaultDomain domain, String agentName) {
        if (hybridSearchService == null) {
            return List.of();
        }
        long startMs = System.currentTimeMillis();
        try {
            String query = buildRagQuery(ticket, domain);
            SearchResponse response = hybridSearchService.hybridSearch(query, domain, RAG_TOP_K);
            long costMs = System.currentTimeMillis() - startMs;
            String embeddingMode = response != null ? response.embeddingMode() : null;
            boolean degradedEmbedding = isLocalPlaceholderEmbedding(embeddingMode);
            lastRagEmbeddingMode.set(embeddingMode);
            List<SearchHit> rawHits = response != null && response.hits() != null ? response.hits() : List.of();
            // 占位 Embedding（未配置真实 Key）对外部项目易误召回（如 SOP-RAGENT-*）；
            // 仅保留同时具备全文关键词命中的候选，并显式标注低可信降级语义。
            List<SearchHit> hits = (degradedEmbedding && ticket.getTargetProjectId() != null)
                    ? rawHits.stream().filter(h -> h.ftsRank() != null).toList()
                    : rawHits;

            if (!hits.isEmpty()) {
                List<Map<String, Object>> hitSummaries = hits.stream().map(h -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("docTitle", h.docTitle());
                    item.put("faultDomain", h.faultDomain());
                    item.put("headingPath", h.headingPath());
                    item.put("rrfScore", h.rrfScore());
                    item.put("vectorRank", h.vectorRank());
                    item.put("ftsRank", h.ftsRank());
                    return item;
                }).toList();

                Map<String, Object> ragMeta = new LinkedHashMap<>();
                ragMeta.put("query", query);
                ragMeta.put("hitCount", hits.size());
                ragMeta.put("hits", hitSummaries);
                if (embeddingMode != null) {
                    ragMeta.put("embeddingMode", embeddingMode);
                }
                ragMeta.put("degradedEmbedding", degradedEmbedding);
                if (degradedEmbedding) {
                    ragMeta.put("note", "当前使用本地占位确定性向量（未配置真实 OPSPILOT_EMBEDDING_API_KEY），命中结果可能存在误召回，仅供参考");
                }

                if (eventPublisher != null) {
                    eventPublisher.publish(ticket.getId(), TicketEventType.RAG_HIT, agentName, ragMeta);
                }
                if (auditLogService != null) {
                    auditLogService.record(
                            ticket.getId(),
                            TraceContext.getTraceId(),
                            agentName,
                            0,
                            StepType.RAG,
                            0,
                            0,
                            ragMeta,
                            costMs
                    );
                }
            }
            return hits;
        } catch (Exception ex) {
            log.warn("RAG 历史 SOP 召回失败（自动降级跳过，不阻断排障主链）: ticketId={}, err={}",
                    ticket.getId(), ex.getMessage());
            return List.of();
        }
    }

    private String buildRagQuery(OpsTicket ticket, FaultDomain domain) {
        StringBuilder sb = new StringBuilder();
        if (domain != null && domain != FaultDomain.UNKNOWN) {
            sb.append(domain.name()).append(' ');
        }
        if (ticket.getServiceName() != null) {
            sb.append(ticket.getServiceName()).append(' ');
        }
        if (ticket.getAlertFingerprint() != null) {
            sb.append(ticket.getAlertFingerprint()).append(' ');
        }
        if (ticket.getAlertPayload() != null) {
            String payload = ticket.getAlertPayload();
            sb.append(payload.length() > 300 ? payload.substring(0, 300) : payload);
        }
        return sb.toString().trim();
    }

    private String buildSystemPrompt(FaultDomain domain) {
        return InvestigationPrompts.domainInvestigator(domain);
    }

    private String buildSpecialistSystemPrompt(FaultDomain domain) {
        return InvestigationPrompts.domainSpecialist(domain);
    }

    private String buildSynthesizerSystemPrompt(List<FaultDomain> domains) {
        return InvestigationPrompts.synthesizer(domains);
    }

    private String buildUserPrompt(OpsTicket ticket, FaultDomain domain, List<SearchHit> ragHits) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                收到一条待排障生产告警工单，请你立即使用只读工具取证并定位根因：
                - 工单编号：%s
                - 告警服务：%s
                - 告警级别：%s
                - 初步故障域：%s
                - 告警指纹：%s
                - 聚合告警次数：%d
                - 原始告警报文：%s
                """.formatted(
                ticket.getTicketNo(),
                ticket.getServiceName(),
                ticket.getSeverity(),
                domain.name(),
                ticket.getAlertFingerprint(),
                ticket.getAlertCount(),
                ticket.getAlertPayload()
        ));

        appendRagHits(sb, ragHits, lastRagEmbeddingMode.get());
        return sb.toString();
    }

    private String buildSynthesizerUserPrompt(
            OpsTicket ticket,
            List<DomainInvestigationOutcome> outcomes,
            EvidenceLedger sharedLedger,
            List<SearchHit> ragHits) {
        StringBuilder sb = new StringBuilder();
        sb.append("""
                请基于以下多领域并发专家取证结果与共享证据台账，输出最终跨领域《多域联合根因分析报告》：
                - 工单编号：%s
                - 告警服务：%s
                - 告警级别：%s
                - 原始告警报文：%s
                - 共享证据台账可用编号：%s

                【各领域专家并发取证汇报】
                """.formatted(
                ticket.getTicketNo(),
                ticket.getServiceName(),
                ticket.getSeverity(),
                ticket.getAlertPayload(),
                sharedLedger.allIds()
        ));

        for (DomainInvestigationOutcome out : outcomes) {
            if (out.success()) {
                sb.append("- [").append(out.agentName()).append(" · 成功]：")
                        .append(out.findings()).append("\n");
            } else {
                sb.append("- [").append(out.agentName()).append(" · 部分失败/降级]：")
                        .append(out.errorMessage()).append("\n");
            }
        }

        appendRagHits(sb, ragHits, lastRagEmbeddingMode.get());
        return sb.toString();
    }

    private static boolean isLocalPlaceholderEmbedding(String embeddingMode) {
        return embeddingMode != null && embeddingMode.startsWith("LOCAL_DETERMINISTIC");
    }

    private static void appendRagHits(StringBuilder sb, List<SearchHit> ragHits, String embeddingMode) {
        if (ragHits != null && !ragHits.isEmpty()) {
            boolean degraded = isLocalPlaceholderEmbedding(embeddingMode);
            if (degraded) {
                sb.append("\n【历史 SOP 参考（降级提示：当前未配置真实 Embedding API Key，使用 ")
                        .append(embeddingMode)
                        .append(" 占位向量，向量相似度低可信，仅供参考；若与现场项目/语言/症状不符请直接忽略）】\n");
            } else {
                sb.append("\n【历史 SOP 参考（PostgreSQL 混合检索 Top ").append(ragHits.size()).append("，仅供参考排查路径）】\n");
            }
            for (int i = 0; i < ragHits.size(); i++) {
                SearchHit hit = ragHits.get(i);
                String matchTag = degraded
                        ? (hit.ftsRank() != null ? " | 关键词+占位向量" : " | 占位向量-低可信")
                        : "";
                sb.append(i + 1).append(". 《").append(hit.docTitle()).append("》[")
                        .append(hit.faultDomain()).append(" | RRF=").append(hit.rrfScore()).append(matchTag).append("] ")
                        .append(hit.headingPath()).append("\n")
                        .append("   摘要：").append(hit.content()).append("\n");
            }
        }
    }

    private boolean shouldTriggerRuleDegradation(Throwable ex) {
        if (circuitBreaker != null && circuitBreaker.isOpen()) {
            return true;
        }
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof BizException biz) {
                ErrorCode code = biz.getErrorCode();
                if (code == ErrorCode.LLM_CIRCUIT_OPEN
                        || code == ErrorCode.LLM_RATE_LIMITED
                        || code == ErrorCode.LLM_CALL_FAILED) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static FaultDomain parseDomainOrDefault(String raw, FaultDomain fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return FaultDomain.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    private static Severity parseSeverity(String raw) {
        if (raw == null || raw.isBlank()) {
            return Severity.P1;
        }
        try {
            return Severity.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return Severity.P1;
        }
    }

    private static String resolveOwnerNode() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
            return "opspilot-local";
        }
    }
}
