package com.opspilot.agent.interceptor;

import com.fasterxml.jackson.databind.JsonNode;
import com.opspilot.agent.llm.LlmClient.ToolCallRequest;
import com.opspilot.agent.runtime.AgentRuntime.AgentContext;
import com.opspilot.agent.runtime.AgentRuntime.AgentSpec;
import com.opspilot.agent.toolkit.ToolDefinition;

import java.util.Map;

public class ToolCallContext {
    private final AgentSpec spec;
    private final AgentContext agentContext;
    private final int stepNo;
    private final ToolCallRequest request;
    private final Map<String, ToolDefinition> allowedTools;
    private final ToolDefinition toolDefinition;
    private final JsonNode parsedArgs;
    private final ToolLoopDetector loopDetector;

    public ToolCallContext(AgentSpec spec, AgentContext agentContext, int stepNo, ToolCallRequest request, Map<String, ToolDefinition> allowedTools, ToolDefinition toolDefinition, JsonNode parsedArgs, ToolLoopDetector loopDetector) {
        this.spec = spec;
        this.agentContext = agentContext;
        this.stepNo = stepNo;
        this.request = request;
        this.allowedTools = allowedTools;
        this.toolDefinition = toolDefinition;
        this.parsedArgs = parsedArgs;
        this.loopDetector = loopDetector;
    }

    public ToolCallRequest getRequest() { return request; }
    public ToolDefinition getToolDefinition() { return toolDefinition; }
    public JsonNode getParsedArgs() { return parsedArgs; }
    public AgentContext getAgentContext() { return agentContext; }
    public AgentSpec getSpec() { return spec; }
    public int getStepNo() { return stepNo; }
    public Map<String, ToolDefinition> getAllowedTools() { return allowedTools; }
    public Map<String, ToolDefinition> getAllowedToolMap() { return allowedTools; }
    public ToolLoopDetector getLoopDetector() { return loopDetector; }
    
    public JsonNode getParsedArguments() { return parsedArgs; }
}