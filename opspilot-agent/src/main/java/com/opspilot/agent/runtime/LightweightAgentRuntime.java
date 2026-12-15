package com.opspilot.agent.runtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 阶段一自研轻量 ReAct Agent 运行时：
 * - 有界步数控制（默认 maxSteps=6，杜绝死循环与 Token 失控）
 * - 确定性白名单防越权（LLM 幻觉伪造非 allowedTools 中的工具名直接拦截拒绝）
 * - 自动记账 EvidenceLedger（每个只读 Tool 结果分配 EV-x 编号）
 * - 同步通过 TicketEventPublisher 发射 thought / tool_call / tool_result / rca_report SSE 事件
 */
@Component
public class LightweightAgentRuntime implements AgentRuntime {

    private static final Logger log = LoggerFactory.getLogger(LightweightAgentRuntime.class);
    private static final int MAX_TOOL_OUTPUT_CHARS = 4000;

    private final LlmClient llmClient;
    private final ObjectMapper objectMapper;
    private final TicketEventPublisher eventPublisher;

    public LightweightAgentRuntime(
            LlmClient llmClient,
            ObjectMapper objectMapper,
            @Autowired(required = false) TicketEventPublisher eventPublisher) {
        this.llmClient = llmClient;
        this.objectMapper = objectMapper;
        this.eventPublisher = eventPublisher;
    }

    @Override
    public AgentExecutionResult run(AgentSpec spec, AgentContext context, List<ToolDefinition> allowedTools) {
        int maxSteps = Math.max(1, Math.min(spec.maxSteps(), 10));
        Map<String, ToolDefinition> toolMap = allowedTools.stream()
                .collect(Collectors.toMap(ToolDefinition::name, Function.identity(), (a, b) -> a, LinkedHashMap::new));

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", spec.systemPrompt()));
        messages.add(Map.of("role", "user", "content", context.userPrompt()));

        int totalPromptTokens = 0;
        int totalCompletionTokens = 0;
        EvidenceLedger ledger = context.evidenceLedger();

        for (int step = 1; step <= maxSteps; step++) {
            LlmResponse response = llmClient.chat(messages, allowedTools);
            totalPromptTokens += response.promptTokens();
            totalCompletionTokens += response.completionTokens();

            log.info("Agent 推理步骤完成: agent={}, ticketId={}, step={}/{}, toolCalls={}, tokens={}+{}, latencyMs={}",
                    spec.agentName(), context.ticketId(), step, maxSteps,
                    response.toolCalls().size(), response.promptTokens(), response.completionTokens(), response.latencyMs());

            if (!response.hasToolCalls()) {
                String finalReport = response.content() != null && !response.content().isBlank()
                        ? response.content().trim()
                        : "排障完成，但模型未返回文本结论。";

                // 确定性证据防线雏形：若尚无任何取证记录且还有步数余量，强制打回要求先调用工具取证！
                if (ledger.isEmpty() && !allowedTools.isEmpty() && step < maxSteps) {
                    log.warn("证据防线拦截无证据结论: ticketId={}, step={}", context.ticketId(), step);
                    messages.add(Map.of("role", "assistant", "content", finalReport));
                    messages.add(Map.of("role", "user", "content",
                            "【系统确定性护栏拦截】当前证据台账为空，严禁凭空猜测根因！请先调用至少一个只读探针工具获取真实证据，再结合证据编号 [EV-x] 输出根因结论。"));
                    continue;
                }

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

            // 将带 tool_calls 的 assistant 消息写回上下文
            messages.add(buildAssistantToolCallMessage(response));

            // 逐个执行本轮工具调用
            for (ToolCallRequest tc : response.toolCalls()) {
                ToolDefinition tool = toolMap.get(tc.name());
                if (tool == null) {
                    log.warn("域权限二次防越权拦截非法工具调用: agent={}, toolName={}", spec.agentName(), tc.name());
                    String deniedMsg = "{\"error\":\"TOOL_PERMISSION_DENIED\",\"message\":\"当前 Agent 无权调用工具: " + tc.name() + "\"}";
                    publishEvent(context.ticketId(), TicketEventType.TOOL_RESULT, spec.agentName(), Map.of(
                            "toolName", tc.name(),
                            "denied", true,
                            "message", "无权调用该工具"
                    ));
                    messages.add(buildToolMessage(tc.id(), deniedMsg));
                    continue;
                }

                publishEvent(context.ticketId(), TicketEventType.TOOL_CALL, spec.agentName(), Map.of(
                        "step", step,
                        "toolName", tool.name(),
                        "arguments", tc.argumentsJson()
                ));

                String toolResultJson;
                try {
                    JsonNode argsNode = parseArgs(tc.argumentsJson());
                    Object rawResult = tool.executor().apply(argsNode);
                    EvidenceLedger.EvidenceEntry entry = ledger.record(tool.name(), tc.argumentsJson(), rawResult);

                    Map<String, Object> wrapped = new LinkedHashMap<>();
                    wrapped.put("evidenceId", entry.evidenceId());
                    wrapped.put("toolName", tool.name());
                    wrapped.put("data", rawResult);
                    toolResultJson = truncate(toJson(wrapped), MAX_TOOL_OUTPUT_CHARS);

                    publishEvent(context.ticketId(), TicketEventType.TOOL_RESULT, spec.agentName(), Map.of(
                            "step", step,
                            "evidenceId", entry.evidenceId(),
                            "toolName", tool.name(),
                            "result", rawResult
                    ));
                } catch (Exception ex) {
                    log.error("工具执行异常: toolName={}, err={}", tool.name(), ex.getMessage());
                    toolResultJson = toJson(Map.of("error", "TOOL_EXECUTION_ERROR", "message", ex.getMessage()));
                    publishEvent(context.ticketId(), TicketEventType.TOOL_RESULT, spec.agentName(), Map.of(
                            "step", step,
                            "toolName", tool.name(),
                            "error", ex.getMessage()
                    ));
                }

                messages.add(buildToolMessage(tc.id(), toolResultJson));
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
        msg.put("content", content);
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

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen) + "...(truncated)";
    }
}
