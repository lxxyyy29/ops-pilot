package com.opspilot.agent.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.interceptor.DynamicSkillMaskingInterceptor;
import com.opspilot.agent.interceptor.EvidenceAutoRecordInterceptor;
import com.opspilot.agent.interceptor.EvidenceGuardModelInterceptor;
import com.opspilot.agent.interceptor.HitlHighRiskGateInterceptor;
import com.opspilot.agent.interceptor.ModelCallChain;
import com.opspilot.agent.interceptor.ModelCallContext;
import com.opspilot.agent.interceptor.ModelCallInterceptor;
import com.opspilot.agent.interceptor.ModelGovernanceHookInterceptor;
import com.opspilot.agent.interceptor.ModelTraceAuditBudgetInterceptor;
import com.opspilot.agent.interceptor.ToolCallChain;
import com.opspilot.agent.interceptor.ToolCallContext;
import com.opspilot.agent.interceptor.ToolCallInterceptor;
import com.opspilot.agent.interceptor.ToolDomainPermissionInterceptor;
import com.opspilot.agent.interceptor.ToolExecutionOutcome;
import com.opspilot.agent.interceptor.ToolLoopAndOutputGuardInterceptor;
import com.opspilot.agent.interceptor.ToolLoopDetector;
import com.opspilot.agent.interceptor.ToolTraceAuditSseInterceptor;
import com.opspilot.agent.llm.LlmClient;
import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.agent.llm.LlmClient.ToolCallRequest;
import com.opspilot.agent.toolkit.EvidenceLedger;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.spi.TicketEventPublisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 自研轻量 ReAct Agent 运行时（Phase 3 升级版 · 双切面五层洋葱拦截链架构）：
 * - 切面 A（ModelCallInterceptor，4 层）：Trace/Audit/16k Budget -> Governance -> 动态技能遮蔽 -> 证据防线（防无证据/防伪造EV/防漏引）
 * - 切面 B（ToolCallInterceptor，5 层）：Trace/Audit/SSE -> 域权限二次防越权 -> 死循环/8s超时/4KB脱敏裁剪 -> 证据自动入账 -> HITL 高危闸门
 */
@Component
public class LightweightAgentRuntime implements AgentRuntime {

    private static final Logger log = LoggerFactory.getLogger(LightweightAgentRuntime.class);
    public static final int DEFAULT_TOKEN_BUDGET = 16_000;

    private final LlmClient llmClient;
    private final ObjectMapper objectMapper;
    private final TicketEventPublisher eventPublisher;
    private final List<ModelCallInterceptor> modelInterceptors;
    private final List<ToolCallInterceptor> toolInterceptors;
    private final int tokenBudget;

    @Autowired
    public LightweightAgentRuntime(
            LlmClient llmClient,
            ObjectMapper objectMapper,
            @Autowired(required = false) TicketEventPublisher eventPublisher,
            List<ModelCallInterceptor> modelInterceptors,
            List<ToolCallInterceptor> toolInterceptors) {
        this(llmClient, objectMapper, eventPublisher, modelInterceptors, toolInterceptors, DEFAULT_TOKEN_BUDGET);
    }

    /**
     * 离线/单测便捷构造器：自动装配完整双切面默认洋葱拦截链（4 层 Model + 5 层 Tool）
     */
    public LightweightAgentRuntime(
            LlmClient llmClient,
            ObjectMapper objectMapper,
            TicketEventPublisher eventPublisher) {
        this(
                llmClient,
                objectMapper,
                eventPublisher,
                List.of(
                        new ModelTraceAuditBudgetInterceptor(null),
                        new ModelGovernanceHookInterceptor(null),
                        new DynamicSkillMaskingInterceptor(),
                        new EvidenceGuardModelInterceptor()
                ),
                List.of(
                        new ToolTraceAuditSseInterceptor(eventPublisher, null),
                        new ToolDomainPermissionInterceptor(objectMapper),
                        new ToolLoopAndOutputGuardInterceptor(objectMapper),
                        new EvidenceAutoRecordInterceptor(objectMapper),
                        new HitlHighRiskGateInterceptor(objectMapper, null)
                ),
                DEFAULT_TOKEN_BUDGET
        );
    }

    public LightweightAgentRuntime(
            LlmClient llmClient,
            ObjectMapper objectMapper,
            TicketEventPublisher eventPublisher,
            List<ModelCallInterceptor> modelInterceptors,
            List<ToolCallInterceptor> toolInterceptors,
            int tokenBudget) {
        this.llmClient = llmClient;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
        this.modelInterceptors = modelInterceptors != null
                ? modelInterceptors.stream().sorted(Comparator.comparingInt(ModelCallInterceptor::order)).toList()
                : List.of();
        this.toolInterceptors = toolInterceptors != null
                ? toolInterceptors.stream().sorted(Comparator.comparingInt(ToolCallInterceptor::order)).toList()
                : List.of();
        this.tokenBudget = Math.max(256, tokenBudget);
    }

