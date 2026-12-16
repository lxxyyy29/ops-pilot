package com.opspilot.agent.interceptor;

import com.opspilot.agent.llm.LlmClient.LlmResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 切面 A · Layer 2（order=200）：限流 & 熔断治理预留层
 * 若容器内存在 ModelGovernanceGate（Phase 4 限流+三态熔断），则自动包覆下游模型调用；否则透明放行。
 */
@Component
public class ModelGovernanceHookInterceptor implements ModelCallInterceptor {

    private final ModelGovernanceGate governanceGate;

    public ModelGovernanceHookInterceptor(@Autowired(required = false) ModelGovernanceGate governanceGate) {
        this.governanceGate = governanceGate;
    }

    @Override
    public int order() {
        return 200;
    }

    @Override
    public LlmResponse intercept(ModelCallContext context, ModelCallChain chain) {
        if (governanceGate == null) {
            return chain.proceed(context);
        }
        return governanceGate.executeWithGovernance(context, () -> chain.proceed(context));
    }
}
