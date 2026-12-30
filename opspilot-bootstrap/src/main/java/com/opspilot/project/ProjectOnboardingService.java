package com.opspilot.project;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.project.OnboardingFrameworkFingerprint.SignalSample;
import com.opspilot.project.OnboardingFrameworkFingerprint.TypeDecision;
import com.opspilot.project.TargetProjectModels.LocalDiscoveredService;
import com.opspilot.project.TargetProjectModels.LocalDiscoveryResponse;
import com.opspilot.project.TargetProjectModels.LogSourceConfig;
import com.opspilot.project.TargetProjectModels.SignalConfig;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import com.opspilot.project.TargetProjectModels.UrlProbeDraft;
import com.opspilot.project.TargetProjectModels.UrlProbePathResult;
import com.opspilot.project.TargetProjectModels.UrlProbeResponse;
import com.opspilot.project.probe.SafeCommandRunner;
import com.opspilot.project.probe.SafeCommandRunner.CommandOutput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 接入降门槛服务（v1.14.0）：
 * 1. 本地自动发现：扫描本机 Docker 容器（若可用）与常用服务端口，产出零填写候选清单；
 * 2. 粘贴地址智能探测：仅凭一个服务地址试探常见健康/指标/日志路径，如实返回探到了什么、缺什么、怎么补。
 */
@Service
public class ProjectOnboardingService {

    private static final Logger log = LoggerFactory.getLogger(ProjectOnboardingService.class);
    private static final int MAX_PROBE_BODY_BYTES = 32 * 1024;
    private static final Pattern BARE_HOST_PORT_PATTERN = Pattern.compile(
            "^[a-zA-Z0-9][a-zA-Z0-9._-]*(?::\\d{1,5})?(?:/[^\\s]*)?$");
    private static final Pattern DOCKER_HOST_PORT_PATTERN = Pattern.compile(
            "(?:[0-9a-fA-F.:*\\[\\]]+:)?(\\d{1,5})->(\\d{1,5})/(?:tcp|udp)");
    private static final Pattern PROM_METRIC_LINE_PATTERN = Pattern.compile(
            "(?m)^(?:# (?:HELP|TYPE) [a-zA-Z_:][a-zA-Z0-9_:]*|[a-zA-Z_:][a-zA-Z0-9_:]*(\\{[^}\\n]*})?\\s+-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)");
    private static final Pattern PLAIN_HEALTH_PATTERN = Pattern.compile("(?i)^(ok|up|healthy|pong|alive)$");

    private static final List<PortSpec> COMMON_PORTS = List.of(
            new PortSpec(18080, "APP", "HTTP", "HTTP 服务 (:18080)"),
            new PortSpec(8080, "APP", "HTTP", "Web/API 服务 (:8080)"),
            new PortSpec(8081, "APP", "HTTP", "Web/API 服务 (:8081)"),
            new PortSpec(8088, "APP", "HTTP", "Web/API 服务 (:8088)"),
            new PortSpec(9090, "APP", "HTTP", "应用服务 (:9090)"),
            new PortSpec(9000, "APP", "HTTP", "应用服务 (:9000)"),
            new PortSpec(3000, "APP", "HTTP", "Node/前端服务 (:3000)"),
            new PortSpec(3001, "APP", "HTTP", "Node/API 服务 (:3001)"),
            new PortSpec(4000, "APP", "HTTP", "API 服务 (:4000)"),
            new PortSpec(5000, "APP", "HTTP", "Python/Web 服务 (:5000)"),
            new PortSpec(8000, "APP", "HTTP", "Python/API 服务 (:8000)"),
            new PortSpec(8001, "APP", "HTTP", "API 服务 (:8001)"),
            new PortSpec(7474, "DB", "HTTP", "Neo4j 图数据库 (:7474)"),
            new PortSpec(18088, "APP", "HTTP", "Web 入口 (:18088)"),
            new PortSpec(3306, "DB", "TCP", "MySQL (:3306)"),
            new PortSpec(13306, "DB", "TCP", "MySQL (:13306)"),
            new PortSpec(5432, "DB", "TCP", "PostgreSQL (:5432)"),
            new PortSpec(15432, "DB", "TCP", "PostgreSQL (:15432)"),
            new PortSpec(6379, "REDIS", "TCP", "Redis (:6379)"),
            new PortSpec(16379, "REDIS", "TCP", "Redis (:16379)"),
            new PortSpec(9876, "MQ", "TCP", "RocketMQ (:9876)"),
            new PortSpec(27017, "DB", "TCP", "MongoDB (:27017)"),
            new PortSpec(5672, "MQ", "TCP", "RabbitMQ (:5672)"),
            new PortSpec(9092, "MQ", "TCP", "Kafka (:9092)"),
            new PortSpec(9200, "DB", "HTTP", "Elasticsearch (:9200)")
    );

