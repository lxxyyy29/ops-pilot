package com.opspilot.agent.interceptor;

import com.opspilot.agent.runtime.AgentRuntime.AgentContext;
import com.opspilot.agent.runtime.AgentRuntime.AgentSpec;
import com.opspilot.agent.toolkit.ToolDefinition;

import java.util.List;
import java.util.Map;

public record ModelInvocationContext(
        AgentSpec spec,
        AgentContext agentContext,
        List<Map<String, Object>> messages,
        List<ToolDefinition> allowedTools
) {}