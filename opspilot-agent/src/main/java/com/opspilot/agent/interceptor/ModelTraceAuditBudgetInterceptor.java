package com.opspilot.agent.interceptor;

import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.alert.service.AuditLogService;
import com.opspilot.common.enums.StepType;
import com.opspilot.common.trace.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 切面 A · Layer 1（order=100）：Trace & Audit & Budget 层
 * 1. 校验并回填 traceId
 * 2. 确定性硬校验单工单步数上限（maxSteps）与 Token 预算上限（默认 16k），超限直接短路防烧钱
 * 3. 统计耗时与 Token 消耗并落盘 ops_audit_log（step_type=LLM）
 */
@Component
public class ModelTraceAuditBudgetInterceptor implements ModelCallInterceptor {

    private static final Logger log = LoggerFactory.getLogger(ModelTraceAuditBudgetInterceptor.class);

    private final AuditLogService auditLogService;

    public ModelTraceAuditBudgetInterceptor(@Autowired(required = false) AuditLogService auditLogService) {
        this.auditLogService = auditLogService;
    }

    @Override
    public int order() {
        return 100;
    }

    @Override
    public LlmResponse intercept(ModelCallContext context, ModelCallChain chain) {
        String traceId = context.getAgentContext().traceId();
        if (traceId == null || traceId.isBlank()) {
            traceId = TraceContext.getTraceId();
        }

        if (context.getStepNo() > context.getMaxSteps()) {
            String reason = "步数已达硬上限（" + context.getMaxSteps() + " 步）";
            context.markBudgetExceeded(reason);
            recordAudit(context, traceId, 0, 0, 0L, Map.of("shortCircuited", true, "reason", reason));
            return new LlmResponse("", List.of(), 0, 0, 0L);
        }

        if (context.getTokenBudget() > 0 && context.getConsumedTokens() >= context.getTokenBudget()) {
            String reason = "单工单 Token 消耗已达预算上限（" + context.getConsumedTokens() + "/" + context.getTokenBudget() + "）";
            log.warn("Token 预算拦截短路: ticketId={}, agent={}, reason={}",
                    context.getAgentContext().ticketId(), context.getSpec().agentName(), reason);
            context.markBudgetExceeded(reason);
            recordAudit(context, traceId, 0, 0, 0L, Map.of("shortCircuited", true, "reason", reason));
            return new LlmResponse("", List.of(), 0, 0, 0L);
        }

        long startMs = System.currentTimeMillis();
        LlmResponse response = chain.proceed(context);
        long costMs = System.currentTimeMillis() - startMs;

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("domain", context.getSpec().domain().name());
        detail.put("exposedTools", context.getEffectiveTools().stream().map(t -> t.name()).toList());
        detail.put("toolCallCount", response != null && response.toolCalls() != null ? response.toolCalls().size() : 0);
        detail.put("rejectedByGuard", context.isRejectedByGuard());
        if (context.isRejectedByGuard()) {
            detail.put("guardReason", context.getGuardFeedbackMessage());
        }

        int promptTokens = response != null ? response.promptTokens() : 0;
        int completionTokens = response != null ? response.completionTokens() : 0;
        recordAudit(context, traceId, promptTokens, completionTokens, costMs, detail);
        return response;
    }

    private void recordAudit(
            ModelCallContext context,
            String traceId,
            int promptTokens,
            int completionTokens,
            long costMs,
            Map<String, Object> detail) {
        if (auditLogService == null) {
            return;
        }
        auditLogService.record(
                context.getAgentContext().ticketId(),
                traceId,
                context.getSpec().agentName(),
                context.getStepNo(),
                StepType.LLM,
                promptTokens,
                completionTokens,
                detail,
                costMs
        );
    }
}
