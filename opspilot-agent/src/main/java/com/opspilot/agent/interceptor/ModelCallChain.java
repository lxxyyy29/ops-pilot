package com.opspilot.agent.interceptor;

import com.opspilot.agent.llm.LlmClient.LlmResponse;

public interface ModelCallChain {
    LlmResponse proceed(ModelCallContext context);
}