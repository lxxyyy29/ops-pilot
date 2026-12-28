package com.opspilot.project;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotBlank;

import java.util.List;

/**
 * 通用接入项目档案与拓扑状态模型（对齐 Spec：Universal Fault Localization）
 */
public final class TargetProjectModels {

    private TargetProjectModels() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TopologyNode(
            String id,
            String name,
            String domain,
            String protocol,
            String endpoint,
            String containerName,
            boolean accept4xxAsAlive,
            List<String> dependsOn,
            String dockerHint
    ) {
        public List<String> safeDependsOn() {
            return dependsOn == null ? List.of() : dependsOn;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record LogSourceConfig(
            String id,
            String name,
            /** LOCAL_FILE | DOCKER_CONTAINER | REMOTE_HTTP_TAIL */
            String type,
            String pathOrTarget,
            /** 服务端环境变量名（仅引用，不明文存凭证） */
            String authHeaderEnv
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProbeConfig(
            String actuatorHealthUrl,
            String metricsUrl
    ) {
    }

    /**
     * 服务器信号配置：目标服务器的健康/日志/指标地址与采集方式。
     * collectMode=PULL 时 OpsPilot 按 healthUrl/logsUrl/metricsUrl 拉取（自动派生 probeConfig 与远端日志源）；
     * collectMode=PUSH 时目标服务器定时 POST 到 OpsPilot /api/ingest/{ingestSource}（带 API Key）。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SignalConfig(
            String serverBaseUrl,
            String healthUrl,
            String logsUrl,
            String metricsUrl,
            String ingestSource,
            String collectMode,
            Integer intervalSec
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RemediationWebhookConfig(
            String id,
            String name,
            String targetNodeId,
            String url,
            String method,
            String bodyTemplate,
            String authHeaderEnv
    ) {
    }

    public record ProjectProfileDto(
            Long id,
            String projectKey,
            String displayName,
            String projectType,
            String sourceMode,
            String repoRoot,
            String gitRepoUrl,
            String gitBranch,
            String basePackage,
            List<TopologyNode> topology,
            List<LogSourceConfig> logSources,
            ProbeConfig probeConfig,
            boolean patrolEnabled,
            int patrolIntervalSec,
            List<RemediationWebhookConfig> remediationWebhooks,
            boolean enabled,
            /** 私有仓库令牌是否已保存（只回状态，永不回显明文/密文） */
            boolean gitTokenConfigured,
            SignalConfig signalConfig,
            String createTime,
            String updateTime
    ) {
        /** 兼容 1.3.0 前的构造器（无令牌状态/信号配置） */
        public ProjectProfileDto(Long id, String projectKey, String displayName, String projectType,
                                 String sourceMode, String repoRoot, String gitRepoUrl, String gitBranch,
                                 String basePackage, List<TopologyNode> topology,
                                 List<LogSourceConfig> logSources, ProbeConfig probeConfig,
                                 boolean patrolEnabled, int patrolIntervalSec,
                                 List<RemediationWebhookConfig> remediationWebhooks, boolean enabled,
                                 String createTime, String updateTime) {
            this(id, projectKey, displayName, projectType, sourceMode, repoRoot, gitRepoUrl, gitBranch,
                    basePackage, topology, logSources, probeConfig, patrolEnabled, patrolIntervalSec,
                    remediationWebhooks, enabled, false, null, createTime, updateTime);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProjectUpsertRequest(
            @NotBlank(message = "projectKey 不能为空") String projectKey,
            @NotBlank(message = "displayName 不能为空") String displayName,
            String projectType,
            String sourceMode,
            String repoRoot,
            String gitRepoUrl,
            String gitBranch,
            String basePackage,
            List<TopologyNode> topology,
            List<LogSourceConfig> logSources,
            ProbeConfig probeConfig,
            Boolean patrolEnabled,
            Integer patrolIntervalSec,
            List<RemediationWebhookConfig> remediationWebhooks,
            Boolean enabled,
            /** 私有仓库只读令牌（只写不回显；留空=不修改，服务端 AES-256-GCM 密文落库） */
            String gitAccessToken,
            /** true 时清除已保存的私有仓库令牌 */
            Boolean clearGitAccessToken,
            SignalConfig signalConfig
    ) {
        /** 兼容 1.3.0 前的构造器（无令牌/信号配置） */
        public ProjectUpsertRequest(String projectKey, String displayName, String projectType,
                                    String sourceMode, String repoRoot, String gitRepoUrl, String gitBranch,
                                    String basePackage, List<TopologyNode> topology,
                                    List<LogSourceConfig> logSources, ProbeConfig probeConfig,
                                    Boolean patrolEnabled, Integer patrolIntervalSec,
                                    List<RemediationWebhookConfig> remediationWebhooks, Boolean enabled) {
            this(projectKey, displayName, projectType, sourceMode, repoRoot, gitRepoUrl, gitBranch,
                    basePackage, topology, logSources, probeConfig, patrolEnabled, patrolIntervalSec,
                    remediationWebhooks, enabled, null, null, null);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record DiscoverRequest(
            @NotBlank(message = "repoRoot 目录路径不能为空") String repoRoot
    ) {
    }

    public record DiscoverDraftResponse(
            String projectKey,
            String displayName,
            String projectType,
            String sourceMode,
            String repoRoot,
            String basePackage,
            List<TopologyNode> topology,
            List<LogSourceConfig> logSources,
            List<String> discoveredFiles
    ) {
    }

    public record LocalDiscoveredService(
            String candidateId,
            String source,
            String name,
            String projectKey,
            String containerName,
            String image,
            String domain,
            String protocol,
            String endpoint,
            int port,
            boolean healthFound,
            String healthUrl,
            boolean metricsFound,
            String metricsUrl,
            String projectType,
            boolean isSelf,
            String summary
    ) {
    }

    public record LocalDiscoveryResponse(
            boolean dockerAvailable,
            String dockerNote,
            List<String> scannedHosts,
            List<LocalDiscoveredService> candidates
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UrlProbeRequest(
            @NotBlank(message = "服务地址不能为空") String url
    ) {
    }

    public record UrlProbePathResult(
            String kind,
            String url,
            int httpStatus,
            boolean ok,
            boolean authRequired,
            boolean htmlPage,
            boolean matched,
            long latencyMs,
            String summary
    ) {
    }

    public record UrlProbeDraft(
            String projectKey,
            String displayName,
            String projectType,
            String sourceMode,
            List<TopologyNode> topology,
            List<LogSourceConfig> logSources,
            SignalConfig signalConfig
    ) {
    }

    public record UrlProbeResponse(
            String inputUrl,
            String baseUrl,
            boolean reachable,
            String overallVerdict,
            String inferredProjectType,
            boolean typeConfident,
            String typeConfidence,
            String typeReason,
            List<String> detectedSignals,
            List<UrlProbePathResult> probedPaths,
            List<String> missingItems,
            List<String> suggestions,
            UrlProbeDraft draft
    ) {
    }

    public record ProbeOutcome(
            boolean up,
            long latencyMs,
            String detail
    ) {
    }

    public record ComponentHealthStatus(
            String id,
            String name,
            String domain,
            String protocol,
            String endpoint,
            String containerName,
            boolean up,
            long latencyMs,
            String detail,
            List<String> dependsOn,
            /** HEALTHY | ROOT_CAUSE_CANDIDATE | CASCADING_IMPACT（含在线但依赖受损节点） */
            String role,
            List<String> blockedBy,
            String dockerHint
    ) {
    }

    public record ProjectStatusSnapshot(
            Long projectId,
            String projectKey,
            String displayName,
            String projectType,
            String sourceMode,
            String overallStatus,
            int upCount,
            int totalCount,
            String checkedAt,
            List<ComponentHealthStatus> components,
            List<ComponentHealthStatus> rootCauseCandidates,
            List<ComponentHealthStatus> cascadingNodes
    ) {
    }
}
