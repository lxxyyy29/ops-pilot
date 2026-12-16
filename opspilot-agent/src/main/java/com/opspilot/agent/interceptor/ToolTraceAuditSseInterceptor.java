package com.opspilot.agent.interceptor;

import com.opspilot.alert.service.AuditLogService;
import com.opspilot.common.enums.StepType;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.spi.TicketEventPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 切面 B · Layer 1（order=100）：Trace & Audit & SSE 层
 * 1. 记录工具调用耗时
 * 2. 统一发射 tool_call / tool_result / hitl_card SSE 事件（合法工具先发 tool_call，再根据结果发对应事件）
 * 3. 写入 ops_audit_log（step_type = TOOL / HITL）
 */
@Component
public class ToolTraceAuditSseInterceptor implements ToolCallInterceptor {

    private final TicketEventPublisher eventPublisher;
    private final AuditLogService auditLogService;

    public ToolTraceAuditSseInterceptor(
            @Autowired(required = false) TicketEventPublisher eventPublisher,
            @Autowired(required = false) AuditLogService auditLogService) {
        this.eventPublisher = eventPublisher;
        this.auditLogService = auditLogService;
    }

    @Override
    public int order() {
        return 100;
    }

    @Override
    public ToolExecutionOutcome intercept(ToolCallContext context, ToolCallChain chain) {
        Long ticketId = context.getAgentContext().ticketId();
        String agentName = context.getSpec().agentName();
        String toolName = context.getRequest().name();

        if (context.getToolDefinition() != null) {
            publishEvent(ticketId, TicketEventType.TOOL_CALL, agentName, Map.of(
                    "step", context.getStepNo(),
                    "toolName", toolName,
                    "arguments", context.getRequest().argumentsJson() != null ? context.getRequest().argumentsJson() : "{}"
            ));
        }

        long startMs = System.currentTimeMillis();
        ToolExecutionOutcome outcome = chain.proceed(context);
        long costMs = System.currentTimeMillis() - startMs;

        if (outcome.suspendedForHitl()) {
            Map<String, Object> hitlPayload = new LinkedHashMap<>();
            hitlPayload.put("step", context.getStepNo());
            hitlPayload.put("toolName", toolName);
            hitlPayload.put("arguments", context.getRequest().argumentsJson());
            hitlPayload.put("actionId", outcome.hitlActionId());
            hitlPayload.put("message", outcome.errorReason());
            publishEvent(ticketId, TicketEventType.HITL_CARD, agentName, hitlPayload);
            recordAudit(context, StepType.HITL, outcome, costMs);
            return outcome;
        }

        Map<String, Object> resultPayload = new LinkedHashMap<>();
        resultPayload.put("step", context.getStepNo());
        resultPayload.put("toolName", toolName);
        if (outcome.denied()) {
            resultPayload.put("denied", true);
            resultPayload.put("message", outcome.errorReason());
        } else if (outcome.loopBlocked()) {
            resultPayload.put("loopBlocked", true);
            resultPayload.put("message", outcome.errorReason());
        } else if (outcome.timedOut()) {
            resultPayload.put("timedOut", true);
            resultPayload.put("message", outcome.errorReason());
        } else if (!outcome.success()) {
            resultPayload.put("error", outcome.errorReason());
        } else {
            if (outcome.evidenceId() != null) {
                resultPayload.put("evidenceId", outcome.evidenceId());
            }
            if (outcome.rawResult() != null) {
                resultPayload.put("result", outcome.rawResult());
            }
        }
        publishEvent(ticketId, TicketEventType.TOOL_RESULT, agentName, resultPayload);
        recordAudit(context, StepType.TOOL, outcome, costMs);
        return outcome;
    }

    private void recordAudit(ToolCallContext context, StepType stepType, ToolExecutionOutcome outcome, long costMs) {
        if (auditLogService == null) {
            return;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("toolName", context.getRequest().name());
        detail.put("arguments", ToolLoopAndOutputGuardInterceptor.redactSecrets(context.getRequest().argumentsJson()));
        detail.put("success", outcome.success());
        detail.put("denied", outcome.denied());
        detail.put("loopBlocked", outcome.loopBlocked());
        detail.put("timedOut", outcome.timedOut());
        detail.put("suspendedForHitl", outcome.suspendedForHitl());
        if (outcome.evidenceId() != null) {
            detail.put("evidenceId", outcome.evidenceId());
        }
        if (outcome.errorReason() != null) {
            detail.put("reason", outcome.errorReason());
        }
        auditLogService.record(
                context.getAgentContext().ticketId(),
                context.getAgentContext().traceId(),
                context.getSpec().agentName(),
                context.getStepNo(),
                stepType,
                0,
                0,
                detail,
                costMs
        );
    }

    private void publishEvent(Long ticketId, TicketEventType type, String agentName, Object payload) {
        if (eventPublisher != null && ticketId != null) {
            eventPublisher.publish(ticketId, type, agentName, payload);
        }
    }
}
