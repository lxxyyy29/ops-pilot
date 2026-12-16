package com.opspilot.common.model;

import java.util.List;

/**
 * 结构化「故障锁定结论卡（RcaVerdict）」契约（对齐 Spec §3）：
 * 既可由多智能体大脑在正常 AI 路径输出并经证据防线校验后解析，
 * 也可在 LLM 熔断或未配置密钥时由确定性规则引擎基于现场深度探针证据直接合成。
 */
public record RcaVerdict(
        String lockLevel,
        String confidence,
        PrimaryRootCause primaryRootCause,
        List<String> cascadingImpacts,
        CodeOrConfigLocation codeOrConfigLocation,
        RecommendedAction recommendedAction
) {

    public static final String LEVEL_INFRA_CONTAINER = "INFRA_CONTAINER";
    public static final String LEVEL_CONFIG = "CONFIG";
    public static final String LEVEL_CODE_LINE = "CODE_LINE";
    public static final String LEVEL_RESOURCE = "RESOURCE";
    public static final String LEVEL_EXTERNAL_DEP = "EXTERNAL_DEP";
    public static final String LEVEL_INCONCLUSIVE = "INCONCLUSIVE";

    public static final String CONF_HIGH = "HIGH";
    public static final String CONF_MEDIUM = "MEDIUM";
    public static final String CONF_LOW = "LOW";

    public static final String ACTION_HITL_CONTAINER_START = "HITL_CONTAINER_START";
    public static final String ACTION_HITL_REMOTE_WEBHOOK = "HITL_REMOTE_WEBHOOK";
    public static final String ACTION_CODE_FIX = "CODE_FIX";
    public static final String ACTION_CONFIG_FIX = "CONFIG_FIX";
    public static final String ACTION_MANUAL_CHECK = "MANUAL_CHECK";

    public record PrimaryRootCause(
            String target,
            String summary,
            List<String> evidenceIds
    ) {
    }

    public record CodeOrConfigLocation(
            String language,
            String file,
            Integer line,
            String snippet
    ) {
    }

    public record RecommendedAction(
            String type,
            String summary
    ) {
    }
}