    @Override
    public AgentExecutionResult run(AgentSpec spec, AgentContext context, List<ToolDefinition> allowedTools) {
        int maxSteps = Math.max(1, Math.min(spec.maxSteps(), 10));
        List<ToolDefinition> safeAllowedTools = allowedTools != null ? allowedTools : List.of();
        Map<String, ToolDefinition> toolMap = safeAllowedTools.stream()
                .collect(Collectors.toMap(ToolDefinition::name, Function.identity(), (a, b) -> a, LinkedHashMap::new));

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", spec.systemPrompt()));
        messages.add(Map.of("role", "user", "content", context.userPrompt()));

        int totalPromptTokens = 0;
        int totalCompletionTokens = 0;
        EvidenceLedger ledger = context.evidenceLedger();
        ToolLoopDetector loopDetector = new ToolLoopDetector();

        for (int step = 1; step <= maxSteps; step++) {
            int consumedTokens = totalPromptTokens + totalCompletionTokens;
            ModelCallContext modelCtx = new ModelCallContext(
                    spec, context, step, maxSteps, tokenBudget, consumedTokens, messages, safeAllowedTools);

            // 穿过切面 A：4 层模型调用洋葱拦截链
            LlmResponse response = executeModelChain(modelCtx);

            if (modelCtx.isBudgetExceeded()) {
                String budgetSummary = "已触发成本护栏强制收口（" + modelCtx.getBudgetExceededReason()
                        + "），当前已收集 " + ledger.size() + " 条现场证据，请人工复核。";
                String evidenceJson = toJson(ledger.snapshot());
                publishEvent(context.ticketId(), TicketEventType.RCA_REPORT, spec.agentName(), Map.of(
                        "summary", budgetSummary,
                        "evidenceCount", ledger.size(),
                        "stepsExecuted", Math.max(0, step - 1),
                        "truncatedByBudget", true,
                        "reason", modelCtx.getBudgetExceededReason()
                ));
                return new AgentExecutionResult(
                        true, budgetSummary, Math.max(0, step - 1),
                        totalPromptTokens, totalCompletionTokens, evidenceJson, null);
            }

            totalPromptTokens += response.promptTokens();
            totalCompletionTokens += response.completionTokens();

            log.info("Agent 推理步骤完成: agent={}, ticketId={}, step={}/{}, toolCalls={}, tokens={}+{}, latencyMs={}, guardRejected={}",
                    spec.agentName(), context.ticketId(), step, maxSteps,
                    response.toolCalls().size(), response.promptTokens(), response.completionTokens(),
                    response.latencyMs(), modelCtx.isRejectedByGuard());

            // 切面 A 第 4 层（证据防线）拦截打回：把原回复与系统纠错指令压回上下文重思
            if (modelCtx.isRejectedByGuard()) {
                String rejectedContent = response.content() != null ? response.content().trim() : "";
                messages.add(Map.of("role", "assistant", "content", rejectedContent));
                messages.add(Map.of("role", "user", "content", modelCtx.getGuardFeedbackMessage()));
                continue;
            }

            if (!response.hasToolCalls()) {
                String finalReport = response.content() != null && !response.content().isBlank()
                        ? response.content().trim()
                        : "排障完成，但模型未返回文本结论。";

                String evidenceJson = toJson(ledger.snapshot());
                publishEvent(context.ticketId(), TicketEventType.RCA_REPORT, spec.agentName(), Map.of(
                        "summary", finalReport,
                        "evidenceCount", ledger.size(),
                        "stepsExecuted", step,
                        "promptTokens", totalPromptTokens,
                        "completionTokens", totalCompletionTokens
                ));
                return new AgentExecutionResult(
                        true, finalReport, step, totalPromptTokens, totalCompletionTokens, evidenceJson, null);
            }

            if (response.content() != null && !response.content().isBlank()) {
                publishEvent(context.ticketId(), TicketEventType.THOUGHT, spec.agentName(), Map.of(
                        "step", step,
                        "thought", response.content().trim()
                ));
            }

            messages.add(buildAssistantToolCallMessage(response));

            // 逐个穿过切面 B：5 层工具调用洋葱拦截链
            for (ToolCallRequest tc : response.toolCalls()) {
                ToolDefinition tool = toolMap.get(tc.name());
                ToolCallContext toolCtx = new ToolCallContext(
                        spec, context, step, tc, toolMap, tool, parseArgs(tc.argumentsJson()), loopDetector);

                ToolExecutionOutcome outcome = executeToolChain(toolCtx);

                // 若第 5 层 HITL 闸门拦截了高危修复工具，立即挂起本轮推理并返回挂起信号
                if (outcome.suspendedForHitl()) {
                    String evidenceJson = toJson(ledger.snapshot());
                    String suspendReport = "已收集 " + ledger.size() + " 条现场证据，识别高危修复动作 ["
                            + outcome.toolName() + "]，已由 HITL 零信任闸门挂起等待人工审批。";
                    return new AgentExecutionResult(
                            true,
                            suspendReport,
                            step,
                            totalPromptTokens,
                            totalCompletionTokens,
                            evidenceJson,
                            null,
                            true,
                            outcome.hitlActionId(),
                            outcome.toolName()
                    );
                }

                messages.add(buildToolMessage(tc.id(), outcome.toolMessageJson()));
            }
        }

        // 达到步数上限强制收口，杜绝死循环
        String fallbackSummary = "已达到最大推理步数上限（" + maxSteps + " 步），已收集 "
                + ledger.size() + " 条现场证据，请结合证据台账人工复核。";
        String evidenceJson = toJson(ledger.snapshot());
        publishEvent(context.ticketId(), TicketEventType.RCA_REPORT, spec.agentName(), Map.of(
                "summary", fallbackSummary,
                "evidenceCount", ledger.size(),
                "stepsExecuted", maxSteps,
                "truncatedByMaxSteps", true
        ));
        return new AgentExecutionResult(
                true, fallbackSummary, maxSteps, totalPromptTokens, totalCompletionTokens, evidenceJson, null);
    }

