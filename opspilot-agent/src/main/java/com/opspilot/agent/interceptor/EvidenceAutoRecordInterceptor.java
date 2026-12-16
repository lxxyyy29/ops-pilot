package com.opspilot.agent.interceptor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.toolkit.EvidenceLedger;
import com.opspilot.agent.toolkit.ToolDefinition;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 切面 B · Layer 4（order=400）：确定性证据自动入账层
 * 只读 Tool 执行成功后自动分配 EV-x 编号写入 EvidenceLedger，
 * 并将 {evidenceId, toolName, data} 包装回传给 LLM，彻底与工具业务代码解耦。
 */
@Component
public class EvidenceAutoRecordInterceptor implements ToolCallInterceptor {

    private final ObjectMapper objectMapper;

    public EvidenceAutoRecordInterceptor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public int order() {
        return 400;
    }

    @Override
    public ToolExecutionOutcome intercept(ToolCallContext context, ToolCallChain chain) {
        ToolExecutionOutcome outcome = chain.proceed(context);
        ToolDefinition tool = context.getToolDefinition();

        if (outcome == null || !outcome.success() || outcome.suspendedForHitl() || tool == null || tool.highRisk()) {
            return outcome;
        }

        EvidenceLedger ledger = context.getAgentContext().evidenceLedger();
        EvidenceLedger.EvidenceEntry entry = ledger.record(
                tool.name(),
                context.getRequest().argumentsJson(),
                outcome.rawResult()
        );

        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("evidenceId", entry.evidenceId());
        wrapped.put("toolName", tool.name());
        wrapped.put("data", outcome.rawResult());

        return ToolExecutionOutcome.ok(tool.name(), entry.evidenceId(), outcome.rawResult(), toJson(wrapped));
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (JsonProcessingException ex) {
            return "{\"error\":\"serialize_failed\"}";
        }
    }
}
