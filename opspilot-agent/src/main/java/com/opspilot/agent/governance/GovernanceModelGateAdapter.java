package com.opspilot.agent.governance;

import com.opspilot.agent.interceptor.ModelCallContext;
import com.opspilot.agent.interceptor.ModelGovernanceGate;
import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.common.enums.Severity;
import com.opspilot.gov.circuit.LlmCircuitBreaker;
import com.opspilot.gov.ratelimit.PriorityAgingRateLimiter;
import com.opspilot.gov.ratelimit.PriorityAgingRateLimiter.RateLimitPermit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * 切面 A · Layer 2 模型治理适配层（无侵入接入 ModelGovernanceHookInterceptor）：
 * 1. 先过 LlmCircuitBreaker.beforeCall()（若处于 OPEN 状态直接短路抛 LLM_CIRCUIT_OPEN，零等待、零浪费配额）
 * 2. 再过 PriorityAgingRateLimiter.acquireWithWait(severity)（Redis Lua 分级水位预留 + 老化防饥饿）
 * 3. 调用下游模型并测量真实/回报耗时，触发 TTFT 首包超时探测与三态熔断统计；finally 中必释放 Redis 并发槽位！
 */
@Component
public class GovernanceModelGateAdapter implements ModelGovernanceGate {

    private final PriorityAgingRateLimiter rateLimiter;
    private final LlmCircuitBreaker circuitBreaker;
    private final Duration maxWaitDuration;

    public GovernanceModelGateAdapter(
            PriorityAgingRateLimiter rateLimiter,
            LlmCircuitBreaker circuitBreaker,
            @Value("${opspilot.gov.ratelimit.max-wait-ms:5000}") long maxWaitMs) {
        this.rateLimiter = rateLimiter;
        this.circuitBreaker = circuitBreaker;
        this.maxWaitDuration = Duration.ofMillis(Math.max(100L, maxWaitMs));
    }

    @Override
    public LlmResponse executeWithGovernance(ModelCallContext context, Supplier<LlmResponse> supplier) {
        // 1. 三态熔断前置门禁
        circuitBreaker.beforeCall();

        // 2. 分级预留 + 老化防饥饿限流抢占
        Severity severity = context.getAgentContext().severity() != null
                ? context.getAgentContext().severity()
                : Severity.P1;
        RateLimitPermit permit = rateLimiter.acquireWithWait(severity, maxWaitDuration);

        long startMs = System.currentTimeMillis();
        try {
            LlmResponse response = supplier.get();
            long wallMs = System.currentTimeMillis() - startMs;
            // 取真实耗时与模型响应上报延迟的最大值，支持单测/集成测试直接通过 latencyMs 模拟首包 TTFT 超时
            long effectiveLatencyMs = response != null ? Math.max(wallMs, response.latencyMs()) : wallMs;
            circuitBreaker.onSuccess(effectiveLatencyMs);
            return response;
        } catch (RuntimeException ex) {
            long elapsedMs = System.currentTimeMillis() - startMs;
            circuitBreaker.onFailure(ex.getClass().getSimpleName() + ": " + ex.getMessage(), elapsedMs);
            throw ex;
        } finally {
            rateLimiter.release(permit);
        }
    }
}
