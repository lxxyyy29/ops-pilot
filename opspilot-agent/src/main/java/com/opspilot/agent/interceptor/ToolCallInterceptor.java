package com.opspilot.agent.interceptor;

public interface ToolCallInterceptor {
    int order();
    ToolExecutionOutcome intercept(ToolCallContext context, ToolCallChain chain);
}