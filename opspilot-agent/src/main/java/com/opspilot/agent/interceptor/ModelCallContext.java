package com.opspilot.agent.interceptor;

import com.opspilot.agent.runtime.AgentRuntime.AgentContext;
import com.opspilot.agent.runtime.AgentRuntime.AgentSpec;
import com.opspilot.agent.toolkit.ToolDefinition;

import java.util.List;
import java.util.Map;

public class ModelCallContext {
    private final AgentSpec spec;
    private final AgentContext agentContext;
    private List<Map<String, Object>> messages;
    private List<ToolDefinition> effectiveTools;
    private final int stepNo;
    private final int maxSteps;
    
    private boolean rejectedByGuard = false;
    private String guardFeedbackMessage = null;
    
    private boolean budgetExceeded = false;
    private String budgetExceededReason = null;
    
    private int tokenBudget = 16000;
    private int consumedTokens = 0;

    public ModelCallContext(AgentSpec spec, AgentContext agentContext, List<Map<String, Object>> messages, List<ToolDefinition> effectiveTools, int stepNo, int maxSteps) {
        this.spec = spec;
        this.agentContext = agentContext;
        this.messages = messages;
        this.effectiveTools = effectiveTools;
        this.stepNo = stepNo;
        this.maxSteps = maxSteps;
    }

    // Fix the mismatch LightweightAgentRuntime:[136,41]
    public ModelCallContext(AgentSpec spec, AgentContext agentContext, int maxSteps, int a, int b, int stepNo, List<Map<String, Object>> messages, List<ToolDefinition> effectiveTools) {
        this.spec = spec;
        this.agentContext = agentContext;
        this.messages = messages;
        this.effectiveTools = effectiveTools;
        this.stepNo = stepNo;
        this.maxSteps = maxSteps;
    }

    public AgentSpec getSpec() { return spec; }
    public AgentContext getAgentContext() { return agentContext; }
    public List<Map<String, Object>> getMessages() { return messages; }
    public void setMessages(List<Map<String, Object>> messages) { this.messages = messages; }
    public List<ToolDefinition> getEffectiveTools() { return effectiveTools; }
    public void setEffectiveTools(List<ToolDefinition> effectiveTools) { this.effectiveTools = effectiveTools; }
    public int getStepNo() { return stepNo; }
    public int getMaxSteps() { return maxSteps; }
    
    public void markRejectedByGuard(String reason) {
        this.rejectedByGuard = true;
        this.guardFeedbackMessage = reason;
    }
    public boolean isRejectedByGuard() { return rejectedByGuard; }
    public String getGuardFeedbackMessage() { return guardFeedbackMessage; }
    
    public void markBudgetExceeded(String reason) {
        this.budgetExceeded = true;
        this.budgetExceededReason = reason;
    }
    public boolean isBudgetExceeded() { return budgetExceeded; }
    public String getBudgetExceededReason() { return budgetExceededReason; }
    
    public int getTokenBudget() { return tokenBudget; }
    public void setTokenBudget(int budget) { this.tokenBudget = budget; }
    public int getConsumedTokens() { return consumedTokens; }
    public void setConsumedTokens(int tokens) { this.consumedTokens = tokens; }
    
    public void addMessage(Map<String, Object> msg) {
        messages.add(msg);
    }
}