    private static final List<ProbePathSpec> STANDARD_PROBE_PATHS = List.of(
            new ProbePathSpec("HEALTH", "/actuator/health"),
            new ProbePathSpec("HEALTH", "/health"),
            new ProbePathSpec("HEALTH", "/healthz"),
            new ProbePathSpec("HEALTH", "/ready"),
            new ProbePathSpec("HEALTH", "/readyz"),
            new ProbePathSpec("HEALTH", "/api/health"),
            new ProbePathSpec("HEALTH", "/livez"),
            new ProbePathSpec("HEALTH", "/ping"),
            new ProbePathSpec("METRICS", "/actuator/prometheus"),
            new ProbePathSpec("METRICS", "/metrics"),
            new ProbePathSpec("METRICS", "/prometheus"),
            new ProbePathSpec("LOGS", "/logs/tail"),
            new ProbePathSpec("LOGS", "/logs"),
            new ProbePathSpec("LOGS", "/api/logs"),
            new ProbePathSpec("FINGERPRINT", "/actuator"),
            new ProbePathSpec("FINGERPRINT", "/actuator/info"),
            new ProbePathSpec("FINGERPRINT", "/openapi.json"),
            new ProbePathSpec("FINGERPRINT", "/docs"),
            new ProbePathSpec("ROOT", "/")
    );

    private final ProjectSecurityValidator securityValidator;
    private final SafeCommandRunner commandRunner;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final ExecutorService executor;

    record PortSpec(int port, String domain, String protocol, String label) {
    }

    record ProbePathSpec(String kind, String path) {
    }

    record DockerContainerRow(String name, String image, List<Integer> hostPorts, String state) {
    }

    private record RawHttpResult(
            int statusCode,
            String contentType,
            Map<String, String> headers,
            String body,
            long latencyMs,
            String error) {
        String serverHeader() {
            return headers == null ? "" : headers.getOrDefault("server", "");
        }
    }

