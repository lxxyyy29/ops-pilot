package com.opspilot.agent.orchestrator;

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
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.StepType;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.spi.TicketEventPublisher;
import com.opspilot.common.trace.TraceContext;
import com.opspilot.rag.retrieval.HybridSearchService;
import com.opspilot.rag.retrieval.HybridSearchService.SearchHit;
import com.opspilot.rag.retrieval.HybridSearchService.SearchResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * OpsPilot 智能排障核心编排器（Phase 3 升级版）：
 * PENDING -> INVESTIGATING -> 规则预分诊 -> PG16 中文混合 RAG SOP 召回(发射 rag_hit)
 * -> 双切面五层洋葱 AgentRuntime 取证与归因 -> RESOLVED / PENDING_APPROVAL / FAILED
 */
@Service
public class InvestigationOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(InvestigationOrchestrator.class);
    private static final int DEFAULT_MAX_STEPS = 6;
    private static final int RAG_TOP_K = 3;

    private final TicketStateMachineService ticketService;
    private final AgentRuntime agentRuntime;
    private final ReadOnlyToolkitRegistry toolkitRegistry;
    private final RemediationToolRegistry remediationToolRegistry;
    private final TicketEventPublisher eventPublisher;
    private final HybridSearchService hybridSearchService;
    private final AuditLogService auditLogService;
    private final Executor investigationExecutor;
    private final String ownerNode;

    public InvestigationOrchestrator(
            TicketStateMachineService ticketService,
            AgentRuntime agentRuntime,
            ReadOnlyToolkitRegistry toolkitRegistry,
            @Autowired(required = false) RemediationToolRegistry remediationToolRegistry,
            @Autowired(required = false) TicketEventPublisher eventPublisher,
            @Autowired(required = false) HybridSearchService hybridSearchService,
            @Autowired(required = false) AuditLogService auditLogService,
            @Qualifier("investigationExecutor") Executor investigationExecutor) {
        this.ticketService = ticketService;
        this.agentRuntime = agentRuntime;
        this.toolkitRegistry = toolkitRegistry;
        this.remediationToolRegistry = remediationToolRegistry;
        this.eventPublisher = eventPublisher;
        this.hybridSearchService = hybridSearchService;
        this.auditLogService = auditLogService;
        this.investigationExecutor = investigationExecutor;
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

            // 2. 规则预分诊确定故障域，装配本域只读探针 + 高危修复工具（高危工具 100% 由切面 B 第 5 层 HITL 闸门拦截挂起）
            FaultDomain targetDomain = resolveDomain(ticket);
            List<ToolDefinition> allowedTools = new ArrayList<>(toolkitRegistry.toolsForDomain(targetDomain));
            if (remediationToolRegistry != null) {
                allowedTools.addAll(remediationToolRegistry.highRiskToolsForDomain(targetDomain));
            }

            String agentName = targetDomain == FaultDomain.UNKNOWN
                    ? "General-Investigator"
                    : targetDomain.name() + "-Investigator";

            // 3. 接入 PostgreSQL 16 + pgvector 中文混合 RAG 检索历史 SOP（故障降级不阻断排障主链）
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
                    buildUserPrompt(ticket, targetDomain, ragHits),
                    new EvidenceLedger()
            );

            log.info("开始执行智能排障: ticketId={}, ticketNo={}, domain={}, ragHits={}, tools={}",
                    ticket.getId(), ticket.getTicketNo(), targetDomain, ragHits.size(),
                    allowedTools.stream().map(ToolDefinition::name).toList());

            // 4. 运行双切面洋葱 ReAct Agent 取证并产出根因分析报告
            AgentExecutionResult result = agentRuntime.run(spec, context, allowedTools);

            // 5. 若 HITL 高危闸门拦截挂起，工单跃迁至 PENDING_APPROVAL（保留 active_fingerprint 防止风暴重复建单）
            if (result.suspendedForHitl()) {
                return ticketService.transition(
                        ticketId,
                        TicketStatus.INVESTIGATING,
                        TicketStatus.PENDING_APPROVAL,
                        TransitionPatch.pendingApproval(targetDomain, result.finalReport(),
                                result.evidenceSnapshotJson(), "HITL 高危修复等待人工审批 actionId=" + result.hitlActionId())
                );
            }

            // 6. CAS 落终态 RESOLVED（同步置 active_fingerprint=NULL 并释放 SSE）
            return ticketService.transition(
                    ticketId,
                    TicketStatus.INVESTIGATING,
                    TicketStatus.RESOLVED,
                    TransitionPatch.resolved(targetDomain, result.finalReport(), result.evidenceSnapshotJson())
            );
        } catch (Exception ex) {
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

    private FaultDomain resolveDomain(OpsTicket ticket) {
        if (ticket.getFaultDomain() != null && !ticket.getFaultDomain().isBlank()) {
            try {
                FaultDomain parsed = FaultDomain.valueOf(ticket.getFaultDomain().toUpperCase(Locale.ROOT));
                if (parsed != FaultDomain.UNKNOWN) {
                    return parsed;
                }
            } catch (IllegalArgumentException ignored) {
                // 继续走规则关键词预判
            }
        }

        String text = ((ticket.getAlertFingerprint() != null ? ticket.getAlertFingerprint() : "")
                + " " + (ticket.getAlertPayload() != null ? ticket.getAlertPayload() : "")).toLowerCase(Locale.ROOT);

        if (text.contains("hikari") || text.contains("mysql") || text.contains("sql")
                || text.contains("db_pool") || text.contains("connection")) {
            return FaultDomain.DB;
        }
        if (text.contains("redis") || text.contains("bigkey") || text.contains("大key")
                || text.contains("slowlog") || text.contains("bloom")) {
            return FaultDomain.REDIS;
        }
        if (text.contains("rocketmq") || text.contains("mq") || text.contains("lag")
                || text.contains("dlq") || text.contains("积压") || text.contains("死信")) {
            return FaultDomain.MQ;
        }
        if (text.contains("npe") || text.contains("nullpointer") || text.contains("threadpool")
                || text.contains("rejected") || text.contains("500") || text.contains("order")) {
            return FaultDomain.APP;
        }
        return FaultDomain.UNKNOWN;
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
        return sb.toString();
    }

    private static String resolveOwnerNode() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
            return "opspilot-local";
        }
    }
}
