package com.opspilot.agent.orchestrator;

import com.opspilot.agent.runtime.AgentRuntime;
import com.opspilot.agent.runtime.AgentRuntime.AgentContext;
import com.opspilot.agent.runtime.AgentRuntime.AgentExecutionResult;
import com.opspilot.agent.runtime.AgentRuntime.AgentSpec;
import com.opspilot.agent.toolkit.EvidenceLedger;
import com.opspilot.agent.toolkit.ReadOnlyToolkitRegistry;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.spi.TicketEventPublisher;
import com.opspilot.common.trace.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Phase 1 最小纵向切片排障编排器（DB + APP 两域）：
 * PENDING -> INVESTIGATING -> 规则预分诊 -> 域内只读 Tool 取证 -> LightweightAgentRuntime 综合归因 -> RESOLVED / FAILED
 */
@Service
public class InvestigationOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(InvestigationOrchestrator.class);
    private static final int DEFAULT_MAX_STEPS = 6;

    private final TicketStateMachineService ticketService;
    private final AgentRuntime agentRuntime;
    private final ReadOnlyToolkitRegistry toolkitRegistry;
    private final TicketEventPublisher eventPublisher;
    private final Executor investigationExecutor;
    private final String ownerNode;

    public InvestigationOrchestrator(
            TicketStateMachineService ticketService,
            AgentRuntime agentRuntime,
            ReadOnlyToolkitRegistry toolkitRegistry,
            @Autowired(required = false) TicketEventPublisher eventPublisher,
            @Qualifier("investigationExecutor") Executor investigationExecutor) {
        this.ticketService = ticketService;
        this.agentRuntime = agentRuntime;
        this.toolkitRegistry = toolkitRegistry;
        this.eventPublisher = eventPublisher;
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

            // 2. 规则预分诊确定故障域，筛选可见只读工具（技能动态遮蔽）
            FaultDomain targetDomain = resolveDomain(ticket);
            List<ToolDefinition> allowedTools = toolkitRegistry.toolsForDomain(targetDomain);

            String agentName = targetDomain == FaultDomain.UNKNOWN
                    ? "General-Investigator"
                    : targetDomain.name() + "-Investigator";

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
                    buildUserPrompt(ticket, targetDomain),
                    new EvidenceLedger()
            );

            log.info("开始执行智能排障: ticketId={}, ticketNo={}, domain={}, tools={}",
                    ticket.getId(), ticket.getTicketNo(), targetDomain,
                    allowedTools.stream().map(ToolDefinition::name).toList());

            // 3. 运行 ReAct Agent 取证并产出根因分析报告
            AgentExecutionResult result = agentRuntime.run(spec, context, allowedTools);

            // 4. CAS 落终态 RESOLVED（同步置 active_fingerprint=NULL 并释放 SSE）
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
                2. 每次工具返回都会附带证据编号（如 EV-1、EV-2），你在最终根因报告中必须显式引用对应的 [EV-x] 编号作为支撑。
                3. 收集到足够证据后，请用简洁、结构化的中文输出《根因分析报告》，包含：
                   - 【故障现象与影响】
                   - 【核心根因】（引用具体数据与 [EV-x] 编号）
                   - 【建议修复动作】（如需要人工审批的高危操作，请明确列出目标对象如 processId 或端点名）
                """.formatted(domain.name());
    }

    private String buildUserPrompt(OpsTicket ticket, FaultDomain domain) {
        return """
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
        );
    }

    private static String resolveOwnerNode() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
            return "opspilot-local";
        }
    }
}