    @Autowired
    public ProjectOnboardingService(
            ProjectSecurityValidator securityValidator,
            SafeCommandRunner commandRunner,
            ObjectMapper objectMapper) {
        this.securityValidator = securityValidator;
        this.commandRunner = commandRunner;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(1500))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        this.executor = Executors.newFixedThreadPool(16, r -> {
            Thread t = new Thread(r, "ops-onboarding-probe");
            t.setDaemon(true);
            return t;
        });
    }

    public LocalDiscoveryResponse discoverLocal() {
        List<String> scannedHosts = resolveScanHosts();
        String preferHost = scannedHosts.contains("host.docker.internal") ? "host.docker.internal" : "127.0.0.1";

        boolean dockerAvailable = false;
        String dockerNote;
        Map<String, LocalDiscoveredService> candidateMap = new LinkedHashMap<>();

        CommandOutput dockerOut = safeRunDockerPs();
        if (dockerOut != null && dockerOut.isSuccess()) {
            dockerAvailable = true;
            List<DockerContainerRow> rows = parseDockerPsOutput(dockerOut.output());
            for (DockerContainerRow row : rows) {
                if (!"running".equalsIgnoreCase(row.state())) {
                    continue;
                }
                for (int port : row.hostPorts()) {
                    String domain = inferDomain(row.name() + " " + row.image(), port);
                    String protocol = inferProtocol(row.name() + " " + row.image(), domain, port);
                    String endpoint = "HTTP".equals(protocol)
                            ? "http://" + preferHost + ":" + port
                            : preferHost + ":" + port;
                    boolean isSelf = isOpsPilotContainerName(row.name());
                    String key = "docker:" + port + ":" + row.name();
                    candidateMap.putIfAbsent(key, new LocalDiscoveredService(
                            "docker-" + sanitizeKey(row.name()) + "-" + port,
                            "DOCKER",
                            row.name() + " (:" + port + ")",
                            sanitizeKey(row.name()),
                            row.name(),
                            row.image(),
                            domain,
                            protocol,
                            endpoint,
                            port,
                            false,
                            null,
                            false,
                            null,
                            inferProjectType(row.image(), null, null),
                            isSelf,
                            isSelf ? "OpsPilot 自身组件（无需接入）" : "运行中的 Docker 容器"
                    ));
                }
            }
            dockerNote = candidateMap.isEmpty()
                    ? "已扫描本机 Docker，暂未发现对外映射端口的运行中容器；同时扫描常用端口。"
                    : "已扫描本机 Docker 容器并结合常用端口探测。";
        } else {
            dockerNote = "当前后端运行环境无法直接调用 Docker（容器内未挂载 docker.sock 或未安装 docker CLI），已自动改为探测常用服务端口；云端或远端服务建议使用「自动识别」。";
        }

        // 并发探测常用端口（host.docker.internal + 127.0.0.1），只补入 Docker 未覆盖的端口
        Set<Integer> coveredPorts = new LinkedHashSet<>();
        for (LocalDiscoveredService s : candidateMap.values()) {
            coveredPorts.add(s.port());
        }

        List<CompletableFuture<LocalDiscoveredService>> futures = new ArrayList<>();
        for (PortSpec spec : COMMON_PORTS) {
            if (coveredPorts.contains(spec.port())) {
                continue;
            }
            futures.add(CompletableFuture.supplyAsync(() -> probeCommonPort(spec, scannedHosts), executor));
        }

        for (CompletableFuture<LocalDiscoveredService> f : futures) {
            LocalDiscoveredService found = f.join();
            if (found != null) {
                candidateMap.putIfAbsent("port:" + found.port(), found);
            }
        }

        // 对 Docker 发现的非自身 HTTP 服务也快速探查 health/metrics（最多并发，超时短）
        List<CompletableFuture<LocalDiscoveredService>> enrichFutures = candidateMap.values().stream()
                .map(item -> CompletableFuture.supplyAsync(() -> enrichHttpHints(item), executor))
                .toList();

        List<LocalDiscoveredService> candidates = enrichFutures.stream()
                .map(CompletableFuture::join)
                .sorted(Comparator
                        .comparing(LocalDiscoveredService::isSelf)
                        .thenComparing(s -> !s.healthFound())
                        .thenComparing(s -> !"APP".equals(s.domain()))
                        .thenComparingInt(LocalDiscoveredService::port))
                .toList();

        return new LocalDiscoveryResponse(dockerAvailable, dockerNote, scannedHosts, candidates);
    }

    public UrlProbeResponse probeUrl(String rawInput) {
        String inputTrimmed = rawInput == null ? "" : rawInput.trim();
        String normalized = normalizeProbeInput(inputTrimmed);
        URI targetUri = securityValidator.validateRemoteHttpUrl(normalized, "服务地址");

        String scheme = targetUri.getScheme().toLowerCase(Locale.ROOT);
        String host = targetUri.getHost();
        int port = targetUri.getPort();
        String baseUrl = scheme + "://" + (host.contains(":") ? "[" + host + "]" : host) + (port > 0 ? ":" + port : "");

        Map<String, ProbePathSpec> pathsToProbe = new LinkedHashMap<>();
        String inputPath = targetUri.getPath() == null ? "" : targetUri.getPath().trim();
        if (!inputPath.isEmpty() && !"/".equals(inputPath)) {
            String full = baseUrl + inputPath + (targetUri.getRawQuery() != null ? "?" + targetUri.getRawQuery() : "");
            pathsToProbe.put(full, new ProbePathSpec(inferKindFromPath(inputPath), inputPath));
        }
        for (ProbePathSpec spec : STANDARD_PROBE_PATHS) {
            String full = baseUrl + spec.path();
            pathsToProbe.putIfAbsent(full, spec);
        }

        // 兜底路由检测：同时探测随机不存在路径与首页 /，防止 catch-all 200 / SPA 误判为真实监控接口
        String canaryPath = "/__opspilot_probe_404_check__";
        String canaryUrl = baseUrl + canaryPath;
        String rootUrl = baseUrl + "/";
        securityValidator.validateRemoteHttpUrl(canaryUrl, "探测地址");
        securityValidator.validateRemoteHttpUrl(rootUrl, "探测地址");
        CompletableFuture<RawHttpResult> canaryFuture = CompletableFuture.supplyAsync(() -> doHttpGet(canaryUrl, 1000), executor);
        CompletableFuture<RawHttpResult> rootFuture = CompletableFuture.supplyAsync(() -> doHttpGet(rootUrl, 1500), executor);
        RawHttpResult canaryRaw = canaryFuture.join();
        RawHttpResult rootRaw = rootFuture.join();
        String canaryBody = (canaryRaw.statusCode() >= 200 && canaryRaw.statusCode() < 300 && canaryRaw.body() != null)
                ? canaryRaw.body().strip()
                : null;
        String rootBody = (rootRaw.statusCode() >= 200 && rootRaw.statusCode() < 300 && rootRaw.body() != null)
                ? rootRaw.body().strip()
                : null;

        // SSRF 校验每一个派生探测地址
        List<Map.Entry<String, ProbePathSpec>> validatedEntries = new ArrayList<>();
        for (Map.Entry<String, ProbePathSpec> entry : pathsToProbe.entrySet()) {
            securityValidator.validateRemoteHttpUrl(entry.getKey(), "探测地址");
            validatedEntries.add(entry);
        }

        List<CompletableFuture<ProbeEvaluation>> futures = validatedEntries.stream()
                .map(entry -> CompletableFuture.supplyAsync(() -> {
                    if (entry.getKey().equals(rootUrl) && "ROOT".equals(entry.getValue().kind())) {
                        return evaluateRawProbePath(entry.getKey(), entry.getValue(), rootRaw, canaryBody, null);
                    }
                    return evaluateProbePath(entry.getKey(), entry.getValue(), canaryBody, rootBody);
                }, executor))
                .toList();

        List<ProbeEvaluation> evals = futures.stream().map(CompletableFuture::join).toList();
        List<UrlProbePathResult> results = evals.stream().map(ProbeEvaluation::result).toList();

        boolean reachable = results.stream().anyMatch(r -> r.httpStatus() > 0) || canaryRaw.statusCode() > 0;
        UrlProbePathResult bestHealth = results.stream()
                .filter(r -> "HEALTH".equals(r.kind()) && r.matched())
                .findFirst()
                .orElse(null);
        UrlProbePathResult bestMetrics = results.stream()
                .filter(r -> "METRICS".equals(r.kind()) && r.matched())
                .findFirst()
                .orElse(null);
        UrlProbePathResult bestLogs = results.stream()
                .filter(r -> "LOGS".equals(r.kind()) && r.matched())
                .findFirst()
                .orElse(null);
        boolean logsAuthRequired = results.stream()
                .anyMatch(r -> "LOGS".equals(r.kind()) && r.authRequired());
        boolean healthAuthRequired = results.stream()
                .anyMatch(r -> "HEALTH".equals(r.kind()) && r.authRequired());
        boolean metricsAuthRequired = results.stream()
                .anyMatch(r -> "METRICS".equals(r.kind()) && r.authRequired());
        boolean actuatorAuthRequired = results.stream()
                .anyMatch(r -> r.url().toLowerCase(Locale.ROOT).contains("/actuator") && r.authRequired());
        boolean nonStandardCustomHit = results.stream()
                .anyMatch(r -> "CUSTOM".equals(r.kind()) && r.httpStatus() >= 200 && r.httpStatus() < 300 && !r.htmlPage());

        List<SignalSample> samples = new ArrayList<>();
        if (canaryRaw.statusCode() > 0) {
            samples.add(new SignalSample("CANARY", canaryPath, canaryRaw.statusCode(),
                    canaryRaw.contentType(), canaryRaw.headers(), canaryRaw.body()));
        }
        for (ProbeEvaluation eval : evals) {
            if (eval.sample() != null) {
                samples.add(eval.sample());
            }
        }
        TypeDecision decision = OnboardingFrameworkFingerprint.decide(reachable, samples);
        String inferredType = decision.projectType();

        List<String> missingItems = new ArrayList<>();
        List<String> suggestions = new ArrayList<>();

        if (!reachable) {
            missingItems.add("服务地址当前无法连通（没有收到任何 HTTP 响应）");
            suggestions.add("确认目标服务已启动且端口已放行（防火墙/安全组）。");
            if (isLoopbackHost(host)) {
                suggestions.add("如果 OpsPilot 运行在 Docker 容器里，请把 127.0.0.1 换成 host.docker.internal（宿主机服务）或容器服务名。");
            }
            suggestions.add("确认协议是否正确（http:// 与 https://）。");
        } else {
            if (!decision.confident()) {
                suggestions.add("项目类型暂未确定：请直接在确认卡上选择类型（或点「手动调整」），系统不会替你瞎猜。");
            }
            if (bestHealth == null) {
                if (healthAuthRequired || actuatorAuthRequired) {
                    missingItems.add("健康检查接口需要鉴权（返回 401/403）");
                    suggestions.add("建议放行只读健康检查路径（/health 或 /actuator/health），或点「手动调整」配鉴权头。");
                } else {
                    missingItems.add("未发现标准健康检查接口（已尝试 /actuator/health、/health、/healthz、/ready、/livez、/api/health、/ping）");
                    suggestions.add("建议给服务加上 /health 返回 {\"status\":\"UP\"}（Spring Boot 开启 Actuator 即可暴露 /actuator/health）。");
                }
            }
            if (nonStandardCustomHit && bestHealth == null) {
                suggestions.add("你粘贴的自定义路径有返回但不是标准健康格式；如需用它监测，可点「手动调整」指定。");
            }
            if (bestMetrics == null) {
                if (metricsAuthRequired) {
                    missingItems.add("监控指标接口需要访问令牌（返回 401/403）");
                    suggestions.add("可在「手动调整」中为指标地址配置鉴权，或改用 PUSH 上报到 /api/ingest/prometheus。");
                } else {
                    missingItems.add("未发现监控指标接口（已尝试 /actuator/prometheus、/metrics、/prometheus）");
                    suggestions.add("可选：如需 CPU/内存/连接池/QPS 诊断，建议暴露 Prometheus 格式的 /metrics，或用 PUSH 上报到 /api/ingest/prometheus。");
                }
            }
            if (bestLogs == null) {
                if (logsAuthRequired) {
                    missingItems.add("日志接口需要访问令牌（返回 401/403）");
                    suggestions.add("保护日志接口是好习惯：先点「确认接入」，后续在「手动调整」填上鉴权环境变量即可（如 X-Test-Token:你的环境变量名）。");
                } else {
                    missingItems.add("未发现免鉴权日志接口（已尝试 /logs/tail、/logs、/api/logs）");
                    suggestions.add("可选：如需根异常堆栈定位，建议让服务把错误日志 PUSH 到 /api/ingest/jsonlog（不暴露公网日志端点更安全）。");
                }
            }
        }

        String overallVerdict;
        if (!reachable) {
            overallVerdict = "UNREACHABLE";
        } else if (bestHealth != null) {
            overallVerdict = "READY";
        } else {
            overallVerdict = "PARTIAL";
        }

        UrlProbeDraft draft = reachable
                ? buildDraftFromProbe(
                        inputTrimmed, baseUrl, targetUri, host, port,
                        inferredType, bestHealth, bestMetrics, bestLogs)
                : null;

        return new UrlProbeResponse(
                inputTrimmed,
                baseUrl,
                reachable,
                overallVerdict,
                inferredType,
                decision.confident(),
                decision.confidence(),
                decision.reason(),
                decision.detectedSignals(),
                results,
                missingItems,
                suggestions,
                draft
        );
    }

    private record ProbeEvaluation(UrlProbePathResult result, SignalSample sample) {
    }

    private ProbeEvaluation evaluateProbePath(String url, ProbePathSpec spec, String canaryBody, String rootBody) {
        RawHttpResult raw = doHttpGet(url, 2000);
        return evaluateRawProbePath(url, spec, raw, canaryBody, rootBody);
    }

    private ProbeEvaluation evaluateRawProbePath(String url, ProbePathSpec spec, RawHttpResult raw, String canaryBody, String rootBody) {
        if (raw.error() != null || raw.statusCode() <= 0) {
            return new ProbeEvaluation(
                    new UrlProbePathResult(spec.kind(), url, 0, false, false, false, false, raw.latencyMs(),
                            "连接失败或超时"),
                    null);
        }

        int code = raw.statusCode();
        boolean htmlPage = isHtmlResponse(raw.contentType(), raw.body());
        boolean authRequired = (code == 401 || code == 403);
        String body = raw.body() == null ? "" : raw.body();
        String trimmed = body.strip();
        boolean matchesCanary = canaryBody != null && !canaryBody.isEmpty() && canaryBody.equals(trimmed);
        boolean matchesRoot = rootBody != null && !rootBody.isEmpty() && rootBody.equals(trimmed);
        SignalSample sample = new SignalSample(spec.kind(), spec.path(), code, raw.contentType(), raw.headers(), body);

        if (authRequired) {
            return new ProbeEvaluation(
                    new UrlProbePathResult(spec.kind(), url, code, false, true, false, false, raw.latencyMs(),
                            "HTTP " + code + "（接口存在，需要鉴权令牌）"),
                    sample);
        }

        if ("FINGERPRINT".equals(spec.kind())) {
            String note;
            if (code >= 200 && code < 300 && !matchesCanary) {
                if (spec.path().equals("/openapi.json") && trimmed.startsWith("{") && trimmed.contains("\"openapi\"")) {
                    note = "HTTP " + code + " · 检测到 OpenAPI 描述（仅用于识别类型）";
                } else if (spec.path().equals("/actuator") && trimmed.startsWith("{") && trimmed.contains("\"_links\"")) {
                    note = "HTTP " + code + " · 检测到 Spring Actuator 索引（仅用于识别类型）";
                } else if (spec.path().equals("/docs") && htmlPage) {
                    note = "HTTP " + code + " · 检测到接口文档页（仅用于识别类型）";
                } else {
                    note = "HTTP " + code + "（辅助识别探测）";
                }
            } else {
                note = "HTTP " + code + "（未命中辅助特征）";
            }
            return new ProbeEvaluation(
                    new UrlProbePathResult(spec.kind(), url, code, code >= 200 && code < 400, false, htmlPage, false, raw.latencyMs(), note),
                    sample);
        }

        if (htmlPage) {
            return new ProbeEvaluation(
                    new UrlProbePathResult(spec.kind(), url, code, code < 400, false, true, false, raw.latencyMs(),
                            "HTTP " + code + "（返回了 HTML 页面，不是监控接口）"),
                    sample);
        }

        if ("HEALTH".equals(spec.kind())) {
            if (matchesCanary) {
                return new ProbeEvaluation(
                        new UrlProbePathResult(spec.kind(), url, code, false, false, false, false, raw.latencyMs(),
                                "HTTP " + code + "（返回与不存在路径相同的兜底内容，不是独立健康接口）"),
                        sample);
            }
            String healthStatus = detectHealthStatus(body, code, spec.path());
            if (healthStatus != null) {
                return new ProbeEvaluation(
                        new UrlProbePathResult(spec.kind(), url, code, code >= 200 && code < 400, false, false, true, raw.latencyMs(),
                                "HTTP " + code + " · 识别为健康接口（status=" + healthStatus + "）"),
                        sample);
            }
            return new ProbeEvaluation(
                    new UrlProbePathResult(spec.kind(), url, code, false, false, false, false, raw.latencyMs(),
                            "HTTP " + code + "（未识别到明确的健康状态字段）"),
                    sample);
        }

        if ("METRICS".equals(spec.kind())) {
            if (!matchesCanary && code >= 200 && code < 300 && isPrometheusMetrics(body)) {
                return new ProbeEvaluation(
                        new UrlProbePathResult(spec.kind(), url, code, true, false, false, true, raw.latencyMs(),
                                "HTTP " + code + " · 识别为 Prometheus 指标接口"),
                        sample);
            }
            return new ProbeEvaluation(
                    new UrlProbePathResult(spec.kind(), url, code, false, false, false, false, raw.latencyMs(),
                            "HTTP " + code + "（未识别为 Prometheus 指标格式）"),
                    sample);
        }

        if ("LOGS".equals(spec.kind())) {
            if (matchesCanary) {
                return new ProbeEvaluation(
                        new UrlProbePathResult(spec.kind(), url, code, false, false, false, false, raw.latencyMs(),
                                "HTTP " + code + "（返回与不存在路径相同的兜底内容，不是日志接口）"),
                        sample);
            }
            if (matchesRoot) {
                return new ProbeEvaluation(
                        new UrlProbePathResult(spec.kind(), url, code, false, false, false, false, raw.latencyMs(),
                                "HTTP " + code + "（返回与首页相同内容，不是日志接口）"),
                        sample);
            }
            if (code >= 200 && code < 300 && looksLikeLogPayload(trimmed)) {
                int lineCount = body.split("\\R").length;
                String fmt = (trimmed.startsWith("{") || trimmed.startsWith("[")) ? "JSON" : "文本";
                return new ProbeEvaluation(
                        new UrlProbePathResult(spec.kind(), url, code, true, false, false, true, raw.latencyMs(),
                                "HTTP " + code + " · 识别为日志接口（" + fmt + "，约 " + lineCount + " 行；不回显正文）"),
                        sample);
            }
            return new ProbeEvaluation(
                    new UrlProbePathResult(spec.kind(), url, code, false, false, false, false, raw.latencyMs(),
                            "HTTP " + code + "（返回内容无日志特征）"),
                    sample);
        }

        // ROOT / other custom URL
        boolean ok = code >= 200 && code < 500;
        String summary = ok ? "HTTP " + code + "（服务可连通）" : "HTTP " + code + "（服务异常）";
        return new ProbeEvaluation(
                new UrlProbePathResult(spec.kind(), url, code, ok, false, htmlPage, false, raw.latencyMs(), summary),
                sample);
    }

    private LocalDiscoveredService probeCommonPort(PortSpec spec, List<String> hosts) {
        for (String host : hosts) {
            long start = System.currentTimeMillis();
            if (!isTcpPortOpen(host, spec.port(), 250)) {
                continue;
            }
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            String endpoint = "HTTP".equals(spec.protocol())
                    ? "http://" + host + ":" + spec.port()
                    : host + ":" + spec.port();
            String keyBase = sanitizeKey(spec.domain().toLowerCase(Locale.ROOT) + "-" + spec.port());
            return new LocalDiscoveredService(
                    "port-" + host.replace('.', '-') + "-" + spec.port(),
                    "PORT",
                    spec.label(),
                    keyBase,
                    null,
                    null,
                    spec.domain(),
                    spec.protocol(),
                    endpoint,
                    spec.port(),
                    false,
                    null,
                    false,
                    null,
                    "GENERIC",
                    false,
                    "端口已监听（" + elapsed + "ms）"
            );
        }
        return null;
    }

    private LocalDiscoveredService enrichHttpHints(LocalDiscoveredService item) {
        if (!"HTTP".equals(item.protocol()) || item.isSelf()) {
            return item;
        }
        String base = item.endpoint().replaceAll("/+$", "");
        boolean healthFound = false;
        String healthUrl = null;
        boolean metricsFound = false;
        String metricsUrl = null;
        String detectedType = item.projectType();
        boolean isSelf = item.isSelf();
        String summary = item.summary();

        // 检查是否为 OpsPilot Web 自身
        RawHttpResult rootRes = doHttpGet(base + "/", 600);
        if (rootRes.statusCode() > 0 && rootRes.body() != null && rootRes.body().contains("<title>OpsPilot")) {
            isSelf = true;
            summary = "OpsPilot 控制台自身（无需接入）";
        } else if (rootRes.statusCode() > 0) {
            detectedType = inferProjectType(item.image(), rootRes.serverHeader(), rootRes.body());
        }

        if (!isSelf) {
            RawHttpResult canaryRes = doHttpGet(base + "/__opspilot_probe_404_check__", 500);
            String canaryBody = (canaryRes.statusCode() >= 200 && canaryRes.statusCode() < 300 && canaryRes.body() != null)
                    ? canaryRes.body().strip()
                    : null;
            for (String path : List.of("/actuator/health", "/health")) {
                String u = base + path;
                RawHttpResult r = doHttpGet(u, 600);
                if (r.statusCode() > 0 && !isHtmlResponse(r.contentType(), r.body())) {
                    String bTrim = r.body() == null ? "" : r.body().strip();
                    boolean isJson = bTrim.startsWith("{");
                    if (canaryBody != null && canaryBody.equals(bTrim)) {
                        continue;
                    }
                    String st = detectHealthStatus(r.body(), r.statusCode(), path);
                    if (st != null) {
                        healthFound = true;
                        healthUrl = u;
                        if (path.contains("/actuator/") && isJson) {
                            detectedType = "JAVA_SPRING";
                        }
                        summary = "发现健康接口 " + path + "（status=" + st + "）";
                        // 若端口 8080 且 /api/auth/me 返回 OpsPilot 40100，标记自身
                        if (item.port() == 8080 && path.equals("/actuator/health") && isJson) {
                            RawHttpResult me = doHttpGet(base + "/api/auth/me", 500);
                            if (me.statusCode() == 401 && me.body() != null && me.body().contains("40100")) {
                                isSelf = true;
                                summary = "OpsPilot 后端自身（无需接入）";
                            }
                        }
                        break;
                    }
                }
            }
            for (String path : List.of("/actuator/prometheus", "/metrics")) {
                String u = base + path;
                RawHttpResult r = doHttpGet(u, 600);
                if (r.statusCode() >= 200 && r.statusCode() < 300
                        && !isHtmlResponse(r.contentType(), r.body())
                        && isPrometheusMetrics(r.body())) {
                    metricsFound = true;
                    metricsUrl = u;
                    summary = healthFound
                            ? summary + " · 含指标 " + path
                            : "发现指标接口 " + path;
                    break;
                }
            }
        }

        String displayName = item.name();
        if (isSelf && !displayName.contains("OpsPilot")) {
            displayName = "OpsPilot 自身 (:" + item.port() + ")";
        }

        return new LocalDiscoveredService(
                item.candidateId(),
                item.source(),
                displayName,
                item.projectKey(),
                item.containerName(),
                item.image(),
                item.domain(),
                item.protocol(),
                item.endpoint(),
                item.port(),
                healthFound,
                healthUrl,
                metricsFound,
                metricsUrl,
                detectedType,
                isSelf,
                summary
        );
    }

    private UrlProbeDraft buildDraftFromProbe(
            String inputTrimmed,
            String baseUrl,
            URI targetUri,
            String host,
            int port,
            String inferredType,
            UrlProbePathResult bestHealth,
            UrlProbePathResult bestMetrics,
            UrlProbePathResult bestLogs) {
        String keySeed = host + (port > 0 ? "-" + port : "");
        String projectKey = sanitizeKey(keySeed);
        String displayName = host + (port > 0 ? ":" + port : "") + "（智能探测）";

        String primaryEndpoint = bestHealth != null
                ? bestHealth.url()
                : (targetUri.getPath() != null && targetUri.getPath().length() > 1 ? inputTrimmed : baseUrl + "/");

        List<TopologyNode> topology = List.of(new TopologyNode(
                "primary",
                "主服务" + (port > 0 ? " (:" + port + ")" : ""),
                "APP",
                "HTTP",
                primaryEndpoint,
                null,
                false,
                List.of(),
                ""
        ));

        List<LogSourceConfig> logSources = new ArrayList<>();
        if (bestLogs != null) {
            logSources.add(new LogSourceConfig(
                    "probe-logs",
                    "自动探测日志接口",
                    "REMOTE_HTTP_TAIL",
                    bestLogs.url(),
                    null
            ));
        }

        SignalConfig signalConfig = new SignalConfig(
                baseUrl,
                bestHealth != null ? bestHealth.url() : null,
                bestLogs != null ? bestLogs.url() : null,
                bestMetrics != null ? bestMetrics.url() : null,
                "health",
                "PULL",
                60
        );

        return new UrlProbeDraft(
                projectKey,
                displayName,
                inferredType,
                "NONE",
                topology,
                logSources,
                signalConfig
        );
    }

    private CommandOutput safeRunDockerPs() {
        try {
            return commandRunner.run(
                    List.of("docker", "ps", "--format", "{{.Names}}|{{.Image}}|{{.Ports}}|{{.State}}"),
                    null,
                    2500L,
                    SafeCommandRunner.DEFAULT_MAX_BYTES
            );
        } catch (Exception ex) {
            log.debug("调用 docker ps 失败，降级为常用端口扫描: err={}", ex.getMessage());
            return null;
        }
    }

    static List<DockerContainerRow> parseDockerPsOutput(String output) {
        if (output == null || output.isBlank()) {
            return List.of();
        }
        List<DockerContainerRow> rows = new ArrayList<>();
        for (String rawLine : output.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\|", -1);
            if (parts.length < 4) {
                continue;
            }
            String name = parts[0].trim();
            String image = parts[1].trim();
            String portsRaw = parts[2].trim();
            String state = parts[3].trim();
            if (name.isEmpty()) {
                continue;
            }
            Set<Integer> ports = new LinkedHashSet<>();
            Matcher m = DOCKER_HOST_PORT_PATTERN.matcher(portsRaw);
            while (m.find()) {
                try {
                    int hostPort = Integer.parseInt(m.group(1));
                    if (hostPort > 0 && hostPort <= 65535) {
                        ports.add(hostPort);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            rows.add(new DockerContainerRow(name, image, List.copyOf(ports), state));
        }
        return rows;
    }

    static String normalizeProbeInput(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "请输入要探测的服务地址");
        }
        String trimmed = raw.trim();
        if (trimmed.contains("://")) {
            return trimmed;
        }
        if (BARE_HOST_PORT_PATTERN.matcher(trimmed).matches()) {
            return "http://" + trimmed;
        }
        return trimmed;
    }

    private List<String> resolveScanHosts() {
        List<String> hosts = new ArrayList<>();
        try {
            InetAddress addr = InetAddress.getByName("host.docker.internal");
            if (addr != null) {
                hosts.add("host.docker.internal");
            }
        } catch (Exception ignored) {
        }
        hosts.add("127.0.0.1");
        return List.copyOf(hosts);
    }

    private boolean isTcpPortOpen(String host, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (IOException ex) {
            return false;
        }
    }

    private RawHttpResult doHttpGet(String url, int timeoutMs) {
        long start = System.currentTimeMillis();
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("User-Agent", "OpsPilot-Probe/1.16")
                    .GET()
                    .build();
            HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            String body;
            try (InputStream in = resp.body()) {
                byte[] buf = readLimited(in, MAX_PROBE_BODY_BYTES);
                body = new String(buf, StandardCharsets.UTF_8);
            }
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            String ct = resp.headers().firstValue("content-type").orElse("");
            Map<String, String> safeHeaders = OnboardingFrameworkFingerprint.extractSafeHeaders(resp.headers());
            return new RawHttpResult(resp.statusCode(), ct, safeHeaders, body, elapsed, null);
        } catch (Exception ex) {
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return new RawHttpResult(0, "", Map.of(), "", elapsed, ex.getMessage() != null ? ex.getMessage() : "connect failed");
        }
    }

    private static byte[] readLimited(InputStream in, int maxBytes) throws IOException {
        byte[] chunk = new byte[4096];
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int total = 0;
        int n;
        while (total < maxBytes && (n = in.read(chunk, 0, Math.min(chunk.length, maxBytes - total))) != -1) {
            out.write(chunk, 0, n);
            total += n;
        }
        return out.toByteArray();
    }

    private static final Pattern HEALTH_STATUS_TOKEN_PATTERN = Pattern.compile(
            "(?i)^(ok|up|down|degraded|healthy|unhealthy|out_of_service|pass|passing|warn|warning|serving|alive|error|ready)$");
    private static final Pattern JSON_LOG_KEY_PATTERN = Pattern.compile(
            "(?i)\"(logs|lines|entries|events|level|severity|logger|traceback|exception|stacktrace|log)\"\\s*:");
    private static final Pattern LOG_LEVEL_OR_TIME_PATTERN = Pattern.compile(
            "(?i)\\b(INFO|WARN|WARNING|ERROR|FATAL|DEBUG|TRACE|EXCEPTION|TRACEBACK)\\b|\\d{4}-\\d{2}-\\d{2}|\\d{2}:\\d{2}:\\d{2}");

    private String detectHealthStatus(String body, int statusCode, String path) {
        if (body == null || body.isBlank()) {
            return null;
        }
        String trimmed = body.strip();
        if (trimmed.startsWith("{")) {
            try {
                JsonNode root = objectMapper.readTree(trimmed);
                if (!root.isObject()) {
                    return null;
                }
                if (root.has("status") && root.get("status").isTextual()) {
                    String st = root.get("status").asText().trim();
                    if (HEALTH_STATUS_TOKEN_PATTERN.matcher(st).matches()
                            && (statusCode >= 200 && statusCode < 400 || statusCode == 503)) {
                        return st;
                    }
                }
                if (statusCode == 200 || statusCode == 503) {
                    if (root.has("healthy") && root.get("healthy").isBoolean()) {
                        return root.get("healthy").asBoolean() ? "UP" : "DOWN";
                    }
                    if (root.has("ok") && root.get("ok").isBoolean()) {
                        return root.get("ok").asBoolean() ? "UP" : "DOWN";
                    }
                    if (root.has("components") && root.get("components").isObject()) {
                        return statusCode == 503 ? "DOWN" : "UP";
                    }
                }
                return null;
            } catch (Exception ignored) {
                return null;
            }
        }
        if (statusCode >= 200 && statusCode < 300 && PLAIN_HEALTH_PATTERN.matcher(trimmed).matches()) {
            return trimmed.toUpperCase(Locale.ROOT);
        }
        return null;
    }

    static boolean looksLikeLogPayload(String trimmed) {
        if (trimmed == null || trimmed.isBlank() || trimmed.length() < 8) {
            return false;
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return JSON_LOG_KEY_PATTERN.matcher(trimmed).find()
                    || LOG_LEVEL_OR_TIME_PATTERN.matcher(trimmed).find();
        }
        return LOG_LEVEL_OR_TIME_PATTERN.matcher(trimmed).find()
                || trimmed.split("\\R").length >= 2;
    }

    static boolean isPrometheusMetrics(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        return PROM_METRIC_LINE_PATTERN.matcher(body).find();
    }

    static boolean isHtmlResponse(String contentType, String body) {
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/html")) {
            return true;
        }
        if (body == null) {
            return false;
        }
        String head = body.stripLeading().toLowerCase(Locale.ROOT);
        return head.startsWith("<!doctype html") || head.startsWith("<html");
    }

    private static String inferKindFromPath(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.contains("health") || lower.contains("ready") || lower.contains("live") || lower.endsWith("/ping")) {
            return "HEALTH";
        }
        if (lower.contains("metric") || lower.contains("prometheus")) {
            return "METRICS";
        }
        if (lower.contains("log")) {
            return "LOGS";
        }
        return "CUSTOM";
    }

    private static String inferDomain(String hint, int port) {
        String lower = (hint == null ? "" : hint).toLowerCase(Locale.ROOT);
        if (lower.contains("redis") || port == 6379 || port == 16379) return "REDIS";
        if (lower.contains("rocketmq") || lower.contains("rmq") || lower.contains("kafka") || lower.contains("rabbit") || port == 9876 || port == 5672 || port == 9092) return "MQ";
        if (lower.contains("postgres") || lower.contains("mysql") || lower.contains("mariadb") || lower.contains("neo4j") || lower.contains("mongo") || lower.contains("elastic")
                || port == 5432 || port == 15432 || port == 3306 || port == 13306 || port == 7474 || port == 27017 || port == 9200) return "DB";
        return "APP";
    }

    private static String inferProtocol(String hint, String domain, int port) {
        String lower = (hint == null ? "" : hint).toLowerCase(Locale.ROOT);
        if (lower.contains("neo4j") && port == 7474) return "HTTP";
        if ("DB".equals(domain) || "REDIS".equals(domain) || "MQ".equals(domain)) return "TCP";
        return "HTTP";
    }

    private static String inferProjectType(String image, String serverHeader, String body) {
        String combined = ((image == null ? "" : image) + " " + (serverHeader == null ? "" : serverHeader)).toLowerCase(Locale.ROOT);
        if (combined.contains("spring") || combined.contains("tomcat") || combined.contains("jetty") || combined.contains("temurin") || combined.contains("openjdk")) {
            return "JAVA_SPRING";
        }
        if (combined.contains("python") || combined.contains("uvicorn") || combined.contains("gunicorn") || combined.contains("werkzeug") || combined.contains("fastapi") || combined.contains("flask")) {
            return "PYTHON";
        }
        if (combined.contains("node") || combined.contains("express") || combined.contains("fastify")) {
            return "NODE";
        }
        if (combined.contains("golang") || combined.contains("gin")) {
            return "GO";
        }
        if (body != null && body.contains("\"components\"") && body.contains("\"diskSpace\"")) {
            return "JAVA_SPRING";
        }
        return "GENERIC";
    }

    private static boolean isOpsPilotContainerName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.startsWith("opspilot-") && !lower.contains("demo-service");
    }

    private static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        String lower = host.toLowerCase(Locale.ROOT);
        return "127.0.0.1".equals(lower) || "localhost".equals(lower) || "::1".equals(lower);
    }

    static String sanitizeKey(String raw) {
        String cleaned = (raw == null ? "service" : raw).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_-]+", "-")
                .replaceAll("^-+|-+$", "");
        if (cleaned.length() < 2) {
            cleaned = "svc-" + cleaned;
        }
        return cleaned.length() > 48 ? cleaned.substring(0, 48) : cleaned;
    }
}