    private LlmResponse executeModelChain(ModelCallContext context) {
        ModelCallChain terminal = ctx -> llmClient.chat(ctx.getMessages(), ctx.getEffectiveTools());
        ModelCallChain chain = terminal;
        for (int i = modelInterceptors.size() - 1; i >= 0; i--) {
            ModelCallInterceptor interceptor = modelInterceptors.get(i);
            ModelCallChain next = chain;
            chain = ctx -> interceptor.intercept(ctx, next);
        }
        return chain.proceed(context);
    }

    private ToolExecutionOutcome executeToolChain(ToolCallContext context) {
        ToolCallChain terminal = ctx -> {
            ToolDefinition tool = ctx.getToolDefinition();
            try {
                Object rawResult = tool.executor().apply(ctx.getParsedArguments());
                return ToolExecutionOutcome.ok(tool.name(), null, rawResult, toJson(rawResult));
            } catch (Exception ex) {
                log.error("工具执行异常: toolName={}, err={}", tool.name(), ex.getMessage());
                String reason = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                return ToolExecutionOutcome.error(
                        tool.name(),
                        reason,
                        toJson(Map.of("error", "TOOL_EXECUTION_ERROR", "message", reason))
                );
            }
        };

        ToolCallChain chain = terminal;
        for (int i = toolInterceptors.size() - 1; i >= 0; i--) {
            ToolCallInterceptor interceptor = toolInterceptors.get(i);
            ToolCallChain next = chain;
            chain = ctx -> interceptor.intercept(ctx, next);
        }
        return chain.proceed(context);
    }

    private Map<String, Object> buildAssistantToolCallMessage(LlmResponse response) {
        List<Map<String, Object>> calls = new ArrayList<>();
        for (ToolCallRequest tc : response.toolCalls()) {
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", tc.name());
            fn.put("arguments", tc.argumentsJson() != null ? tc.argumentsJson() : "{}");

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", tc.id());
            item.put("type", "function");
            item.put("function", fn);
            calls.add(item);
        }
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "assistant");
        msg.put("content", response.content() != null ? response.content() : "");
        msg.put("tool_calls", calls);
        return msg;
    }

    private Map<String, Object> buildToolMessage(String toolCallId, String content) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "tool");
        msg.put("tool_call_id", toolCallId);
        msg.put("content", content != null ? content : "{}");
        return msg;
    }

    private JsonNode parseArgs(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(argumentsJson);
        } catch (JsonProcessingException ex) {
            return objectMapper.createObjectNode();
        }
    }

    private void publishEvent(Long ticketId, TicketEventType type, String agentName, Object payload) {
        if (eventPublisher != null && ticketId != null) {
            eventPublisher.publish(ticketId, type, agentName, payload);
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException ex) {
            return "{\"error\":\"serialize_failed\"}";
        }
    }
}
