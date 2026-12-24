package com.opspilot.project.remediation;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.ProjectRemediationPort;
import com.opspilot.common.spi.TargetRemediationPort.RemediationResult;
import com.opspilot.project.ProjectSecurityValidator;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.RemediationWebhookConfig;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import com.opspilot.project.TargetProjectService;
import com.opspilot.project.probe.SafeCommandRunner;
import com.opspilot.project.probe.SafeCommandRunner.CommandOutput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 通用外部项目双形态零信任自愈适配器（实现 ProjectRemediationPort）：
 * 1. 本机白名单 Docker 容器 start / restart（严格参数数组执行，零 shell 拼接，校验容器属于当前项目档案）
 * 2. 远端预登记白名单自愈 Webhook（URL/Method/Body/AuthHeader 均从服务端档案读取，执行前再次过 SSRF 护栏）
 */
@Component
public class ProjectRemediationAdapter implements ProjectRemediationPort {

    private static final Logger log = LoggerFactory.getLogger(ProjectRemediationAdapter.class);
    private static final Set<String> ALLOWED_CONTAINER_ACTIONS = Set.of("START", "RESTART");
    private static final Set<String> ALLOWED_WEBHOOK_METHODS = Set.of("POST", "PUT", "GET");

    private final TargetProjectService targetProjectService;
    private final ProjectSecurityValidator securityValidator;
    private final SafeCommandRunner commandRunner;
    private final HttpClient httpClient;

