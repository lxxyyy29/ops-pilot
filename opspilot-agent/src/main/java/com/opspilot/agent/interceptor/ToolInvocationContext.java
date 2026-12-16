package com.opspilot.agent.interceptor;

import com.fasterxml.jackson.databind.JsonNode;
import com.opspilot.agent.runtime.AgentRuntime.AgentContext;
import com.opspilot.agent.toolkit.ToolDefinition;

public record ToolInvocationContext(
        String toolCallId,
        ToolDefinition tool,
        String rawArguments,
        JsonNode parsedArgs,
        AgentContext agentContext
) {}