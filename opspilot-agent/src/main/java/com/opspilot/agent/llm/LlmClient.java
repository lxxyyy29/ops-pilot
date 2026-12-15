package com.opspilot.agent.llm;

import com.opspilot.agent.toolkit.ToolDefinition;

import java.util.List;
import java.util.Map;

/**
 * 大模型调用抽象接口（兼容 OpenAI Chat Completions + Tool Calling）
 */
public interface LlmClient {

    LlmResponse chat(List<Map<String, Object>> messages, List<ToolDefinition> tools);

    record ToolCallRequest(String id, String name, String argumentsJson) {
    }

    record LlmResponse(
            String content,
            List<ToolCallRequest> toolCalls,
            int promptTokens,
            int completionTokens,
            long latencyMs
    ) {
        public boolean hasToolCalls() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }
}