    @Autowired
    public ProjectRemediationAdapter(
            TargetProjectService targetProjectService,
            ProjectSecurityValidator securityValidator,
            SafeCommandRunner commandRunner) {
        this(targetProjectService, securityValidator, commandRunner,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
    }

    public ProjectRemediationAdapter(
            TargetProjectService targetProjectService,
            ProjectSecurityValidator securityValidator,
            SafeCommandRunner commandRunner,
            HttpClient httpClient) {
        this.targetProjectService = targetProjectService;
        this.securityValidator = securityValidator;
        this.commandRunner = commandRunner;
        this.httpClient = httpClient;
    }

    @Override
    public RemediationResult executeContainerAction(Long projectId, String containerName, String action) {
        if (projectId == null || projectId <= 0) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED, "缺少合法的 projectId，拒绝执行容器动作");
        }
        if (containerName == null || containerName.isBlank()) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED, "容器名称为空，拒绝执行");
        }
        String normalizedAction = action == null ? "START" : action.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_CONTAINER_ACTIONS.contains(normalizedAction)) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                    "非法容器动作（仅允许 START / RESTART）: " + action);
        }

        String trimmedContainer = containerName.trim();
        securityValidator.validateContainerName(trimmedContainer);

        ProjectProfileDto profile = targetProjectService.getProject(projectId);
        Set<String> allowedContainers = profile.topology().stream()
                .map(TopologyNode::containerName)
                .filter(name -> name != null && !name.isBlank())
                .map(String::trim)
                .collect(Collectors.toSet());

        if (!allowedContainers.contains(trimmedContainer)) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                    "容器 [" + trimmedContainer + "] 未登记在项目 [" + profile.projectKey() + "] 的拓扑白名单中，拒绝执行");
        }

        String dockerSubCmd = normalizedAction.toLowerCase(Locale.ROOT);
        log.warn("HITL 零信任执行本机白名单 Docker 恢复: projectKey={}, container={}, cmd=docker {}",
                profile.projectKey(), trimmedContainer, dockerSubCmd);

        CommandOutput out = commandRunner.run(
                List.of("docker", dockerSubCmd, trimmedContainer),
                null,
                15_000,
                8192
        );
        if (out.timedOut()) {
            return RemediationResult.fail(
                    "Docker " + dockerSubCmd + " 执行超时: " + trimmedContainer,
                    out.error() != null ? out.error() : "命令执行超过 15 秒已强制终止"
            );
        }
        if (!out.isSuccess()) {
            String errDetail = (out.error() != null && !out.error().isBlank()) ? out.error().trim() : out.output();
            return RemediationResult.fail(
                    "Docker " + dockerSubCmd + " 执行失败: " + trimmedContainer,
                    "exitCode=" + out.exitCode() + " | " + (errDetail != null ? errDetail.trim() : "")
            );
        }

        return RemediationResult.ok(
                "已按白名单执行 docker " + dockerSubCmd + " " + trimmedContainer,
                "projectKey=" + profile.projectKey() + ", output=" + (out.output() != null ? out.output().trim() : "")
        );
    }

    @Override
    public RemediationResult invokeRemediationWebhook(Long projectId, String webhookId) {
        if (projectId == null || projectId <= 0) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED, "缺少合法的 projectId，拒绝调用自愈 Webhook");
        }
        if (webhookId == null || webhookId.isBlank()) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED, "webhookId 不能为空，拒绝调用");
        }

        ProjectProfileDto profile = targetProjectService.getProject(projectId);
        String trimmedId = webhookId.trim();
        RemediationWebhookConfig matched = profile.remediationWebhooks().stream()
                .filter(w -> trimmedId.equals(w.id()))
                .findFirst()
                .orElseThrow(() -> new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                        "自愈 Webhook [" + trimmedId + "] 未在项目 [" + profile.projectKey() + "] 档案白名单中登记，拒绝调用"));

        // 二次纵深防 SSRF 校验（防止历史数据绕过）
        securityValidator.validateRemoteHttpUrl(matched.url(), "remediationWebhook.url");

        String method = (matched.method() == null || matched.method().isBlank())
                ? "POST"
                : matched.method().trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_WEBHOOK_METHODS.contains(method)) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                    "自愈 Webhook 不支持的 HTTP 方法: " + method);
        }

        String body = matched.bodyTemplate() != null ? matched.bodyTemplate() : "{}";
        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(URI.create(matched.url().trim()))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("X-OpsPilot-Project", profile.projectKey())
                .header("X-OpsPilot-Webhook-Id", matched.id());

        var resolvedAuth = com.opspilot.project.AuthHeaderResolver.resolveFromEnv(matched.authHeaderEnv());
        if (resolvedAuth.isPresent()) {
            reqBuilder.header(resolvedAuth.get().name(), resolvedAuth.get().value());
        } else if (matched.authHeaderEnv() != null && !matched.authHeaderEnv().isBlank()) {
            log.warn("自愈 Webhook 配置了 authHeaderEnv 但服务端环境变量缺失或头名不合法: projectKey={}, webhookId={}",
                    profile.projectKey(), matched.id());
        }

        HttpRequest request = switch (method) {
            case "GET" -> reqBuilder.GET().build();
            case "PUT" -> reqBuilder.PUT(HttpRequest.BodyPublishers.ofString(body)).build();
            default -> reqBuilder.POST(HttpRequest.BodyPublishers.ofString(body)).build();
        };

        log.warn("HITL 零信任调用远端白名单自愈 Webhook: projectKey={}, webhookId={}, method={}, targetNodeId={}",
                profile.projectKey(), matched.id(), method, matched.targetNodeId());

        try {
            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = resp.statusCode();
            String snippet = resp.body() != null && resp.body().length() > 300
                    ? resp.body().substring(0, 300) + "..."
                    : (resp.body() != null ? resp.body() : "");
            if (status >= 200 && status < 300) {
                return RemediationResult.ok(
                        "已成功调用白名单自愈 Webhook [" + matched.name() + "] (HTTP " + status + ")",
                        "webhookId=" + matched.id() + ", targetNodeId=" + matched.targetNodeId() + ", resp=" + snippet
                );
            }
            return RemediationResult.fail(
                    "白名单自愈 Webhook [" + matched.name() + "] 返回非 2xx 状态码: HTTP " + status,
                    "webhookId=" + matched.id() + ", resp=" + snippet
            );
        } catch (Exception ex) {
            return RemediationResult.fail(
                    "白名单自愈 Webhook [" + matched.name() + "] 调用失败",
                    ex.getClass().getSimpleName() + ": " + ex.getMessage()
            );
        }
    }
}
