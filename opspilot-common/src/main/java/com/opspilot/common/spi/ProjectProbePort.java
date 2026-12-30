package com.opspilot.common.spi;

import java.util.List;
import java.util.Map;

/**
 * 六边形架构 · 通用外部项目 6 大深度只读取证端口（Ports）：
 * 由 opspilot-agent 的只读 Tool 调用，由 opspilot-bootstrap 的安全沙箱适配器实现，
 * 零耦合外部项目与基础设施细节，全面复用双切面五层洋葱拦截链与 EvidenceLedger。
 */
public interface ProjectProbePort {

    /**
     * 1. 并发探测项目服务拓扑，并按 dependsOn 依赖图归约一级根因候选与连带受影响节点
     */
    ProjectTopologyEvidence probeProjectTopology(Long projectId);

    /**
     * 2. 只读探查项目档案白名单内 Docker 容器的真实运行态（Status / ExitCode / OOMKilled / 重启次数 / 尾部日志）
     */
    List<ContainerRuntimeInfo> inspectProjectContainers(Long projectId, int logTailLines);

    /**
     * 3. 统一拉取项目配置的多源日志（本地文件 / Docker 容器日志 / 远端 HTTP 日志接口），
     * 经过多语言堆栈解析器去噪后提取最底层根异常与业务代码定位（文件:行号）
     */
    List<RootExceptionEvidence> extractProjectRootExceptions(Long projectId, int maxBlocks);

    /**
     * 4. 只读读取目标项目源码或配置最小上下文窗口（严格限制在目标行前后 radiusLines 行，默认 25 行），
     * 强制执行路径白名单、敏感文件黑名单与统一密钥脱敏
     */
    SourceSnippetEvidence readProjectSourceOrConfig(Long projectId, String relativePath, Integer focusLine, int radiusLines);

    /**
     * 5. 查询目标项目 Git 仓库（本地目录或远端只读浅克隆沙箱）近期提交记录与变更文件
     */
    List<GitCommitSummary> inspectProjectRecentGitChanges(Long projectId, int limit);

    /**
     * 6. 可选探查目标项目标准运行态监控端点（Spring Actuator / Prometheus Metrics）
     */
    RuntimeMetricsEvidence probeProjectRuntimeMetrics(Long projectId);

    record RemediationWebhookSummary(
            String id,
            String name,
            String targetNodeId,
            String method
    ) {
    }

    record ProjectTopologyEvidence(
            Long projectId,
            String projectKey,
            String displayName,
            String overallStatus,
            int upCount,
            int totalCount,
            List<String> rootCauseNodeIds,
            List<String> rootCauseNodeNames,
            List<String> cascadingNodeSummaries,
            String checkedAt,
            /**
             * 拓扑节点 ID -> 该节点绑定的 Docker 容器名（未绑定容器时为 null/不出现）。
             * 用于把根因归约结果与容器运行态证据精确对齐，避免把未参与拓扑的离线容器误当根因。
             */
            Map<String, String> containerNamesByNodeId,
            /**
             * 项目档案中预登记的白名单远端自愈 Webhook 摘要（绝不含 URL、bodyTemplate 或鉴权变量）。
             * 仅用于供诊断 Agent 在定位到可自愈故障时发起 HITL 提案，由人工确认后才调用。
             */
            List<RemediationWebhookSummary> remediationWebhooks,
            /**
             * 一级根因节点 ID -> 最近一次探测详情（如 "服务在线但健康检查返回 HTTP 503（database timeout）"），
             * 用于无 LLM 规则兜底时保留真实 HTTP 状态与报错摘要，避免误报"不可达"。
             */
            Map<String, String> rootCauseNodeDetails
    ) {
        public ProjectTopologyEvidence(
                Long projectId,
                String projectKey,
                String displayName,
                String overallStatus,
                int upCount,
                int totalCount,
                List<String> rootCauseNodeIds,
                List<String> rootCauseNodeNames,
                List<String> cascadingNodeSummaries,
                String checkedAt) {
            this(projectId, projectKey, displayName, overallStatus, upCount, totalCount,
                    rootCauseNodeIds, rootCauseNodeNames, cascadingNodeSummaries, checkedAt, Map.of(), List.of(), Map.of());
        }

        public ProjectTopologyEvidence(
                Long projectId,
                String projectKey,
                String displayName,
                String overallStatus,
                int upCount,
                int totalCount,
                List<String> rootCauseNodeIds,
                List<String> rootCauseNodeNames,
                List<String> cascadingNodeSummaries,
                String checkedAt,
                Map<String, String> containerNamesByNodeId) {
            this(projectId, projectKey, displayName, overallStatus, upCount, totalCount,
                    rootCauseNodeIds, rootCauseNodeNames, cascadingNodeSummaries, checkedAt,
                    containerNamesByNodeId, List.of(), Map.of());
        }

        public ProjectTopologyEvidence(
                Long projectId,
                String projectKey,
                String displayName,
                String overallStatus,
                int upCount,
                int totalCount,
                List<String> rootCauseNodeIds,
                List<String> rootCauseNodeNames,
                List<String> cascadingNodeSummaries,
                String checkedAt,
                Map<String, String> containerNamesByNodeId,
                List<RemediationWebhookSummary> remediationWebhooks) {
            this(projectId, projectKey, displayName, overallStatus, upCount, totalCount,
                    rootCauseNodeIds, rootCauseNodeNames, cascadingNodeSummaries, checkedAt,
                    containerNamesByNodeId, remediationWebhooks, Map.of());
        }
    }

    record ContainerRuntimeInfo(
            String containerName,
            boolean found,
            String status,
            boolean running,
            int exitCode,
            boolean oomKilled,
            int restartCount,
            String startedAt,
            String finishedAt,
            String diagnosisTag,
            List<String> tailLogs
    ) {
    }

    record RootExceptionEvidence(
            String sourceName,
            String sourceType,
            String language,
            String exceptionType,
            String rootMessage,
            String businessClassOrFunc,
            String sourceFile,
            Integer lineNumber,
            List<String> keyFrames,
            String rawExcerpt,
            String timestamp
    ) {
        /** 兼容无时间戳的旧构造器 */
        public RootExceptionEvidence(
                String sourceName,
                String sourceType,
                String language,
                String exceptionType,
                String rootMessage,
                String businessClassOrFunc,
                String sourceFile,
                Integer lineNumber,
                List<String> keyFrames,
                String rawExcerpt) {
            this(sourceName, sourceType, language, exceptionType, rootMessage,
                    businessClassOrFunc, sourceFile, lineNumber, keyFrames, rawExcerpt, null);
        }
    }

    record SourceSnippetEvidence(
            String projectKey,
            String relativePath,
            int startLine,
            int endLine,
            int focusLine,
            int totalLines,
            boolean redacted,
            String content
    ) {
    }

    record GitCommitSummary(
            String commitHash,
            String author,
            String date,
            String subject,
            List<String> changedFiles
    ) {
    }

    record RuntimeMetricsEvidence(
            boolean configured,
            String actuatorHealthUrl,
            boolean actuatorReachable,
            String actuatorStatus,
            String actuatorSummary,
            String metricsUrl,
            boolean metricsReachable,
            Map<String, String> keyMetrics
    ) {
    }
}
