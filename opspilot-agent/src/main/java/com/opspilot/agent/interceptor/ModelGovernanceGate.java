package com.opspilot.agent.interceptor;

import com.opspilot.agent.llm.LlmClient.LlmResponse;

import java.util.function.Supplier;

/**
 * 模型治理切面 SPI 钩子：
 * Phase 4 在 opspilot-gov 实现 PriorityAgingRateLimiter + LlmCircuitBreaker 后，
 * 只需暴露该接口的 Spring Bean 即可无侵入接入 ModelCallInterceptor 第 2 层。
 */
@FunctionalInterface
public interface ModelGovernanceGate {

    LlmResponse executeWithGovernance(ModelCallContext context, Supplier<LlmResponse> supplier);
}
