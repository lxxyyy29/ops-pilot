package com.opspilot.agent.interceptor;

public class ToolExecutionOutcome {
    private final boolean success;
    private final String resultJson;
    private final Object rawResult;
    private final String evidenceId;
    private final boolean suspendedForHitl;
    private final boolean denied;
    private final boolean loopBlocked;
    private final boolean timedOut;
    private final String errorReason;
    private final String toolMessageJson;
    private final Long hitlActionId;
    private final String toolName;

    public ToolExecutionOutcome(boolean success, String resultJson, Object rawResult, String evidenceId, boolean suspendedForHitl, boolean denied, boolean loopBlocked, boolean timedOut, String errorReason, String toolMessageJson, Long hitlActionId, String toolName) {
        this.success = success;
        this.resultJson = resultJson;
        this.rawResult = rawResult;
        this.evidenceId = evidenceId;
        this.suspendedForHitl = suspendedForHitl;
        this.denied = denied;
        this.loopBlocked = loopBlocked;
        this.timedOut = timedOut;
        this.errorReason = errorReason;
        this.toolMessageJson = toolMessageJson;
        this.hitlActionId = hitlActionId;
        this.toolName = toolName;
    }

    
    // Fix ToolLoopAndOutputGuardInterceptor.java:[96,16]
    // Found: boolean,boolean,boolean,boolean,boolean,java.lang.String,java.lang.String,java.lang.Object,java.lang.String,java.lang.String,java.lang.Long
    // which maps to: success, suspendedForHitl, denied, loopBlocked, timedOut, toolName, resultJson, rawResult, evidenceId, errorReason, hitlActionId
    public ToolExecutionOutcome(boolean success, boolean suspendedForHitl, boolean denied, boolean loopBlocked, boolean timedOut, String toolName, String resultJson, Object rawResult, String evidenceId, String errorReason, Long hitlActionId) {
        this.success = success;
        this.suspendedForHitl = suspendedForHitl;
        this.denied = denied;
        this.loopBlocked = loopBlocked;
        this.timedOut = timedOut;
        this.toolName = toolName;
        this.resultJson = resultJson;
        this.rawResult = rawResult;
        this.evidenceId = evidenceId;
        this.errorReason = errorReason;
        this.hitlActionId = hitlActionId;
        this.toolMessageJson = null;
    }

    public boolean success() { return success; }
    public String getResultJson() { return resultJson; }
    public Object rawResult() { return rawResult; }
    public String evidenceId() { return evidenceId; }
    public boolean suspendedForHitl() { return suspendedForHitl; }
    public boolean denied() { return denied; }
    public boolean loopBlocked() { return loopBlocked; }
    public boolean timedOut() { return timedOut; }
    public String errorReason() { return errorReason; }
    public String toolMessageJson() { return toolMessageJson; }
    public Long hitlActionId() { return hitlActionId; }
    public String toolName() { return toolName; }
    
    public static ToolExecutionOutcome ok(String toolName, String toolMessageJson, Object rawResult, String evidenceId) {
        return new ToolExecutionOutcome(true, null, rawResult, evidenceId, false, false, false, false, null, toolMessageJson, null, toolName);
    }
    
    public static ToolExecutionOutcome error(String toolName, String errorReason, String toolMessageJson) {
        return new ToolExecutionOutcome(false, null, null, null, false, false, false, false, errorReason, toolMessageJson, null, toolName);
    }
    
    public static ToolExecutionOutcome suspended(String toolName, Long actionId, String message, String toolMessageJson) {
         return new ToolExecutionOutcome(false, null, null, null, true, false, false, false, message, toolMessageJson, actionId, toolName);
    }
    
    public static ToolExecutionOutcome denied(String toolName, String reason, String toolMessageJson) {
        return new ToolExecutionOutcome(false, null, null, null, false, true, false, false, reason, toolMessageJson, null, toolName);
    }
    
    public static ToolExecutionOutcome loopBlocked(String toolName, String reason, String toolMessageJson) {
        return new ToolExecutionOutcome(false, null, null, null, false, false, true, false, reason, toolMessageJson, null, toolName);
    }
    
    public static ToolExecutionOutcome timedOut(String toolName, String reason, String toolMessageJson) {
        return new ToolExecutionOutcome(false, null, null, null, false, false, false, true, reason, toolMessageJson, null, toolName);
    }
}