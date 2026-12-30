package com.opspilot.project;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.project.ProjectOnboardingService.DockerContainerRow;
import com.opspilot.project.TargetProjectModels.LocalDiscoveryResponse;
import com.opspilot.project.TargetProjectModels.UrlProbePathResult;
import com.opspilot.project.TargetProjectModels.UrlProbeResponse;
import com.opspilot.project.probe.SafeCommandRunner;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * v1.14.0 接入门槛改造单元测试：
 * 1. Docker 容器输出解析与降级；
 * 2. 粘贴地址智能探测（健康 / 指标 / 日志 / 401 鉴权提示 / HTML 误判拦截 / 不可达指引 / SSRF 防护）。
 */
class ProjectOnboardingServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ProjectSecurityValidator securityValidator = new ProjectSecurityValidator(List.of());

    @Test
    void parseDockerPsOutputShouldExtractPublishedPortsAndIgnoreBadLines() {
        String raw = """
                orders-api|python:3.12-slim|0.0.0.0:18080->8080/tcp, [::]:18080->8080/tcp|running
                orders-redis|redis:7-alpine|127.0.0.1:16379->6379/tcp|running
                stopped-worker|alpine:3.19||exited
                internal-only|busybox|6379/tcp|running
                malformed-line
                """;

        List<DockerContainerRow> rows = ProjectOnboardingService.parseDockerPsOutput(raw);

        assertThat(rows).hasSize(4);
        assertThat(rows.get(0).name()).isEqualTo("orders-api");
        assertThat(rows.get(0).hostPorts()).containsExactly(18080);
        assertThat(rows.get(1).name()).isEqualTo("orders-redis");
        assertThat(rows.get(1).hostPorts()).containsExactly(16379);
        assertThat(rows.get(2).state()).isEqualTo("exited");
        assertThat(rows.get(3).hostPorts()).isEmpty();
    }

    @Test
    void normalizeProbeInputShouldPrependHttpOnlyForBareHostPort() {
        assertThat(ProjectOnboardingService.normalizeProbeInput("127.0.0.1:18080"))
                .isEqualTo("http://127.0.0.1:18080");
        assertThat(ProjectOnboardingService.normalizeProbeInput("api.example.com/health"))
                .isEqualTo("http://api.example.com/health");
        assertThat(ProjectOnboardingService.normalizeProbeInput("https://example.com:8443"))
                .isEqualTo("https://example.com:8443");
        assertThat(ProjectOnboardingService.normalizeProbeInput("file:///etc/passwd"))
                .isEqualTo("file:///etc/passwd");
        assertThatThrownBy(() -> ProjectOnboardingService.normalizeProbeInput("   "))
                .isInstanceOf(BizException.class);
    }

    @Test
    void probeUrlShouldDetectHealthMetricsLogsAndNeverEchoLogBody() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        try {
            server.createContext("/actuator/health", ex -> {
                byte[] body = "{\"status\":\"UP\",\"components\":{\"db\":{\"status\":\"UP\"},\"diskSpace\":{\"status\":\"UP\"}}}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            server.createContext("/actuator/prometheus", ex -> {
                byte[] body = "# HELP jvm_memory_used_bytes Used\n# TYPE jvm_memory_used_bytes gauge\njvm_memory_used_bytes{area=\"heap\"} 12345\n".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/plain; version=0.0.4");
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            server.createContext("/logs/tail", ex -> {
                byte[] body = "INFO started\nERROR secret_token_should_not_echo\n".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/plain");
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            server.start();

            ProjectOnboardingService service = new ProjectOnboardingService(
                    securityValidator, new SafeCommandRunner(), objectMapper);
            UrlProbeResponse res = service.probeUrl("127.0.0.1:" + port);

            assertThat(res.reachable()).isTrue();
            assertThat(res.overallVerdict()).isEqualTo("READY");
            assertThat(res.inferredProjectType()).isEqualTo("JAVA_SPRING");
            assertThat(res.typeConfident()).isTrue();
            assertThat(res.typeConfidence()).isEqualTo("HIGH");
            assertThat(res.detectedSignals()).isNotEmpty();
            assertThat(res.missingItems()).isEmpty();
            assertThat(res.draft()).isNotNull();
            assertThat(res.draft().signalConfig().healthUrl()).endsWith("/actuator/health");
            assertThat(res.draft().signalConfig().metricsUrl()).endsWith("/actuator/prometheus");
            assertThat(res.draft().signalConfig().logsUrl()).endsWith("/logs/tail");
            assertThat(res.draft().logSources()).hasSize(1);
            // 确保探测摘要绝不回显日志正文
            String allSummaries = res.probedPaths().stream()
                    .map(UrlProbePathResult::summary)
                    .reduce("", (a, b) -> a + "\n" + b);
            assertThat(allSummaries).doesNotContain("secret_token_should_not_echo");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void probeUrlShouldFlagHtmlPagesAndAuthRequiredLogs() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        try {
            server.createContext("/", ex -> {
                byte[] body = "<!DOCTYPE html><html><body>SPA</body></html>".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "text/html");
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            server.createContext("/logs/tail", ex -> {
                byte[] body = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(401, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            server.start();

            ProjectOnboardingService service = new ProjectOnboardingService(
                    securityValidator, new SafeCommandRunner(), objectMapper);
            UrlProbeResponse res = service.probeUrl("http://127.0.0.1:" + port);

            assertThat(res.reachable()).isTrue();
            assertThat(res.overallVerdict()).isEqualTo("PARTIAL");
            assertThat(res.probedPaths()).anyMatch(p -> pathContains(p, "/logs/tail") && p.authRequired());
            assertThat(res.probedPaths()).allMatch(p -> !p.matched());
            assertThat(res.missingItems()).anyMatch(s -> s.contains("健康检查"));
            assertThat(res.missingItems()).anyMatch(s -> s.contains("鉴权") || s.contains("令牌"));
            assertThat(res.draft().logSources()).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void probeUrlShouldReportUnreachableAndBlockSsrf() throws Exception {
        int unusedPort;
        try (ServerSocket ss = new ServerSocket(0)) {
            unusedPort = ss.getLocalPort();
        }

        ProjectOnboardingService service = new ProjectOnboardingService(
                securityValidator, new SafeCommandRunner(), objectMapper);

        UrlProbeResponse unreachable = service.probeUrl("http://127.0.0.1:" + unusedPort);
        assertThat(unreachable.reachable()).isFalse();
        assertThat(unreachable.overallVerdict()).isEqualTo("UNREACHABLE");
        assertThat(unreachable.draft()).isNull();
        assertThat(unreachable.suggestions()).anyMatch(s -> s.contains("host.docker.internal"));

        for (String blocked : List.of("file:///etc/passwd", "http://169.254.169.254/latest/meta-data/")) {
            assertThatThrownBy(() -> service.probeUrl(blocked))
                    .isInstanceOf(BizException.class)
                    .extracting(e -> ((BizException) e).getErrorCode())
                    .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);
        }
    }

    @Test
    void discoverLocalShouldParseDockerAndFallbackGracefully() {
        SafeCommandRunner fakeDockerOk = new SafeCommandRunner() {
            @Override
            public CommandOutput run(List<String> args, Path workingDir, long timeoutMs, int maxBytes, Map<String, String> extraEnv) {
                return new CommandOutput(0, false,
                        "opspilot-backend|opspilot-backend:1.13.0|127.0.0.1:8080->8080/tcp|running\n"
                                + "my-shop-api|python:3.12-slim|0.0.0.0:18999->8000/tcp|running\n",
                        null);
            }
        };
        ProjectOnboardingService withDocker = new ProjectOnboardingService(
                securityValidator, fakeDockerOk, objectMapper);
        LocalDiscoveryResponse dockerRes = withDocker.discoverLocal();
        assertThat(dockerRes.dockerAvailable()).isTrue();
        assertThat(dockerRes.candidates()).anyMatch(c -> "my-shop-api".equals(c.containerName()) && !c.isSelf() && "PYTHON".equals(c.projectType()));
        assertThat(dockerRes.candidates()).anyMatch(c -> "opspilot-backend".equals(c.containerName()) && c.isSelf());

        SafeCommandRunner fakeDockerMissing = new SafeCommandRunner() {
            @Override
            public CommandOutput run(List<String> args, Path workingDir, long timeoutMs, int maxBytes, Map<String, String> extraEnv) {
                return new CommandOutput(-1, false, "", "无法启动命令: docker");
            }
        };
        ProjectOnboardingService noDocker = new ProjectOnboardingService(
                securityValidator, fakeDockerMissing, objectMapper);
        LocalDiscoveryResponse fallbackRes = noDocker.discoverLocal();
        assertThat(fallbackRes.dockerAvailable()).isFalse();
        assertThat(fallbackRes.dockerNote()).contains("Docker");
    }

    @Test
    void probeUrlShouldIgnoreCatchAllOkResponses() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        try {
            server.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                byte[] body;
                if ("/health".equals(path)) {
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    body = "{\"status\":\"UP\",\"service\":\"demo\"}".getBytes(StandardCharsets.UTF_8);
                } else if ("/metrics".equals(path)) {
                    body = "http_requests_total{service=\"demo\"} 42\n".getBytes(StandardCharsets.UTF_8);
                } else {
                    body = "ok".getBytes(StandardCharsets.UTF_8);
                }
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            server.start();

            ProjectOnboardingService service = new ProjectOnboardingService(
                    securityValidator, new SafeCommandRunner(), objectMapper);
            UrlProbeResponse res = service.probeUrl("http://127.0.0.1:" + port);

            assertThat(res.reachable()).isTrue();
            assertThat(res.overallVerdict()).isEqualTo("READY");
            assertThat(res.inferredProjectType()).isEqualTo("GENERIC");
            assertThat(res.typeConfident()).isFalse();
            assertThat(res.typeConfidence()).isEqualTo("UNCERTAIN");
            assertThat(res.typeReason()).contains("判不准");
            List<String> matched = res.probedPaths().stream()
                    .filter(UrlProbePathResult::matched)
                    .map(UrlProbePathResult::url)
                    .toList();
            assertThat(matched).containsExactly(
                    "http://127.0.0.1:" + port + "/health",
                    "http://127.0.0.1:" + port + "/metrics"
            );
            assertThat(res.missingItems()).anyMatch(s -> s.contains("日志"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void probeUrlShouldIdentifyFastApiViaDocsOpenApiAndServerHeader() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        try {
            server.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                ex.getResponseHeaders().add("Server", "uvicorn");
                byte[] body;
                int code = 200;
                if ("/health".equals(path)) {
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    body = "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8);
                } else if ("/docs".equals(path)) {
                    ex.getResponseHeaders().add("Content-Type", "text/html");
                    body = "<!DOCTYPE html><html><head><title>Demo - Swagger UI</title></head><body>fastapi swagger-ui /openapi.json</body></html>".getBytes(StandardCharsets.UTF_8);
                } else if ("/openapi.json".equals(path)) {
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    body = "{\"openapi\":\"3.1.0\",\"paths\":{},\"components\":{\"schemas\":{\"HTTPValidationError\":{}}}}".getBytes(StandardCharsets.UTF_8);
                } else {
                    code = 404;
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    body = "{\"detail\":\"Not Found\"}".getBytes(StandardCharsets.UTF_8);
                }
                ex.sendResponseHeaders(code, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            server.start();

            ProjectOnboardingService service = new ProjectOnboardingService(
                    securityValidator, new SafeCommandRunner(), objectMapper);
            UrlProbeResponse res = service.probeUrl("http://127.0.0.1:" + port);

            assertThat(res.reachable()).isTrue();
            assertThat(res.overallVerdict()).isEqualTo("READY");
            assertThat(res.inferredProjectType()).isEqualTo("PYTHON");
            assertThat(res.typeConfident()).isTrue();
            assertThat(res.typeConfidence()).isEqualTo("HIGH");
            assertThat(res.detectedSignals()).anyMatch(s -> s.contains("FastAPI"));
            assertThat(res.draft().signalConfig().healthUrl()).endsWith("/health");
            assertThat(res.draft().signalConfig().metricsUrl()).isNull();
            assertThat(res.draft().signalConfig().logsUrl()).isNull();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void probeUrlShouldIdentifyNodeExpressAndGoAndDetectAuthMetrics() throws Exception {
        HttpServer nodeSrv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int nodePort = nodeSrv.getAddress().getPort();
        HttpServer goSrv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int goPort = goSrv.getAddress().getPort();
        try {
            nodeSrv.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                ex.getResponseHeaders().add("X-Powered-By", "Express");
                int code = 200;
                byte[] body;
                if ("/health".equals(path)) {
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    body = "{\"status\":\"ok\",\"uptime\":123.4}".getBytes(StandardCharsets.UTF_8);
                } else if ("/metrics".equals(path)) {
                    code = 403;
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    body = "{\"error\":\"forbidden\"}".getBytes(StandardCharsets.UTF_8);
                } else {
                    code = 404;
                    ex.getResponseHeaders().add("Content-Type", "text/html");
                    body = ("<!DOCTYPE html><html><body><pre>Cannot GET " + path + "</pre></body></html>").getBytes(StandardCharsets.UTF_8);
                }
                ex.sendResponseHeaders(code, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            nodeSrv.start();

            goSrv.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                int code = 200;
                byte[] body;
                if ("/healthz".equals(path)) {
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    body = "{\"status\":\"UP\"}".getBytes(StandardCharsets.UTF_8);
                } else if ("/metrics".equals(path)) {
                    ex.getResponseHeaders().add("Content-Type", "text/plain");
                    body = "# TYPE go_goroutines gauge\ngo_goroutines 18\n".getBytes(StandardCharsets.UTF_8);
                } else {
                    code = 404;
                    ex.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
                    body = "404 page not found\n".getBytes(StandardCharsets.UTF_8);
                }
                ex.sendResponseHeaders(code, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            goSrv.start();

            ProjectOnboardingService service = new ProjectOnboardingService(
                    securityValidator, new SafeCommandRunner(), objectMapper);

            UrlProbeResponse nodeRes = service.probeUrl("http://127.0.0.1:" + nodePort);
            assertThat(nodeRes.inferredProjectType()).isEqualTo("NODE");
            assertThat(nodeRes.typeConfident()).isTrue();
            assertThat(nodeRes.typeConfidence()).isEqualTo("HIGH");
            assertThat(nodeRes.missingItems()).anyMatch(s -> s.contains("监控指标接口需要访问令牌"));

            UrlProbeResponse goRes = service.probeUrl("http://127.0.0.1:" + goPort);
            assertThat(goRes.inferredProjectType()).isEqualTo("GO");
            assertThat(goRes.typeConfident()).isTrue();
            assertThat(goRes.typeConfidence()).isEqualTo("HIGH");
            assertThat(goRes.draft().signalConfig().healthUrl()).endsWith("/healthz");
            assertThat(goRes.draft().signalConfig().metricsUrl()).endsWith("/metrics");
        } finally {
            nodeSrv.stop(0);
            goSrv.stop(0);
        }
    }

    @Test
    void fingerprintShouldStayUncertainOnConflictingOrGenericSignalsAndProtectHeaders() {
        var conflicting = OnboardingFrameworkFingerprint.decide(true, List.of(
                new OnboardingFrameworkFingerprint.SignalSample(
                        "CANARY", "/__opspilot_probe_404_check__", 404, "text/html",
                        Map.of("x-powered-by", "Express"),
                        "<html><body>Whitelabel Error Page</body></html>")
        ));
        assertThat(conflicting.confident()).isFalse();
        assertThat(conflicting.projectType()).isEqualTo("GENERIC");
        assertThat(conflicting.confidence()).isEqualTo("UNCERTAIN");
        assertThat(conflicting.reason()).contains("多种框架特征").contains("判不准");

        var springProtected = OnboardingFrameworkFingerprint.decide(true, List.of(
                new OnboardingFrameworkFingerprint.SignalSample(
                        "FINGERPRINT", "/actuator", 401, "application/json",
                        Map.of("x-application-context", "orders:prod"),
                        "{\"error\":\"unauthorized\"}")
        ));
        assertThat(springProtected.confident()).isTrue();
        assertThat(springProtected.projectType()).isEqualTo("JAVA_SPRING");

        var pyStdlib = OnboardingFrameworkFingerprint.decide(true, List.of(
                new OnboardingFrameworkFingerprint.SignalSample(
                        "HEALTH", "/health", 200, "application/json",
                        Map.of("server", "BaseHTTP/0.6 Python/3.12.16"),
                        "{\"status\":\"UP\",\"service\":\"demo\"}")
        ));
        assertThat(pyStdlib.confident()).isTrue();
        assertThat(pyStdlib.projectType()).isEqualTo("PYTHON");

        var safeHeaders = OnboardingFrameworkFingerprint.extractSafeHeaders(
                java.net.http.HttpHeaders.of(
                        Map.of(
                                "Server", List.of("uvicorn"),
                                "Authorization", List.of("Bearer secret-should-drop"),
                                "Set-Cookie", List.of("session=secret-should-drop")
                        ),
                        (k, v) -> true
                )
        );
        assertThat(safeHeaders).containsOnlyKeys("server");
    }

    @Test
    void probeUrlShouldRejectCatchAll200JsonAndSameRootLogsAndDefaultAccept4xxFalse() throws Exception {
        HttpServer catchAllJson = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int jsonPort = catchAllJson.getAddress().getPort();
        HttpServer fakeHome = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int homePort = fakeHome.getAddress().getPort();
        try {
            catchAllJson.createContext("/", ex -> {
                byte[] body = "{\"service\":\"spa\",\"ok\":true,\"message\":\"hello\"}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            catchAllJson.start();

            fakeHome.createContext("/", ex -> {
                String path = ex.getRequestURI().getPath();
                int code = 404;
                byte[] body = "{\"detail\":\"Not Found\"}".getBytes(StandardCharsets.UTF_8);
                if ("/".equals(path) || "/actuator/health".equals(path) || "/health".equals(path) || "/logs/tail".equals(path)) {
                    code = 200;
                    body = "{\"page\":\"home\",\"routes\":[\"/health\"]}".getBytes(StandardCharsets.UTF_8);
                }
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(code, body.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(body);
                }
            });
            fakeHome.start();

            ProjectOnboardingService service = new ProjectOnboardingService(
                    securityValidator, new SafeCommandRunner(), objectMapper);

            UrlProbeResponse catchRes = service.probeUrl("http://127.0.0.1:" + jsonPort);
            assertThat(catchRes.reachable()).isTrue();
            assertThat(catchRes.overallVerdict()).isEqualTo("PARTIAL");
            assertThat(catchRes.probedPaths()).allMatch(p -> !p.matched());
            assertThat(catchRes.draft().signalConfig().healthUrl()).isNull();
            assertThat(catchRes.draft().signalConfig().logsUrl()).isNull();
            assertThat(catchRes.draft().topology()).hasSize(1);
            assertThat(catchRes.draft().topology().get(0).accept4xxAsAlive()).isFalse();

            UrlProbeResponse homeRes = service.probeUrl("http://127.0.0.1:" + homePort);
            assertThat(homeRes.reachable()).isTrue();
            assertThat(homeRes.overallVerdict()).isEqualTo("PARTIAL");
            assertThat(homeRes.probedPaths()).allMatch(p -> !p.matched());
            assertThat(homeRes.draft().topology().get(0).accept4xxAsAlive()).isFalse();
        } finally {
            catchAllJson.stop(0);
            fakeHome.stop(0);
        }
    }

    private static boolean pathContains(UrlProbePathResult p, String token) {
        return p.url() != null && p.url().contains(token);
    }
}
