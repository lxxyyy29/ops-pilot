package com.opspilot.common.spi;

import com.opspilot.common.spi.TargetRemediationPort.RemediationResult;

/**
 * 六边形架构 · 通用外部项目高危自愈端口（Ports）：
 * 仅供 HITL 人工审批通过后的服务端零信任执行器调用，严禁大模型绕过审批直接执行。
 * 能力边界（Spec 硬约束）：
 * 1. 本机白名单 Docker 容器启停（仅允许 START / RESTART，容器名必须在当前项目档案拓扑白名单内）；
 * 2. 远端项目预登记白名单自愈 Webhook（按 webhookId 从服务端档案读取 URL/Method/Body，绝不信任外部 URL）；
 * 3. 代码/配置类问题严禁自动改盘，本端口物理不提供任何文件写入或 Git 修改方法。
 */
public interface ProjectRemediationPort {

    /**
     * 对目标项目档案白名单内的本机 Docker 容器执行 START 或 RESTART
     */
    RemediationResult executeContainerAction(Long projectId, String containerName, String action);

    /**
     * 调用目标项目档案中预登记的远端白名单自愈 Webhook（通过 webhookId 引用服务端固化配置）
     */
    RemediationResult invokeRemediationWebhook(Long projectId, String webhookId);
}
