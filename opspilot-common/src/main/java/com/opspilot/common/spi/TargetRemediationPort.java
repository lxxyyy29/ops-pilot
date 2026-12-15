package com.opspilot.common.spi;

/**
 * 六边形架构 · 高危修复端口（Ports）
 * 仅供 Phase 3 HITL 审批通过后的服务端零信任执行器调用，禁止大模型直接绕过审批调用。
 */
public interface TargetRemediationPort {

    RemediationResult killSlowQuery(long processId);

    RemediationResult toggleDegradeSwitch(String endpoint, boolean enabled);

    RemediationResult deleteOrExpireKey(String key);

    RemediationResult resumeOrResetConsumer(String group, String topic);

    record RemediationResult(boolean success, String actionSummary, String detail) {
        public static RemediationResult ok(String summary, String detail) {
            return new RemediationResult(true, summary, detail);
        }

        public static RemediationResult fail(String summary, String detail) {
            return new RemediationResult(false, summary, detail);
        }
    }
}
