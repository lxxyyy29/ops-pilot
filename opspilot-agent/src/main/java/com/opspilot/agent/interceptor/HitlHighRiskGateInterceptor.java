package com.opspilot.agent.interceptor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.interceptor.HitlActionGate.HitlSuspensionResult;
import com.opspilot.agent.toolkit.ToolDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 切面 B · Layer 5（order=500）：HITL 高危动作零信任闸门层
 * 只要命中 highRisk == true 的修复工具，绝对不调用底层 tool.executor()，
 * 而是委托 HitlActionGate 固化审批单并返回 SuspendedOutcome 挂起工单，等待人工审批！
 */
@Component
public class HitlHighRiskGateInterceptor implements ToolCallInterceptor {

    private static final Logger log = LoggerFactory.getLogger(HitlHighRiskGateInterceptor.class);

    private final ObjectMapper objectMapper;
    private final HitlActionGate hitlActionGate;

    public HitlHighRiskGateInterceptor(
            ObjectMapper objectMapper,
            @Autowired(required = false) HitlActionGate hitlActionGate) {
        this.objectMapper = objectMapper;
        this.hitlActionGate = hitlActionGate;
    }

    @Override
    public int order() {
        return 500;
    }

    @Override
    public ToolExecutionOutcome intercept(ToolCallContext context, ToolCallChain chain) {
        ToolDefinition tool = context.getToolDefinition();
        if (tool == null || !tool.highRisk()) {
            return chain.proceed(context);
        }

        log.warn("HITL 零信任闸门拦截高危工具执行: ticketId={}, tool={}, args={}",
                context.getAgentContext().ticketId(), tool.name(), context.getRequest().argumentsJson());

        Long actionId = null;
        String riskLevel = "HIGH";
        String message = "高危修复工具 " + tool.name() + " 已被 HITL 闸门拦截挂起，等待值班人工审批";

        if (hitlActionGate != null) {
            HitlSuspensionResult result = hitlActionGate.suspendHighRiskTool(context);
            if (result != null) {
                actionId = result.actionId();
                if (result.riskLevel() != null) {
                    riskLevel = result.riskLevel();
                }
                if (result.message() != null) {
                    message = result.message();
                }
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "SUSPENDED_FOR_HITL");
        payload.put("toolName", tool.name());
        payload.put("riskLevel", riskLevel);
        payload.put("actionId", actionId);
        payload.put("message", message);

        return ToolExecutionOutcome.suspended(tool.name(), actionId, message, toJson(payload));
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{\"status\":\"SUSPENDED_FOR_HITL\"}";
        }
    }
}
