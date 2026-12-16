package com.opspilot.agent.interceptor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.util.HashMap;
import java.util.Map;

/**
 * 确定性工具调用死循环检测器（每个工单会话独立实例）：
 * 对 (toolName + 规范化排序后的 argumentsJson) 生成签名，拦截：
 * 1. 连续重复调用完全相同的工具与参数；
 * 2. 单次排障会话内同一签名累计调用超过上限（默认最多允许 2 次，第 3 次起强制拦截）。
 */
public class ToolLoopDetector {

    private static final int MAX_SAME_CALL_PER_SESSION = 2;

    private final ObjectMapper canonicalMapper;
    private String lastSignature;
    private final Map<String, Integer> callCounts = new HashMap<>();

    public ToolLoopDetector() {
        this.canonicalMapper = new ObjectMapper()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    }

    public synchronized CheckResult checkAndRecord(String toolName, String rawArgsJson) {
        String signature = canonicalSignature(toolName, rawArgsJson);
        int nextCount = callCounts.getOrDefault(signature, 0) + 1;

        if (signature.equals(lastSignature)) {
            return CheckResult.blocked("检测到连续重复调用相同工具与参数: " + toolName + "，已阻断死循环");
        }
        if (nextCount > MAX_SAME_CALL_PER_SESSION) {
            return CheckResult.blocked("同一工具与参数在本次排障已调用超限（>" + MAX_SAME_CALL_PER_SESSION + "次）: " + toolName);
        }

        lastSignature = signature;
        callCounts.put(signature, nextCount);
        return CheckResult.allowed();
    }

    private String canonicalSignature(String toolName, String rawArgsJson) {
        String normalizedArgs = "{}";
        if (rawArgsJson != null && !rawArgsJson.isBlank()) {
            try {
                JsonNode node = canonicalMapper.readTree(rawArgsJson);
                Object obj = canonicalMapper.treeToValue(node, Object.class);
                normalizedArgs = canonicalMapper.writeValueAsString(obj);
            } catch (Exception ignored) {
                normalizedArgs = rawArgsJson.trim();
            }
        }
        return (toolName != null ? toolName.trim() : "") + "::" + normalizedArgs;
    }

    public record CheckResult(boolean blocked, String reason) {
        public static CheckResult allowed() {
            return new CheckResult(false, null);
        }

        public static CheckResult blocked(String reason) {
            return new CheckResult(true, reason);
        }
    }
}
