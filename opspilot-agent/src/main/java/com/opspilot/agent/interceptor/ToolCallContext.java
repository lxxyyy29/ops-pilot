package com.opspilot.agent.interceptor;

import com.fasterxml.jackson.databind.JsonNode;
import com.opspilot.agent.llm.LlmClient.ToolCallRequest;
import com.opspilot.agent.runtime.AgentRuntime.AgentContext;
import com.opspilot.agent.runtime.AgentRuntime.AgentSpec;
import com.opspilot.agent.toolkit.ToolDefinition;

import java.util.Map;

/**
 * 切面 B（ToolCallInterceptor）上下文对象
 */
public class ToolCallContext {

    private final AgentSpec spec;
    private final AgentContext agentContext;
    private final int stepNo;
    private final ToolCallRequest request;
    private final Map<String, ToolDefinition> allowedToolMap;
    private final ToolDefinition toolDefinition;
    private final JsonNode parsedArguments;
    private final ToolLoopDetector loopDetector;

    public ToolCallContext(
            AgentSpec spec,
            AgentContext agentContext,
            int stepNo,
            ToolCallRequest request,
            Map<String, ToolDefinition> allowedToolMap,
            ToolDefinition toolDefinition,
            JsonNode parsedArguments,
            ToolLoopDetector loopDetector) {
        this.spec = spec;
        this.agentContext = agentContext;
        this.stepNo = stepNo;
        this.request = request;
        this.allowedToolMap = allowedToolMap;
        this.toolDefinition = toolDefinition;
        this.parsedArguments = parsedArguments;
        this.loopDetector = loopDetector;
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

    public ToolCallRequest getRequest() {
        return request;
    }

    public Map<String, ToolDefinition> getAllowedToolMap() {
        return allowedToolMap;
    }

    public ToolDefinition getToolDefinition() {
        return toolDefinition;
    }

    public JsonNode getParsedArguments() {
        return parsedArguments;
    }

    public ToolLoopDetector getLoopDetector() {
        return loopDetector;
    }
}
