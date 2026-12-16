package com.opspilot.agent.runtime;

import com.opspilot.agent.toolkit.EvidenceLedger;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;

import java.util.List;

/**
 * 演进式 AgentRuntime SPI 契约（对齐设计基线 §7.2）：
 * - 阶段一由自研 LightweightAgentRuntime 实现（零黑盒掌控 ReAct 与双切面五层洋葱护栏）
 * - 阶段二可平滑替换为 AgentScopeRuntimeAdapter，上层编排与工具零改动
 */
public interface AgentRuntime {

    AgentExecutionResult run(AgentSpec spec, AgentContext context, List<ToolDefinition> allowedTools);

    record AgentSpec(
            String agentName,
            String systemPrompt,
            int maxSteps,
            FaultDomain domain
    ) {
    }

    record AgentContext(
            Long ticketId,
            String ticketNo,
            String traceId,
            FaultDomain faultDomain,
            Severity severity,
            String userPrompt,
            EvidenceLedger evidenceLedger
    ) {
        public AgentContext(
                Long ticketId,
                String ticketNo,
                String traceId,
                FaultDomain faultDomain,
                String userPrompt,
                EvidenceLedger evidenceLedger) {
            this(ticketId, ticketNo, traceId, faultDomain, Severity.P1, userPrompt, evidenceLedger);
        }
    }

    record AgentExecutionResult(
            boolean success,
            String finalReport,
            int stepsExecuted,
            int totalPromptTokens,
            int totalCompletionTokens,
            String evidenceSnapshotJson,
            String errorMessage,
            boolean suspendedForHitl,
            Long hitlActionId,
            String hitlToolName
    ) {
        public AgentExecutionResult(
                boolean success,
                String finalReport,
                int stepsExecuted,
                int totalPromptTokens,
                int totalCompletionTokens,
                String evidenceSnapshotJson,
                String errorMessage) {
            this(success, finalReport, stepsExecuted, totalPromptTokens, totalCompletionTokens,
                    evidenceSnapshotJson, errorMessage, false, null, null);
        }
    }
}
