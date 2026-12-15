package com.opspilot.agent.toolkit;

import com.fasterxml.jackson.databind.JsonNode;
import com.opspilot.common.enums.FaultDomain;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * 标准 Tool 定义（可无损导出为 OpenAI Function Calling Schema，并绑定确定性执行逻辑）
 */
public record ToolDefinition(
        String name,
        String description,
        FaultDomain domain,
        boolean highRisk,
        Map<String, Object> parametersSchema,
        Function<JsonNode, Object> executor
) {
    public Map<String, Object> toOpenAiToolSchema() {
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", name);
        function.put("description", description);
        function.put("parameters", parametersSchema);

        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("type", "function");
        wrapper.put("function", function);
        return wrapper;
    }
}
