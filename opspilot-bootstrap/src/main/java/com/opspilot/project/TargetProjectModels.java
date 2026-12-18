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
            String createTime,
            String updateTime
    ) {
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
            Boolean enabled
    ) {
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
