package com.opspilot.agent.interceptor;

import com.opspilot.agent.llm.LlmClient.LlmResponse;

public interface ModelCallInterceptor {
    int order();
    LlmResponse intercept(ModelCallContext context, ModelCallChain chain);
}