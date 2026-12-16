package com.opspilot.agent.interceptor;

public interface ToolCallChain {
    ToolExecutionOutcome proceed(ToolCallContext context);
}