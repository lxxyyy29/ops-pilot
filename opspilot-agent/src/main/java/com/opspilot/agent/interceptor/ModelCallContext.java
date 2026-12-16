package com.opspilot.agent.interceptor;

import com.opspilot.agent.runtime.AgentRuntime.AgentContext;
import com.opspilot.agent.runtime.AgentRuntime.AgentSpec;
import com.opspilot.agent.toolkit.ToolDefinition;

import java.util.List;
import java.util.Map;

/**
 * 切面 A（ModelCallInterceptor）上下文对象：在一次 LLM 调用穿过洋葱链各层时携带状态与拦截反馈
 */
public class ModelCallContext {

    private final AgentSpec spec;
    private final AgentContext agentContext;
    private final int stepNo;
    private final int maxSteps;
    private final int tokenBudget;
    private final int consumedTokens;
    private final List<Map<String, Object>> messages;

    private List<ToolDefinition> effectiveTools;

    private boolean budgetExceeded;
    private String budgetExceededReason;

    private boolean rejectedByGuard;
    private String guardFeedbackMessage;

    public ModelCallContext(
            AgentSpec spec,
            AgentContext agentContext,
            int stepNo,
            int maxSteps,
            int tokenBudget,
            int consumedTokens,
            List<Map<String, Object>> messages,
            List<ToolDefinition> allowedTools) {
        this.spec = spec;
        this.agentContext = agentContext;
        this.stepNo = stepNo;
        this.maxSteps = maxSteps;
        this.tokenBudget = tokenBudget;
        this.consumedTokens = consumedTokens;
        this.messages = messages;
        this.effectiveTools = allowedTools != null ? List.copyOf(allowedTools) : List.of();
    }

    public AgentSpec getSpec() {
        return spec;
    }

    public AgentContext getAgentContext() {
        return agentContext;
    }

    public int getStepNo() {
        return stepNo;
    }

    public int getMaxSteps() {
        return maxSteps;
    }

    public int getTokenBudget() {
        return tokenBudget;
    }

    public int getConsumedTokens() {
        return consumedTokens;
    }

    public List<Map<String, Object>> getMessages() {
        return messages;
    }

    public List<ToolDefinition> getEffectiveTools() {
        return effectiveTools;
    }

    public void setEffectiveTools(List<ToolDefinition> effectiveTools) {
        this.effectiveTools = effectiveTools != null ? List.copyOf(effectiveTools) : List.of();
    }

    public boolean isBudgetExceeded() {
        return budgetExceeded;
    }

    public String getBudgetExceededReason() {
        return budgetExceededReason;
    }

    public void markBudgetExceeded(String reason) {
        this.budgetExceeded = true;
        this.budgetExceededReason = reason;
    }

    public boolean isRejectedByGuard() {
        return rejectedByGuard;
    }

    public String getGuardFeedbackMessage() {
        return guardFeedbackMessage;
    }

    public void markRejectedByGuard(String feedbackMessage) {
        this.rejectedByGuard = true;
        this.guardFeedbackMessage = feedbackMessage;
    }
}
