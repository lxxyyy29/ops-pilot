package com.opspilot.agent.orchestrator;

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
    private final Executor investigationExecutor;
    private final long perDomainTimeoutMs;
    private final String ownerNode;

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

            // 2. Stage 1：混合分诊路由
            TriagePlan plan = triageRouter.route(ticket);
            if (eventPublisher != null) {
                eventPublisher.publish(ticketId, TicketEventType.THOUGHT, "HybridTriageRouter", Map.of(
                        "routeSource", plan.routeSource(),
                        "targetDomains", plan.targetDomains().stream().map(Enum::name).toList(),
                        "multiDomainDag", plan.isMultiDomain(),
                        "hypothesis", plan.initialHypothesis()
                ));
            }

            // 3. 分发执行：单域直通 vs 多域并发取证 DAG
            AgentExecutionResult result;
            FaultDomain finalDomain = plan.primaryDomain();

            if (plan.isMultiDomain()) {
                result = runMultiDomainDag(ticket, plan);
            } else {
                result = runSingleDomainFastPath(ticket, finalDomain);
            }

            // 4. 若 HITL 高危闸门拦截挂起，工单跃迁至 PENDING_APPROVAL（保留 active_fingerprint 防止风暴重复建单）
            if (result.suspendedForHitl()) {
                return ticketService.transition(
                        ticketId,
                        TicketStatus.INVESTIGATING,
                        TicketStatus.PENDING_APPROVAL,
                        TransitionPatch.pendingApproval(finalDomain, result.finalReport(),
                                result.evidenceSnapshotJson(), "HITL 高危修复等待人工审批 actionId=" + result.hitlActionId())
                );
            }

            // 5. CAS 落终态 RESOLVED（同步置 active_fingerprint=NULL 并释放 SSE）
            return ticketService.transition(
                    ticketId,
                    TicketStatus.INVESTIGATING,
                    TicketStatus.RESOLVED,
                    TransitionPatch.resolved(finalDomain, result.finalReport(), result.evidenceSnapshotJson())
            );
        } catch (Exception ex) {
            // 若命中 LLM 熔断（OPEN）或限流降级且规则兜底引擎已装配 -> 优雅降级产出 DEGRADED_DONE（绝不拖垮主链路）
            if (ruleFallbackEngine != null && shouldTriggerRuleDegradation(ex)) {
                FaultDomain fallbackDomain = triageRouter.route(ticket).primaryDomain();
                FallbackReport degraded = ruleFallbackEngine.diagnoseByRules(ticket, fallbackDomain, ex.getMessage());
                return ticketService.transition(
                        ticketId,
                        TicketStatus.INVESTIGATING,
                        TicketStatus.DEGRADED_DONE,
                        new TransitionPatch(
                                degraded.resolvedDomain(),
                                DiagnosisMode.RULE_DEGRADED,
                                degraded.rcaSummary(),
                                degraded.evidenceSnapshotJson(),
                                null,
                                java.time.LocalDateTime.now(),
                                "LLM 熔断触发确定性规则引擎降级初判"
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
            List<SearchHit> hits = response != null && response.hits() != null ? response.hits() : List.of();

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

                if (eventPublisher != null) {
                    eventPublisher.publish(ticket.getId(), TicketEventType.RAG_HIT, agentName, Map.of(
                            "query", query,
                            "hitCount", hits.size(),
                            "hits", hitSummaries
                    ));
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
                            Map.of("query", query, "hitCount", hits.size(), "hits", hitSummaries),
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
        return """
                你是 OpsPilot 企业级 AIOps 故障排障专家（当前负责故障域：%s）。
                严格遵守以下铁律：
                1. 必须先调用系统提供的只读探针工具采集现场真实指标或日志，严禁凭空猜测根因。
                2. 每次工具返回都会附带证据编号（如 EV-1、EV-2），你在最终根因报告中必须显式引用真实的 [EV-x] 编号，严禁伪造不存在的编号。
                3. 历史 SOP 仅用于指引排查思路，绝不可替代现场实时工具证据。
                4. 收集到足够证据后，请用简洁、结构化的中文输出《根因分析报告》，包含：
                   - 【故障现象与影响】
                   - 【核心根因】（引用具体数据与 [EV-x] 编号）
                   - 【建议修复动作】（如需要人工审批的高危操作，请明确列出目标对象如 processId、Redis Key 或端点名）
                """.formatted(domain.name());
    }

    private String buildSpecialistSystemPrompt(FaultDomain domain) {
        return """
                你是 OpsPilot 多智能体并发排障小组的【%s 领域取证专家】。
                你的职责仅限使用本域只读探针采集真实数据并产出精炼取证摘要（<= 500 字）：
                1. 必须调用至少一个本域只读工具，严禁猜测；
                2. 结论中必须显式标注拿到的真实证据编号 [EV-x]，供后续主诊断官综合归因。
                """.formatted(domain.name());
    }

    private String buildSynthesizerSystemPrompt(List<FaultDomain> domains) {
        return """
                你是 OpsPilot 首席故障综合归因专家（RcaSynthesizerAgent），本次协调了 %s 多个领域专家并发取证。
                严格遵守以下铁律：
                1. 综合所有成功域的现场取证结论与共享证据台账，识别跨领域因果链（若某域出现部分失败/超时，请在报告中诚实标注）；
                2. 必须显式引用台账中真实存在的 [EV-x] 编号，严禁伪造不存在的证据编号；
                3. 输出结构化中文《多域联合根因分析报告》，必要时可发起对应的高危修复工具调用（系统将自动交由人工 HITL 审批）。
                """.formatted(domains);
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

        appendRagHits(sb, ragHits);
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

        appendRagHits(sb, ragHits);
        return sb.toString();
    }

    private static void appendRagHits(StringBuilder sb, List<SearchHit> ragHits) {
        if (ragHits != null && !ragHits.isEmpty()) {
            sb.append("\n【历史 SOP 参考（PostgreSQL 混合检索 Top ").append(ragHits.size()).append("，仅供参考排查路径）】\n");
            for (int i = 0; i < ragHits.size(); i++) {
                SearchHit hit = ragHits.get(i);
                sb.append(i + 1).append(". 《").append(hit.docTitle()).append("》[")
                        .append(hit.faultDomain()).append(" | RRF=").append(hit.rrfScore()).append("] ")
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
            if (cur instanceof BizException biz
                    && (biz.getErrorCode() == ErrorCode.LLM_CIRCUIT_OPEN
                    || biz.getErrorCode() == ErrorCode.LLM_RATE_LIMITED)) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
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
