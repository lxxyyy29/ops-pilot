package com.opspilot.agent.interceptor;

/**
 * HITL 高危动作闸门 SPI 钩子：
 * 当 ToolCallInterceptor 第 5 层命中 highRisk=true 工具时，委托该接口在 MySQL ops_ticket_action 固化参数
 * 并投递 15 分钟延时关单消息，返回 actionId 挂起工单。
 */
@FunctionalInterface
public interface HitlActionGate {

    HitlSuspensionResult suspendHighRiskTool(ToolCallContext context);

    record HitlSuspensionResult(
            Long actionId,
            String riskLevel,
            String message
    ) {
    }
}
