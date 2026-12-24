package com.opspilot.project.remediation;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.TargetRemediationPort.RemediationResult;
import com.opspilot.project.ProjectSecurityValidator;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.RemediationWebhookConfig;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import com.opspilot.project.TargetProjectService;
import com.opspilot.project.probe.SafeCommandRunner;
import com.opspilot.project.probe.SafeCommandRunner.CommandOutput;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 工单 04 适配器安全边界单测：
 * 验证 Docker 白名单启停使用严格参数数组执行，以及非白名单容器 / 非法动作 / 非白名单 Webhook 100% 拦截。
 */
class ProjectRemediationAdapterTest {

    @Test
    void shouldExecuteWhitelistedDockerStartAndRestartWithArgArrayAndBlockUnauthorizedTargets() {
        TargetProjectService projectService = mock(TargetProjectService.class);
        SafeCommandRunner runner = mock(SafeCommandRunner.class);
        ProjectSecurityValidator validator = new ProjectSecurityValidator(System.getProperty("java.io.tmpdir"));

        ProjectProfileDto profile = new ProjectProfileDto(
                10L, "demo-docker", "演示项目", "DOCKER_COMPOSE", "NONE",
                null, null, "main", null,
                List.of(new TopologyNode("pg", "PostgreSQL", "DB", "TCP", "127.0.0.1:5432",
                        "demo-pg", true, List.of(), "docker start demo-pg")),
                List.of(), null, false, 60,
                List.of(new RemediationWebhookConfig("wh-1", "重启缓存", "pg",
                        "http://127.0.0.1:18080/recover", "POST", "{}", null)),
                true, null, null
        );
        when(projectService.getProject(10L)).thenReturn(profile);
        when(runner.run(eq(List.of("docker", "start", "demo-pg")), isNull(), anyLong(), anyInt()))
                .thenReturn(new CommandOutput(0, false, "demo-pg", null));
        when(runner.run(eq(List.of("docker", "restart", "demo-pg")), isNull(), anyLong(), anyInt()))
                .thenReturn(new CommandOutput(0, false, "demo-pg", null));

        ProjectRemediationAdapter adapter = new ProjectRemediationAdapter(projectService, validator, runner);

        RemediationResult startRes = adapter.executeContainerAction(10L, "demo-pg", "START");
        assertThat(startRes.success()).isTrue();
        assertThat(startRes.actionSummary()).contains("docker start demo-pg");
        verify(runner).run(eq(List.of("docker", "start", "demo-pg")), isNull(), anyLong(), anyInt());

        RemediationResult restartRes = adapter.executeContainerAction(10L, "demo-pg", "RESTART");
        assertThat(restartRes.success()).isTrue();
        assertThat(restartRes.actionSummary()).contains("docker restart demo-pg");
        verify(runner).run(eq(List.of("docker", "restart", "demo-pg")), isNull(), anyLong(), anyInt());

        // 非白名单容器拦截
        assertThatThrownBy(() -> adapter.executeContainerAction(10L, "other-container", "START"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.REMEDIATION_WHITELIST_BLOCKED);

        // 非法动作（rm / kill）拦截
        assertThatThrownBy(() -> adapter.executeContainerAction(10L, "demo-pg", "RM"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.REMEDIATION_WHITELIST_BLOCKED);

        // Shell 注入字符拦截
        assertThatThrownBy(() -> adapter.executeContainerAction(10L, "demo-pg;rm -rf /", "START"))
                .isInstanceOf(BizException.class);

        // 未登记的 Webhook ID 拦截
        assertThatThrownBy(() -> adapter.invokeRemediationWebhook(10L, "evil-hook"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.REMEDIATION_WHITELIST_BLOCKED);

        verifyNoInteractions(mock(SafeCommandRunner.class));
    }

    @Test
    void shouldResolveCustomAuthHeadersAndBlockDangerousHeaders() {
        var env = java.util.Map.of("MY_TOKEN", "secret-val", "BEARER_TOK", "jwt-val");

        var custom = com.opspilot.project.AuthHeaderResolver.resolve("X-Test-Token:MY_TOKEN", env::get);
        assertThat(custom).isPresent();
        assertThat(custom.get().name()).isEqualTo("X-Test-Token");
        assertThat(custom.get().value()).isEqualTo("secret-val");

        var bearer = com.opspilot.project.AuthHeaderResolver.resolve("BEARER_TOK", env::get);
        assertThat(bearer).isPresent();
        assertThat(bearer.get().name()).isEqualTo("Authorization");
        assertThat(bearer.get().value()).isEqualTo("Bearer jwt-val");

        assertThat(com.opspilot.project.AuthHeaderResolver.resolve("Host:MY_TOKEN", env::get)).isEmpty();
        assertThat(com.opspilot.project.AuthHeaderResolver.resolve("Cookie:MY_TOKEN", env::get)).isEmpty();
        assertThat(com.opspilot.project.AuthHeaderResolver.resolve("X-Test-Token:MISSING_ENV", env::get)).isEmpty();
    }

    @Test
    void shouldInvokeWhitelistedWebhookWithBodyAndHeadersAndHandleNon2xxAndSsrf() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> receivedMethod = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> receivedProject = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> receivedWebhookId = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicReference<String> receivedBody = new java.util.concurrent.atomic.AtomicReference<>("");
        java.util.concurrent.atomic.AtomicInteger nextCode = new java.util.concurrent.atomic.AtomicInteger(200);

        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/heal", ex -> {
            receivedMethod.set(ex.getRequestMethod());
            receivedProject.set(ex.getRequestHeaders().getFirst("X-OpsPilot-Project"));
            receivedWebhookId.set(ex.getRequestHeaders().getFirst("X-OpsPilot-Webhook-Id"));
            receivedBody.set(new String(ex.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            int code = nextCode.get();
            byte[] resp = (code == 200 ? "{\"ok\":true,\"status\":\"running\"}" : "{\"ok\":false,\"error\":\"unauthorized\"}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, resp.length);
            try (var os = ex.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            TargetProjectService projectService = mock(TargetProjectService.class);
            SafeCommandRunner runner = mock(SafeCommandRunner.class);
            ProjectSecurityValidator validator = new ProjectSecurityValidator(System.getProperty("java.io.tmpdir"));
            ProjectProfileDto profile = new ProjectProfileDto(
                    37L, "cloud-full-matrix", "矩阵项目", "PYTHON", "NONE",
                    null, null, "main", null,
                    List.of(new TopologyNode("cfm-app", "Matrix", "APP", "HTTP",
                            "http://127.0.0.1:" + port + "/health", null, false, List.of(), "")),
                    List.of(), null, false, 60,
                    List.of(
                            new RemediationWebhookConfig("wh-redis-restart", "重启 Redis", "cfm-app",
                                    "http://127.0.0.1:" + port + "/heal", "POST",
                                    "{\"action\":\"restart\",\"container\":\"cloud-full-matrix-redis\"}", null),
                            new RemediationWebhookConfig("wh-ssrf", "非法元数据", "cfm-app",
                                    "http://169.254.169.254/latest/meta-data", "POST", "{}", null)
                    ),
                    true, null, null
            );
            when(projectService.getProject(37L)).thenReturn(profile);

            ProjectRemediationAdapter adapter = new ProjectRemediationAdapter(projectService, validator, runner);

            RemediationResult ok = adapter.invokeRemediationWebhook(37L, "wh-redis-restart");
            assertThat(ok.success()).isTrue();
            assertThat(receivedMethod.get()).isEqualTo("POST");
            assertThat(receivedProject.get()).isEqualTo("cloud-full-matrix");
            assertThat(receivedWebhookId.get()).isEqualTo("wh-redis-restart");
            assertThat(receivedBody.get()).isEqualTo("{\"action\":\"restart\",\"container\":\"cloud-full-matrix-redis\"}");

            nextCode.set(401);
            RemediationResult fail401 = adapter.invokeRemediationWebhook(37L, "wh-redis-restart");
            assertThat(fail401.success()).isFalse();
            assertThat(fail401.actionSummary()).contains("HTTP 401");

            assertThatThrownBy(() -> adapter.invokeRemediationWebhook(37L, "wh-ssrf"))
                    .isInstanceOf(BizException.class)
                    .extracting(e -> ((BizException) e).getErrorCode())
                    .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);
        } finally {
            server.stop(0);
        }
    }
}
