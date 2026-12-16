package com.opspilot.agent.interceptor;

/**
 * 切面 B（ToolCallInterceptor）统一执行结果封装
 */
public record ToolExecutionOutcome(
        boolean success,
        boolean denied,
        boolean loopBlocked,
        boolean timedOut,
        boolean suspendedForHitl,
        String toolName,
        String evidenceId,
        Object rawResult,
        String toolMessageJson,
        String errorReason,
        Long hitlActionId
) {
    public static ToolExecutionOutcome ok(String toolName, String evidenceId, Object rawResult, String toolMessageJson) {
        return new ToolExecutionOutcome(true, false, false, false, false,
                toolName, evidenceId, rawResult, toolMessageJson, null, null);
    }

    public static ToolExecutionOutcome denied(String toolName, String reason, String toolMessageJson) {
        return new ToolExecutionOutcome(false, true, false, false, false,
                toolName, null, null, toolMessageJson, reason, null);
    }

    public static ToolExecutionOutcome loopBlocked(String toolName, String reason, String toolMessageJson) {
        return new ToolExecutionOutcome(false, false, true, false, false,
                toolName, null, null, toolMessageJson, reason, null);
    }

    public static ToolExecutionOutcome timedOut(String toolName, String reason, String toolMessageJson) {
        return new ToolExecutionOutcome(false, false, false, true, false,
                toolName, null, null, toolMessageJson, reason, null);
    }

    public static ToolExecutionOutcome error(String toolName, String reason, String toolMessageJson) {
        return new ToolExecutionOutcome(false, false, false, false, false,
                toolName, null, null, toolMessageJson, reason, null);
    }

    public static ToolExecutionOutcome suspended(String toolName, Long actionId, String reason, String toolMessageJson) {
        return new ToolExecutionOutcome(false, false, false, false, true,
                toolName, null, null, toolMessageJson, reason, actionId);
    }
}
