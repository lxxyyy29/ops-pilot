package com.opspilot.project.probe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.ProjectProbePort;
import com.opspilot.project.ProjectSecurityValidator;
import com.opspilot.project.TargetProjectModels.ComponentHealthStatus;
import com.opspilot.project.TargetProjectModels.LogSourceConfig;
import com.opspilot.project.TargetProjectModels.ProbeConfig;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.ProjectStatusSnapshot;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import com.opspilot.project.TargetProjectService;
import com.opspilot.project.probe.SafeCommandRunner.CommandOutput;
import com.opspilot.project.probe.SensitiveDataRedactor.RedactionResult;
import com.opspilot.project.probe.stack.LogTimestampParser;
import com.opspilot.project.probe.stack.StackTraceParserRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 六边形架构 · 通用外部项目 6 大只读深度探针适配器（实现 ProjectProbePort）：
 * 1. 拓扑与依赖归约
 * 2. Docker 白名单容器运行态（Status / ExitCode / OOMKilled / 重启次数 / 尾部日志）
 * 3. 多源日志（本地文件 / Docker 容器 / 远端 HTTP）+ 4 语言 SPI 堆栈解析器
 * 4. 本地白名单路径或远端 Git 只读浅克隆沙箱的最小窗口（±25 行）源码/配置快照 + 敏感文件拦截 + 统一密钥脱敏
 * 5. Git 近期变更摘要
 * 6. 可选 Actuator / Prometheus 运行态指标探查
 */
@Component
public class ProjectProbeAdapter implements ProjectProbePort {

    private static final Logger log = LoggerFactory.getLogger(ProjectProbeAdapter.class);
    private static final int MAX_LOG_TAIL_BYTES = 262_144; // 256KB
    private static final int MAX_SOURCE_RADIUS = 25;
    private static final int MAX_ACTUATOR_SUMMARY_CHARS = 2048;
    static final int MAX_KEY_METRICS = 64;
    static final Duration DEFAULT_STACK_MAX_AGE = Duration.ofMinutes(5);
    private static final Pattern PROM_LINE_PATTERN = Pattern.compile(
            "^([a-zA-Z_:][a-zA-Z0-9_:]*(?:\\{[^}]*})?)\\s+([^\\s]+)(?:\\s+[^\\s]+)?$");
    private static final Pattern REDUNDANT_TRACEBACK_HEADER = Pattern.compile(
            "(?i)^exception\\s+at\\s+\\d{10,13}\\s*\\(see\\s+traceback\\s+below\\)$");
    private static final Pattern HTTP_5XX_PATTERN = Pattern.compile(
            "\\b(?:GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\s+\\S+\\s+5\\d{2}\\b");
    private static final Pattern ERROR_TEXT_PATTERN = Pattern.compile(
            "(?i)\\b(ERROR|FATAL|CRITICAL|fault enabled)\\b");
    private static final Pattern WARN_TEXT_PATTERN = Pattern.compile(
            "(?i)\\b(WARN|WARNING)\\b");
    private static final List<String> PRIORITY_HEALTH_FIELDS = List.of(
            "status", "service", "version", "fault", "active_faults", "uptime_seconds",
            "down_components", "degraded_components", "components", "queue", "batch",
            "cert_days_remaining", "leaked_mb", "ws_active_connections", "last_error"
    );
    private static final Set<String> SKIP_SEARCH_DIRS = Set.of(
            ".git", "node_modules", "target", "dist", "build", "__pycache__", ".venv", "venv"
    );

    private final TargetProjectService projectService;
    private final ProjectSecurityValidator securityValidator;
    private final SensitiveDataRedactor redactor;
    private final StackTraceParserRegistry stackParserRegistry;
    private final SafeCommandRunner commandRunner;
    private final ObjectMapper objectMapper;
    private final Path gitSandboxDir;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(2000))
            .build();

    @Autowired
    public ProjectProbeAdapter(
            TargetProjectService projectService,
            ProjectSecurityValidator securityValidator,
            SensitiveDataRedactor redactor,
            StackTraceParserRegistry stackParserRegistry,
            SafeCommandRunner commandRunner,
            ObjectMapper objectMapper,
            @Value("${opspilot.workspace.git-sandbox-dir:./.git-sandbox}") String gitSandboxDirRaw) {
        this.projectService = projectService;
        this.securityValidator = securityValidator;
        this.redactor = redactor;
        this.stackParserRegistry = stackParserRegistry;
        this.commandRunner = commandRunner;
        this.objectMapper = objectMapper;
        this.gitSandboxDir = Path.of(gitSandboxDirRaw).toAbsolutePath().normalize();
    }

    @Override
    public ProjectTopologyEvidence probeProjectTopology(Long projectId) {
        ProjectStatusSnapshot snap = projectService.inspectProjectStatus(projectId);
        List<String> rootIds = snap.rootCauseCandidates().stream().map(ComponentHealthStatus::id).toList();
        List<String> rootNames = snap.rootCauseCandidates().stream().map(ComponentHealthStatus::name).toList();
        List<String> cascadingSummaries = snap.cascadingNodes().stream()
                .map(c -> c.name() + "（受上游阻塞：" + String.join("、", c.blockedBy()) + "）")
                .toList();
        Map<String, String> containerNamesByNodeId = new LinkedHashMap<>();
        for (ComponentHealthStatus comp : snap.components()) {
            if (comp.id() != null && comp.containerName() != null && !comp.containerName().isBlank()) {
                containerNamesByNodeId.put(comp.id(), comp.containerName().trim());
            }
        }
        Map<String, String> rootCauseNodeDetails = new LinkedHashMap<>();
        for (ComponentHealthStatus comp : snap.rootCauseCandidates()) {
            if (comp.id() != null && comp.detail() != null && !comp.detail().isBlank()) {
                rootCauseNodeDetails.put(comp.id(), comp.detail().trim());
            }
        }
        ProjectProfileDto profile = projectService.getProject(projectId);
        List<RemediationWebhookSummary> webhooks = profile.remediationWebhooks() == null
                ? List.of()
                : profile.remediationWebhooks().stream()
                        .filter(w -> w != null && w.id() != null && !w.id().isBlank())
                        .map(w -> new RemediationWebhookSummary(
                                w.id().trim(),
                                w.name() != null ? w.name().trim() : w.id().trim(),
                                w.targetNodeId() != null ? w.targetNodeId().trim() : "",
                                w.method() != null && !w.method().isBlank()
                                        ? w.method().trim().toUpperCase(Locale.ROOT) : "POST"
                        ))
                        .toList();
        return new ProjectTopologyEvidence(
                snap.projectId(),
                snap.projectKey(),
                snap.displayName(),
                snap.overallStatus(),
                snap.upCount(),
                snap.totalCount(),
                rootIds,
                rootNames,
                cascadingSummaries,
                snap.checkedAt(),
                containerNamesByNodeId,
                webhooks,
                rootCauseNodeDetails
        );
    }

    @Override
    public List<ContainerRuntimeInfo> inspectProjectContainers(Long projectId, int logTailLines) {
        ProjectProfileDto profile = projectService.getProject(projectId);
        int safeTail = Math.max(0, Math.min(logTailLines, 40));
        Set<String> whitelisted = collectWhitelistedContainers(profile);
        if (whitelisted.isEmpty()) {
            return List.of();
        }
        return inspectWhitelistedContainers(whitelisted, safeTail);
    }

    public List<ContainerRuntimeInfo> inspectWhitelistedContainers(Set<String> containerNames, int logTailLines) {
        if (containerNames == null || containerNames.isEmpty()) {
            return List.of();
        }
        List<String> validNames = new ArrayList<>();
        for (String name : containerNames) {
            securityValidator.validateContainerName(name);
            validNames.add(name.trim());
        }

        List<String> inspectCmd = new ArrayList<>();
        inspectCmd.add("docker");
        inspectCmd.add("inspect");
        inspectCmd.addAll(validNames);

        CommandOutput inspectOut = commandRunner.run(inspectCmd, null, 5000L, SafeCommandRunner.DEFAULT_MAX_BYTES);
        Map<String, JsonNode> inspectedByName = new LinkedHashMap<>();
        if (inspectOut.output() != null && inspectOut.output().trim().startsWith("[")) {
            try {
                JsonNode array = objectMapper.readTree(inspectOut.output().trim());
                if (array.isArray()) {
                    for (JsonNode item : array) {
                        String rawName = item.path("Name").asText("");
                        String clean = rawName.startsWith("/") ? rawName.substring(1) : rawName;
                        if (!clean.isBlank()) {
                            inspectedByName.put(clean, item);
                        }
                    }
                }
            } catch (Exception ex) {
                log.debug("解析 docker inspect JSON 失败: {}", ex.getMessage());
            }
        }

        List<ContainerRuntimeInfo> results = new ArrayList<>();
        for (String name : validNames) {
            JsonNode node = inspectedByName.get(name);
            if (node == null) {
                results.add(new ContainerRuntimeInfo(
                        name, false, "not_found", false, -1, false, 0, "", "", "NOT_FOUND", List.of()));
                continue;
            }
            JsonNode state = node.path("State");
            String status = state.path("Status").asText("unknown");
            boolean rawRunning = state.path("Running").asBoolean(false);
            boolean paused = state.path("Paused").asBoolean(false) || "paused".equalsIgnoreCase(status);
            // paused 容器在 Docker 中 Running 仍为 true，但进程已被冻结、无法响应请求，按不可用语义暴露给上层
            boolean running = rawRunning && !paused;
            int exitCode = state.path("ExitCode").asInt(0);
            boolean oomKilled = state.path("OOMKilled").asBoolean(false);
            int restartCount = node.path("RestartCount").asInt(0);
            String startedAt = state.path("StartedAt").asText("");
            String finishedAt = state.path("FinishedAt").asText("");

            String tag = classifyContainerDiagnosis(running, paused, status, exitCode, oomKilled);
            List<String> tailLogs = List.of();
            if (!running && logTailLines > 0) {
                tailLogs = fetchDockerTailLogs(name, logTailLines);
            }

            results.add(new ContainerRuntimeInfo(
                    name, true, status, running, exitCode, oomKilled, restartCount,
                    startedAt, finishedAt, tag, tailLogs
            ));
        }
        return results;
    }

    @Override
    public List<RootExceptionEvidence> extractProjectRootExceptions(Long projectId, int maxBlocks) {
        ProjectProfileDto profile = projectService.getProject(projectId);
        return extractRootExceptionsForProfile(profile, maxBlocks);
    }

    public List<RootExceptionEvidence> extractRootExceptionsForProfile(ProjectProfileDto profile, int maxBlocks) {
        int safeLimit = Math.max(1, Math.min(maxBlocks, 15));
        List<LogSourceConfig> sources = profile.logSources();
        if (sources == null || sources.isEmpty()) {
            return List.of();
        }

        Set<String> whitelistedContainers = collectWhitelistedContainers(profile);
        List<RootExceptionEvidence> allFound = new ArrayList<>();

        for (LogSourceConfig src : sources) {
            if (allFound.size() >= safeLimit) break;
            String type = src.type() == null ? "LOCAL_FILE" : src.type().toUpperCase(Locale.ROOT);
            try {
                String rawText = switch (type) {
                    case "LOCAL_FILE" -> readLocalLogTail(profile, src.pathOrTarget());
                    case "DOCKER_CONTAINER" -> readDockerContainerLog(whitelistedContainers, src.pathOrTarget());
                    case "REMOTE_HTTP_TAIL" -> fetchRemoteHttpLog(src.pathOrTarget(), src.authHeaderEnv());
                    default -> "";
                };
                if (rawText == null || rawText.isBlank()) {
                    continue;
                }
                String safeText = redactor.redact(rawText);
                String srcName = src.name() != null && !src.name().isBlank() ? src.name() : src.pathOrTarget();
                List<RootExceptionEvidence> parsed = extractFromLogText(
                        safeText,
                        srcName,
                        type,
                        profile.basePackage(),
                        safeLimit - allFound.size(),
                        Instant.now(),
                        DEFAULT_STACK_MAX_AGE
                );
                allFound.addAll(parsed);
            } catch (BizException ex) {
                log.warn("日志源安全校验拦截: project={}, source={}, err={}",
                        profile.projectKey(), src.name(), ex.getMessage());
            } catch (Exception ex) {
                log.debug("日志源拉取跳过: project={}, source={}, err={}",
                        profile.projectKey(), src.name(), ex.getMessage());
            }
        }
        return allFound;
    }

    @Override
    public SourceSnippetEvidence readProjectSourceOrConfig(
            Long projectId,
            String relativePath,
            Integer focusLine,
            int radiusLines) {
        ProjectProfileDto profile = projectService.getProject(projectId);
        Path repoRoot = resolveReadableRepoRoot(profile);
        boolean allowContainerAbs = "REMOTE_GIT".equalsIgnoreCase(profile.sourceMode());
        return readSourceWindowFromRoot(
                profile.projectKey(), repoRoot, relativePath, focusLine, radiusLines, allowContainerAbs);
    }

    /**
     * 核心只读源码/配置最小窗口读取（默认严格禁止绝对路径，保持 LOCAL_PATH 安全边界）
     */
    public SourceSnippetEvidence readSourceWindowFromRoot(
            String projectKey,
            Path verifiedRoot,
            String relativePath,
            Integer focusLine,
            int radiusLines) {
        return readSourceWindowFromRoot(projectKey, verifiedRoot, relativePath, focusLine, radiusLines, false);
    }

    /**
     * 核心只读源码/配置最小窗口读取：
     * - allowContainerAbsolute=false（LOCAL_PATH 默认）：严格拒绝绝对路径，防止越权探测宿主机文件。
     * - allowContainerAbsolute=true（REMOTE_GIT 隔离浅克隆沙箱）：允许剥离容器内 POSIX 前缀
     *   （如 /app/app.py、/opt/cloud-ws-gateway/app.py）并仅在 verifiedRoot 沙箱内安全匹配；
     *   仍然严格拦截 .. 穿越、系统目录、符号链接逃逸及敏感文件黑名单。
     */
    public SourceSnippetEvidence readSourceWindowFromRoot(
            String projectKey,
            Path verifiedRoot,
            String relativePath,
            Integer focusLine,
            int radiusLines,
            boolean allowContainerAbsolute) {
        if (relativePath == null || relativePath.isBlank() || relativePath.indexOf('\0') >= 0) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "目标相对路径不能为空");
        }
        String normalizedRel = relativePath.trim().replace('\\', '/');
        if (hasParentTraversalSegment(normalizedRel)) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "路径穿越拦截：禁止包含 .. 上级目录引用: " + relativePath);
        }

        Path candidate;
        if (normalizedRel.matches("^[A-Za-z]:/.*")) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "安全沙箱拦截：仅允许传入项目内相对路径，禁止 Windows 绝对路径: " + relativePath);
        } else if (normalizedRel.startsWith("/")) {
            if (!allowContainerAbsolute) {
                throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                        "安全沙箱拦截：仅允许传入项目内相对路径，禁止绝对路径: " + relativePath);
            }
            if (isBlockedSystemAbsolutePrefix(normalizedRel)) {
                throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                        "安全沙箱拦截：禁止访问系统目录路径: " + relativePath);
            }
            Path mapped = mapContainerAbsolutePath(verifiedRoot, projectKey, normalizedRel);
            if (mapped == null) {
                throw new BizException(ErrorCode.PROJECT_NOT_FOUND,
                        "容器绝对路径未能映射到仓库内文件: " + relativePath);
            }
            candidate = mapped;
        } else {
            candidate = verifiedRoot.resolve(normalizedRel).normalize();
            if (!candidate.startsWith(verifiedRoot)) {
                throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                        "路径穿越拦截：目标文件超出项目根目录范围: " + relativePath);
            }

            // 若直接相对路径不存在（例如堆栈只给出 com/acme/OrderService.java，或 Go -trimpath 带模块前缀 cloud-go-api/internal/orders/orders.go），
            // 先按后缀安全定位，再尝试剥离 go.mod module 或 projectKey 前缀。
            if (!Files.exists(candidate)) {
                Path located = locateByRelativeSuffix(verifiedRoot, normalizedRel);
                if (located == null) {
                    located = locateStrippingGoModulePrefix(verifiedRoot, projectKey, normalizedRel);
                }
                if (located != null) {
                    candidate = located;
                }
            }
        }

        if (!Files.exists(candidate) || !Files.isRegularFile(candidate)) {
            throw new BizException(ErrorCode.PROJECT_NOT_FOUND, "目标源码或配置文件不存在: " + relativePath);
        }

        Path realTarget;
        try {
            realTarget = candidate.toRealPath();
        } catch (IOException ex) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "无法解析文件真实路径: " + ex.getMessage());
        }
        if (!realTarget.startsWith(verifiedRoot)) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "符号链接逃逸拦截：真实路径超出项目根目录: " + relativePath);
        }

        // 敏感文件黑名单拦截（.env* / *.key / *.pem / id_rsa / *secret*）
        redactor.assertFileReadable(realTarget);

        try {
            byte[] rawBytes = Files.readAllBytes(realTarget);
            String fullText = StackTraceParserRegistry.decodeBytesSafely(rawBytes);
            String[] allLines = fullText.split("\\R", -1);
            int total = allLines.length;
            int safeRadius = Math.max(1, Math.min(radiusLines <= 0 ? MAX_SOURCE_RADIUS : radiusLines, MAX_SOURCE_RADIUS));
            int center = focusLine == null || focusLine <= 0 ? Math.min(1, total) : Math.min(focusLine, Math.max(1, total));

            int start = Math.max(1, center - safeRadius);
            int end = Math.min(total, center + safeRadius);

            StringBuilder sb = new StringBuilder();
            for (int lineNo = start; lineNo <= end; lineNo++) {
                String marker = (focusLine != null && lineNo == center) ? ">> " : "   ";
                sb.append(marker).append(String.format("%4d | ", lineNo)).append(allLines[lineNo - 1]);
                if (lineNo < end) {
                    sb.append('\n');
                }
            }

            RedactionResult redacted = redactor.redactWithFlag(sb.toString());
            String relDisplay = verifiedRoot.relativize(realTarget).toString().replace('\\', '/');
            return new SourceSnippetEvidence(
                    projectKey,
                    relDisplay,
                    start,
                    end,
                    center,
                    total,
                    redacted.redacted(),
                    redacted.text()
            );
        } catch (IOException ex) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "读取文件内容失败: " + ex.getMessage());
        }
    }

    @Override
    public List<GitCommitSummary> inspectProjectRecentGitChanges(Long projectId, int limit) {
        ProjectProfileDto profile = projectService.getProject(projectId);
        int safeLimit = Math.max(1, Math.min(limit, 10));
        Path repoRoot;
        try {
            repoRoot = resolveReadableRepoRoot(profile);
        } catch (BizException ex) {
            log.warn("读取近期 Git 变更失败，已回退为空列表: projectKey={}, sourceMode={}, err={}",
                    profile.projectKey(), profile.sourceMode(), ex.getMessage());
            return List.of();
        }
        return inspectGitChangesFromRoot(repoRoot, safeLimit);
    }

    public List<GitCommitSummary> inspectGitChangesFromRoot(Path repoRoot, int limit) {
        if (repoRoot == null || !Files.exists(repoRoot.resolve(".git"))) {
            return List.of();
        }
        CommandOutput out = commandRunner.run(
                List.of("git", "-C", repoRoot.toString(), "log", "-n", String.valueOf(limit),
                        "--name-only", "--pretty=format:===COMMIT===%n%h|%an|%ad|%s", "--date=short"),
                null,
                5000L,
                SafeCommandRunner.DEFAULT_MAX_BYTES
        );
        if (!out.isSuccess() || out.output().isBlank()) {
            return List.of();
        }

        List<GitCommitSummary> commits = new ArrayList<>();
        String[] blocks = out.output().split("===COMMIT===");
        for (String block : blocks) {
            String trimmed = block.trim();
            if (trimmed.isEmpty()) continue;
            String[] lines = trimmed.split("\\R");
            String[] meta = lines[0].split("\\|", 4);
            if (meta.length < 4) continue;
            List<String> files = new ArrayList<>();
            for (int i = 1; i < lines.length && files.size() < 10; i++) {
                String f = lines[i].trim();
                if (!f.isEmpty()) {
                    files.add(f);
                }
            }
            commits.add(new GitCommitSummary(
                    meta[0].trim(),
                    meta[1].trim(),
                    meta[2].trim(),
                    redactor.redact(meta[3].trim()),
                    List.copyOf(files)
            ));
        }
        return commits;
    }

    @Override
    public RuntimeMetricsEvidence probeProjectRuntimeMetrics(Long projectId) {
        ProjectProfileDto profile = projectService.getProject(projectId);
        ProbeConfig cfg = profile.probeConfig();
        if (cfg == null
                || ((cfg.actuatorHealthUrl() == null || cfg.actuatorHealthUrl().isBlank())
                && (cfg.metricsUrl() == null || cfg.metricsUrl().isBlank()))) {
            return new RuntimeMetricsEvidence(
                    false, null, false, "NOT_CONFIGURED",
                    "未配置运行态指标端点：请在项目档案的 probeConfig 中填写 Actuator 健康检查地址或 Prometheus 指标地址",
                    null, false, Map.of()
            );
        }

        boolean actuatorReachable = false;
        String actuatorStatus = "UNKNOWN";
        String actuatorSummary = "";
        if (cfg.actuatorHealthUrl() != null && !cfg.actuatorHealthUrl().isBlank()) {
            URI uri = null;
            try {
                uri = securityValidator.validateRemoteHttpUrl(cfg.actuatorHealthUrl(), "actuatorHealthUrl");
                HttpResponse<String> resp = httpClient.send(
                        HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(5000)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                // 收到任意 HTTP 响应都说明 Actuator 端口可达，即使健康状态是 503 DOWN
                actuatorReachable = true;
                actuatorSummary = summarizeActuatorBody(resp.body());
                try {
                    actuatorStatus = objectMapper.readTree(resp.body()).path("status").asText("HTTP_" + resp.statusCode());
                } catch (Exception ignored) {
                    actuatorStatus = "HTTP_" + resp.statusCode();
                }
                if (resp.statusCode() >= 200 && resp.statusCode() < 400) {
                    TargetProjectService.HealthAssertionResult assertion =
                            TargetProjectService.evaluateHealthBodyAssertions(resp.body(), objectMapper);
                    if (!assertion.healthy()) {
                        actuatorStatus = "DEGRADED";
                        actuatorSummary = "[语义断言覆写] 原端点 HTTP 200 虽返回 status=ok / 组件 UP（可能为硬编码存活），但语义断言已检出真实异步故障，请以本断言为准（非探针冲突）："
                                + assertion.summary()
                                + (actuatorSummary.isBlank() ? "" : "\nraw=" + actuatorSummary);
                    }
                }
            } catch (java.net.http.HttpTimeoutException ex) {
                if (uri != null && TargetProjectService.isHealthCheckUri(uri)) {
                    TargetProjectService.OriginLiveness liveness =
                            TargetProjectService.probeOriginLiveness(uri, httpClient);
                    if (liveness.httpAlive()) {
                        actuatorReachable = true;
                        actuatorStatus = "DEPENDENCY_TIMEOUT";
                        actuatorSummary = "健康检查端点超时（>5000ms），但根路径 / 响应 HTTP " + liveness.statusCode()
                                + "（" + liveness.latencyMs() + "ms）— 服务进程存活，高度疑似下游依赖（Redis/DB/上游）不可达阻塞健康检查，请结合日志根异常定位具体依赖。";
                    } else if (liveness.tcpConnectable()) {
                        actuatorReachable = false;
                        actuatorStatus = "TIMEOUT_PORT_OPEN";
                        actuatorSummary = "健康检查与根路径均超时（>5000ms），但端口可连接 — 服务可能假死或连接池/线程池耗尽。";
                    } else {
                        actuatorReachable = false;
                        actuatorStatus = "UNREACHABLE";
                        actuatorSummary = "健康检查超时且端口不可达：" + ex.getMessage();
                    }
                } else {
                    actuatorReachable = false;
                    actuatorStatus = "UNREACHABLE";
                    actuatorSummary = ex.getMessage();
                }
            } catch (Exception ex) {
                actuatorReachable = false;
                actuatorStatus = "UNREACHABLE";
                actuatorSummary = ex.getMessage();
            }
        }

        boolean metricsOk = false;
        Map<String, String> keyMetrics = new LinkedHashMap<>();
        if (cfg.metricsUrl() != null && !cfg.metricsUrl().isBlank()) {
            try {
                URI uri = securityValidator.validateRemoteHttpUrl(cfg.metricsUrl(), "metricsUrl");
                HttpResponse<String> resp = httpClient.send(
                        HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(2000)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                metricsOk = resp.statusCode() >= 200 && resp.statusCode() < 300;
                if (metricsOk && resp.body() != null) {
                    extractKeyPrometheusLines(redactor.redact(resp.body()), keyMetrics);
                }
            } catch (Exception ignored) {
            }
        }

        return new RuntimeMetricsEvidence(
                true, cfg.actuatorHealthUrl(), actuatorReachable, actuatorStatus, actuatorSummary,
                cfg.metricsUrl(), metricsOk, Map.copyOf(keyMetrics)
        );
    }

    /**
     * 解析目标项目只读源码根目录：
     * - LOCAL_PATH：校验服务端 allowed-roots 白名单
     * - REMOTE_GIT：执行受限参数数组 git clone --depth 1 / fetch 到隔离沙箱目录
     */
    public Path resolveReadableRepoRoot(ProjectProfileDto profile) {
        String mode = profile.sourceMode() == null ? "NONE" : profile.sourceMode().toUpperCase(Locale.ROOT);
        if ("LOCAL_PATH".equals(mode)) {
            return securityValidator.validateLocalPath(profile.repoRoot(), true, true);
        }
        if ("REMOTE_GIT".equals(mode)) {
            securityValidator.validateGitRepoUrl(profile.gitRepoUrl());
            return syncRemoteGitToSandbox(profile.projectKey(), profile.gitRepoUrl(), profile.gitBranch());
        }
        throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                "当前项目未关联源码仓库（sourceMode=NONE），不支持读取源码片段；如需行级代码查看，请编辑项目档案切换为 REMOTE_GIT 或 LOCAL_PATH（本机路径须在 allowed-roots 白名单内）");
    }

    public Path syncRemoteGitToSandbox(String projectKey, String gitRepoUrl, String branch) {
        securityValidator.validateProjectKey(projectKey);
        securityValidator.validateGitRepoUrl(gitRepoUrl);
        String safeBranch = (branch == null || branch.isBlank()) ? "main" : branch.trim();
        if (!safeBranch.matches("^[a-zA-Z0-9._/-]{1,64}$")) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "非法 Git 分支名: " + safeBranch);
        }
        try {
            Files.createDirectories(gitSandboxDir);
        } catch (IOException ex) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "无法创建 Git 沙箱目录: " + ex.getMessage());
        }
        Path targetDir = gitSandboxDir.resolve(projectKey).normalize();
        if (!targetDir.startsWith(gitSandboxDir)) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "Git 沙箱路径逃逸拦截");
        }

        Map<String, String> gitEnv = gitCredentialEnv(projectService.resolveGitAccessToken(projectKey));
        if (Files.exists(targetDir.resolve(".git"))) {
            commandRunner.run(
                    List.of("git", "-C", targetDir.toString(), "fetch", "--depth", "1", "origin", safeBranch),
                    null, 15_000L, SafeCommandRunner.DEFAULT_MAX_BYTES, gitEnv
            );
            commandRunner.run(
                    List.of("git", "-C", targetDir.toString(), "reset", "--hard", "FETCH_HEAD"),
                    null, 5000L, SafeCommandRunner.DEFAULT_MAX_BYTES
            );
        } else {
            CommandOutput cloneOut = commandRunner.run(
                    List.of("git", "clone", "--depth", "1", "--branch", safeBranch, "--single-branch",
                            gitRepoUrl.trim(), targetDir.toString()),
                    null, 20_000L, SafeCommandRunner.DEFAULT_MAX_BYTES, gitEnv
            );
            if (!cloneOut.isSuccess()) {
                throw new BizException(ErrorCode.INTERNAL_ERROR,
                        "远端 Git 浅克隆失败: " + redactor.redact(cloneOut.output() + " " + (cloneOut.error() == null ? "" : cloneOut.error())));
            }
        }
        try {
            return targetDir.toRealPath();
        } catch (IOException ex) {
            return targetDir;
        }
    }

    /**
     * 私有仓库令牌注入方式：GIT_TERMINAL_PROMPT=0 防止无令牌时 git 挂起等输入；
     * 有令牌时经 GIT_CONFIG_* 环境变量设置 http.extraHeader（Basic x-access-token），
     * 令牌不进命令参数、不进日志、不落 .git/config。
     */
    static Map<String, String> gitCredentialEnv(String token) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("GIT_TERMINAL_PROMPT", "0");
        if (token != null && !token.isBlank()) {
            String basic = Base64.getEncoder().encodeToString(
                    ("x-access-token:" + token.trim()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            env.put("GIT_CONFIG_COUNT", "1");
            env.put("GIT_CONFIG_KEY_0", "http.extraHeader");
            env.put("GIT_CONFIG_VALUE_0", "Authorization: Basic " + basic);
        }
        return Map.copyOf(env);
    }

    /**
     * 拉取远端 HTTP 日志（防 SSRF + 仅通过环境变量读取鉴权头）
     */
    public String fetchRemoteHttpLog(String url, String authHeaderEnv) {
        URI uri = securityValidator.validateRemoteHttpUrl(url, "logSource.url");
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofMillis(3000))
                .GET();
        com.opspilot.project.AuthHeaderResolver.resolveFromEnv(authHeaderEnv)
                .ifPresent(h -> builder.header(h.name(), h.value()));
        try {
            HttpResponse<byte[]> resp = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return "";
            }
            byte[] body = resp.body();
            if (body == null || body.length == 0) {
                return "";
            }
            if (body.length > MAX_LOG_TAIL_BYTES) {
                byte[] tail = new byte[MAX_LOG_TAIL_BYTES];
                System.arraycopy(body, body.length - MAX_LOG_TAIL_BYTES, tail, 0, MAX_LOG_TAIL_BYTES);
                return unwrapRemoteLogText(StackTraceParserRegistry.decodeBytesSafely(tail));
            }
            return unwrapRemoteLogText(StackTraceParserRegistry.decodeBytesSafely(body));
        } catch (Exception ex) {
            log.debug("远端 HTTP 日志拉取失败: url={}, err={}", url, ex.getMessage());
            return "";
        }
    }

    private String readLocalLogTail(ProjectProfileDto profile, String relativeLogPath) {
        if (profile.repoRoot() == null || profile.repoRoot().isBlank() || relativeLogPath == null || relativeLogPath.isBlank()) {
            return "";
        }
        Path root = securityValidator.validateLocalPath(profile.repoRoot(), true, true);
        Path target = root.resolve(relativeLogPath.trim()).normalize();
        if (!target.startsWith(root)) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "日志路径越出项目根目录: " + relativeLogPath);
        }
        if (!Files.exists(target) || !Files.isRegularFile(target)) {
            return "";
        }
        try {
            Path realTarget = target.toRealPath();
            if (!realTarget.startsWith(root)) {
                throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "日志软链接逃逸拦截: " + relativeLogPath);
            }
            redactor.assertFileReadable(realTarget);
            try (RandomAccessFile raf = new RandomAccessFile(realTarget.toFile(), "r")) {
                long len = raf.length();
                int toRead = (int) Math.min(len, MAX_LOG_TAIL_BYTES);
                raf.seek(len - toRead);
                byte[] buf = new byte[toRead];
                raf.readFully(buf);
                return StackTraceParserRegistry.decodeBytesSafely(buf);
            }
        } catch (BizException ex) {
            throw ex;
        } catch (IOException ex) {
            log.debug("读取本地日志失败: file={}, err={}", relativeLogPath, ex.getMessage());
            return "";
        }
    }

    private String readDockerContainerLog(Set<String> whitelistedContainers, String containerName) {
        if (containerName == null || containerName.isBlank()) {
            return "";
        }
        String clean = containerName.trim();
        securityValidator.validateContainerName(clean);
        if (!whitelistedContainers.contains(clean)) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "容器日志拦截：容器未在当前项目档案白名单中登记: " + clean);
        }
        CommandOutput out = commandRunner.run(
                List.of("docker", "logs", "--tail", "120", clean),
                null, 5000L, SafeCommandRunner.DEFAULT_MAX_BYTES
        );
        return out.output();
    }

    private List<String> fetchDockerTailLogs(String containerName, int tailLines) {
        CommandOutput out = commandRunner.run(
                List.of("docker", "logs", "--tail", String.valueOf(tailLines), containerName),
                null, 4000L, 32_768
        );
        if (out.output() == null || out.output().isBlank()) {
            return List.of();
        }
        String safe = redactor.redact(out.output());
        List<String> lines = new ArrayList<>();
        for (String line : safe.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                lines.add(trimmed.length() > 240 ? trimmed.substring(0, 240) + "..." : trimmed);
            }
        }
        return lines.size() > tailLines ? lines.subList(lines.size() - tailLines, lines.size()) : lines;
    }

    private static Set<String> collectWhitelistedContainers(ProjectProfileDto profile) {
        Set<String> set = new LinkedHashSet<>();
        if (profile.topology() != null) {
            for (TopologyNode node : profile.topology()) {
                if (node.containerName() != null && !node.containerName().isBlank()) {
                    set.add(node.containerName().trim());
                }
            }
        }
        if (profile.logSources() != null) {
            for (LogSourceConfig src : profile.logSources()) {
                if ("DOCKER_CONTAINER".equalsIgnoreCase(src.type())
                        && src.pathOrTarget() != null && !src.pathOrTarget().isBlank()) {
                    set.add(src.pathOrTarget().trim());
                }
            }
        }
        return set;
    }

    static String classifyContainerDiagnosis(boolean running, boolean paused, String status, int exitCode, boolean oomKilled) {
        if (paused) {
            return "PAUSED (docker pause)";
        }
        if (running) {
            return "RUNNING";
        }
        if (oomKilled) {
            return "OOM_KILLED (ExitCode " + exitCode + ")";
        }
        if (exitCode == 137) {
            return "SIGKILL (ExitCode 137, OOM_UNCONFIRMED)";
        }
        if ("exited".equalsIgnoreCase(status) && exitCode == 0) {
            return "STOPPED_NORMALLY (ExitCode 0)";
        }
        if ("exited".equalsIgnoreCase(status)) {
            return "EXITED_ERROR (ExitCode " + exitCode + ")";
        }
        return status.toUpperCase(Locale.ROOT) + " (ExitCode " + exitCode + ")";
    }

    private static final Set<String> BLOCKED_SYSTEM_PREFIXES = Set.of(
            "/etc/", "/proc/", "/sys/", "/dev/", "/root/", "/bin/", "/sbin/", "/var/run/", "/boot/"
    );

    private static boolean hasParentTraversalSegment(String normalizedPath) {
        if (normalizedPath == null) {
            return false;
        }
        for (String seg : normalizedPath.split("/")) {
            if ("..".equals(seg)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlockedSystemAbsolutePrefix(String normalizedAbsPath) {
        String lower = normalizedAbsPath.toLowerCase(Locale.ROOT);
        for (String prefix : BLOCKED_SYSTEM_PREFIXES) {
            if (lower.startsWith(prefix) || lower.equals(prefix.substring(0, prefix.length() - 1))) {
                return true;
            }
        }
        return false;
    }

    private static Path mapContainerAbsolutePath(Path verifiedRoot, String projectKey, String normalizedAbsPath) {
        String withoutLeadingSlash = normalizedAbsPath.replaceFirst("^/+", "");
        if (withoutLeadingSlash.isBlank()) {
            return null;
        }
        List<String> prefixes = new ArrayList<>();
        if (projectKey != null && !projectKey.isBlank()) {
            prefixes.add("opt/" + projectKey.trim() + "/");
            prefixes.add("srv/" + projectKey.trim() + "/");
            prefixes.add("app/" + projectKey.trim() + "/");
        }
        prefixes.addAll(List.of("usr/src/app/", "app/", "workspace/", "code/", "src/", "srv/app/", "srv/"));
        for (String prefix : prefixes) {
            if (withoutLeadingSlash.startsWith(prefix)) {
                String stripped = withoutLeadingSlash.substring(prefix.length());
                Path exact = resolveFileWithinRoot(verifiedRoot, stripped);
                if (exact != null) {
                    return exact;
                }
            }
        }
        String[] segments = withoutLeadingSlash.split("/");
        for (int i = 0; i < segments.length; i++) {
            if (segments[i].isBlank()) {
                continue;
            }
            String rel = String.join("/", java.util.Arrays.copyOfRange(segments, i, segments.length));
            Path exact = resolveFileWithinRoot(verifiedRoot, rel);
            if (exact != null) {
                return exact;
            }
        }
        // 仅对 >= 2 段相对后缀执行目录搜索，避免单文件名误命中 tests/ 等无关同名文件
        for (int i = 0; i <= segments.length - 2; i++) {
            if (segments[i].isBlank()) {
                continue;
            }
            String rel = String.join("/", java.util.Arrays.copyOfRange(segments, i, segments.length));
            Path suffixHit = locateByRelativeSuffix(verifiedRoot, rel);
            if (suffixHit != null && suffixHit.startsWith(verifiedRoot)) {
                return suffixHit;
            }
        }
        return null;
    }

    private static Path resolveFileWithinRoot(Path verifiedRoot, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return null;
        }
        Path candidate = verifiedRoot.resolve(relativePath).normalize();
        if (candidate.startsWith(verifiedRoot) && Files.isRegularFile(candidate)) {
            return candidate;
        }
        return null;
    }

    private static Path locateStrippingGoModulePrefix(Path root, String projectKey, String normalizedRel) {
        if (normalizedRel == null || !normalizedRel.contains("/")) {
            return null;
        }
        List<String> prefixes = new ArrayList<>();
        Path goMod = root.resolve("go.mod");
        if (Files.isRegularFile(goMod)) {
            try {
                for (String line : Files.readAllLines(goMod, java.nio.charset.StandardCharsets.UTF_8)) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("module ")) {
                        String mod = trimmed.substring("module ".length()).trim();
                        if (!mod.isEmpty()) {
                            prefixes.add(mod + "/");
                        }
                        break;
                    }
                }
            } catch (IOException ignored) {
            }
        }
        if (projectKey != null && !projectKey.isBlank()) {
            String keyPrefix = projectKey.trim() + "/";
            if (!prefixes.contains(keyPrefix)) {
                prefixes.add(keyPrefix);
            }
        }
        for (String prefix : prefixes) {
            if (normalizedRel.startsWith(prefix)) {
                String stripped = normalizedRel.substring(prefix.length());
                if (!stripped.isBlank()) {
                    Path candidate = root.resolve(stripped).normalize();
                    if (candidate.startsWith(root) && Files.isRegularFile(candidate)) {
                        return candidate;
                    }
                }
            }
        }
        return null;
    }

    private static Path locateByRelativeSuffix(Path root, String suffixPath) {
        String normalizedSuffix = "/" + suffixPath.replace('\\', '/');
        AtomicReference<Path> found = new AtomicReference<>();
        try {
            Files.walkFileTree(root, Set.of(), 8, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && SKIP_SEARCH_DIRS.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String rel = "/" + root.relativize(file).toString().replace('\\', '/');
                    if (rel.endsWith(normalizedSuffix)) {
                        found.set(file);
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
        }
        return found.get();
    }

    /**
     * 解包 {"logs":["..."]} 或 ["..."] 形态的 JSON 日志端点返回值，让堆栈与错误行提取器统一处理。
     */
    String unwrapRemoteLogText(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.strip();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return raw;
        }
        try {
            JsonNode root = objectMapper.readTree(trimmed);
            JsonNode arr = root.isArray() ? root : (root.isObject() ? root.get("logs") : null);
            if (arr != null && arr.isArray()) {
                List<String> lines = new ArrayList<>();
                for (JsonNode item : arr) {
                    if (item == null) {
                        continue;
                    }
                    if (item.isTextual() && !item.asText().isBlank()) {
                        lines.add(item.asText());
                    } else if (item.isObject()) {
                        String line = formatStructuredLogObject(item);
                        if (!line.isBlank()) {
                            lines.add(line);
                        }
                    }
                }
                if (!lines.isEmpty()) {
                    return String.join("\n", lines);
                }
            }
        } catch (Exception ignored) {
            // 非 JSON 或部分截断尾块，原样退回文本解析
        }
        return raw;
    }

    private static String formatStructuredLogObject(JsonNode obj) {
        String ts = firstNonBlankText(obj, "time", "timestamp", "@timestamp", "ts");
        String method = firstNonBlankText(obj, "method", "httpMethod");
        String path = firstNonBlankText(obj, "path", "uri", "url");
        JsonNode statusNode = obj.has("status") ? obj.get("status") : obj.get("statusCode");
        if (!method.isBlank() && !path.isBlank() && statusNode != null && !statusNode.isNull()) {
            return (ts.isBlank() ? "" : ts + " ") + method + " " + path + " " + statusNode.asText();
        }
        String msg = firstNonBlankText(obj, "message", "msg", "log", "error");
        if (!msg.isBlank()) {
            String level = firstNonBlankText(obj, "level", "severity");
            return (ts.isBlank() ? "" : ts + " ") + (level.isBlank() ? "" : level + " ") + msg;
        }
        return obj.toString();
    }

    private static String firstNonBlankText(JsonNode obj, String... fields) {
        for (String field : fields) {
            JsonNode n = obj.get(field);
            if (n != null && !n.isNull() && !n.asText().isBlank()) {
                return n.asText().trim();
            }
        }
        return "";
    }

    /**
     * 综合提取结构化多语言堆栈与 HTTP 5xx / ERROR / WARN 日志证据：
     * 1) 对带时间戳的堆栈和日志做新鲜度过滤（无时间戳保持兼容不丢弃）；
     * 2) 命中堆栈后不再跳过 extractHttpOrErrorLogLines，确保慢 SQL / 内存泄漏 / CPU / 限流等 WARN 指标日志不丢失；
     * 3) 按时间戳倒序合并去重，并在 WARN 刷屏时保留少量槽位给新鲜堆栈/ERROR 证据。
     */
    List<RootExceptionEvidence> extractFromLogText(
            String safeText,
            String sourceName,
            String sourceType,
            String basePackage,
            int maxItems,
            Instant referenceNow,
            Duration maxAge) {
        if (safeText == null || safeText.isBlank() || maxItems <= 0) {
            return List.of();
        }
        int fetchLimit = Math.max(maxItems * 2, 12);
        List<RootExceptionEvidence> rawStacks = stackParserRegistry.parse(
                safeText, sourceName, sourceType, basePackage, fetchLimit);
        List<RootExceptionEvidence> freshStacks = new ArrayList<>();
        Set<String> stackTimestamps = new LinkedHashSet<>();
        Set<String> stackErrorTypes = new LinkedHashSet<>();
        for (RootExceptionEvidence ev : rawStacks) {
            if (!"GENERIC".equals(ev.language()) && ev.exceptionType() != null && !ev.exceptionType().isBlank()) {
                stackErrorTypes.add(ev.exceptionType());
            }
            Instant ts = parseEvidenceTimestamp(ev.timestamp());
            if (LogTimestampParser.isStale(ts, referenceNow, maxAge)) {
                continue;
            }
            if (ev.timestamp() != null && !"GENERIC".equals(ev.language())) {
                stackTimestamps.add(ev.timestamp());
            }
            freshStacks.add(ev);
        }

        List<RootExceptionEvidence> logLines = extractHttpOrErrorLogLines(
                safeText, sourceName, sourceType, fetchLimit, referenceNow, maxAge);

        List<RootExceptionEvidence> combined = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();
        for (RootExceptionEvidence ev : freshStacks) {
            if ("GENERIC".equals(ev.language()) && !logLines.isEmpty()) {
                continue; // 无堆栈时避免与下方更精确的 extractHttpOrErrorLogLines 重复
            }
            if (dedup.add(evidenceDedupKey(ev))) {
                combined.add(ev);
            }
        }
        for (RootExceptionEvidence ev : logLines) {
            if (ev.timestamp() != null && stackTimestamps.contains(ev.timestamp())
                    && isRedundantTracebackHeader(ev.rootMessage())) {
                continue;
            }
            if ("LOG_ERROR".equals(ev.exceptionType())
                    && (ev.rawExcerpt() == null || !ev.rawExcerpt().trim().startsWith("{"))
                    && isBareStackErrorEcho(ev.rootMessage(), stackErrorTypes)) {
                continue;
            }
            if (dedup.add(evidenceDedupKey(ev))) {
                combined.add(ev);
            }
        }

        boolean hasAnyTimestamp = combined.stream().anyMatch(e -> parseEvidenceTimestamp(e.timestamp()) != null);
        if (hasAnyTimestamp) {
            combined.sort(Comparator
                    .comparing((RootExceptionEvidence e) -> parseEvidenceTimestamp(e.timestamp()),
                            Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparingInt(ProjectProbeAdapter::evidencePriority));
        }

        if (combined.size() <= maxItems) {
            return List.copyOf(combined);
        }
        List<RootExceptionEvidence> topSlice = new ArrayList<>(combined.subList(0, maxItems));
        boolean allWarn = topSlice.stream().allMatch(e -> "LOG_WARN".equals(e.exceptionType()));
        if (allWarn) {
            List<RootExceptionEvidence> nonWarnTail = combined.subList(maxItems, combined.size()).stream()
                    .filter(e -> !"LOG_WARN".equals(e.exceptionType()))
                    .limit(Math.max(1, maxItems / 3))
                    .toList();
            if (!nonWarnTail.isEmpty()) {
                int keepWarn = Math.max(1, maxItems - nonWarnTail.size());
                List<RootExceptionEvidence> balanced = new ArrayList<>(topSlice.subList(0, keepWarn));
                balanced.addAll(nonWarnTail);
                return List.copyOf(balanced);
            }
        }
        return List.copyOf(topSlice);
    }

    /**
     * 摘要化 /health 响应体：先脱敏；<= 2048 字原样保留；超长 JSON 时优先压缩保留关键组件与诊断字段，避免截断丢失字段。
     */
    String summarizeActuatorBody(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return "";
        }
        String safeBody = redactor.redact(rawBody);
        String trimmed = safeBody.strip();
        if (trimmed.startsWith("{")) {
            try {
                JsonNode root = objectMapper.readTree(trimmed);
                if (root.isObject()) {
                    List<String> ranking = computeMultiFaultRanking(root);
                    if (safeBody.length() <= MAX_ACTUATOR_SUMMARY_CHARS) {
                        if (ranking.isEmpty()) {
                            return safeBody;
                        }
                        if (root instanceof com.fasterxml.jackson.databind.node.ObjectNode objNode) {
                            com.fasterxml.jackson.databind.node.ArrayNode arr = objectMapper.createArrayNode();
                            ranking.forEach(arr::add);
                            objNode.set("multi_fault_ranking", arr);
                            String enriched = objectMapper.writeValueAsString(objNode);
                            if (enriched.length() <= MAX_ACTUATOR_SUMMARY_CHARS) {
                                return enriched;
                            }
                        }
                        return safeBody;
                    }
                    Map<String, Object> compact = new LinkedHashMap<>();
                    for (String field : PRIORITY_HEALTH_FIELDS) {
                        JsonNode node = root.get(field);
                        if (node == null || node.isNull()) {
                            continue;
                        }
                        if ("components".equals(field) && node.isObject()) {
                            Map<String, String> compStatuses = new LinkedHashMap<>();
                            node.fields().forEachRemaining(e -> {
                                JsonNode v = e.getValue();
                                String st = v != null && v.isObject()
                                        ? v.path("status").asText("UNKNOWN")
                                        : (v != null && v.isTextual() ? v.asText("UNKNOWN") : "UNKNOWN");
                                compStatuses.put(e.getKey(), st);
                            });
                            compact.put(field, compStatuses);
                        } else {
                            compact.put(field, node);
                        }
                    }
                    if (!ranking.isEmpty()) {
                        compact.put("multi_fault_ranking", ranking);
                    }
                    root.fields().forEachRemaining(e -> {
                        if (!compact.containsKey(e.getKey()) && e.getValue() != null && !e.getValue().isNull()) {
                            if (e.getValue().isValueNode() && e.getValue().asText("").length() <= 128) {
                                compact.put(e.getKey(), e.getValue());
                            }
                        }
                    });
                    String compactedJson = objectMapper.writeValueAsString(compact);
                    if (compactedJson.length() <= MAX_ACTUATOR_SUMMARY_CHARS) {
                        return compactedJson;
                    }
                    return compactedJson.substring(0, MAX_ACTUATOR_SUMMARY_CHARS - 3) + "...";
                }
            } catch (Exception ignored) {
                // 回退纯文本截断
            }
        }
        if (safeBody.length() <= MAX_ACTUATOR_SUMMARY_CHARS) {
            return safeBody;
        }
        return safeBody.substring(0, MAX_ACTUATOR_SUMMARY_CHARS - 3) + "...";
    }

    /**
     * 多故障 / 级联（cascade）主次排序：
     * 按严重度（DOWN > DEGRADED）与依赖影响面（基础存储/缓存 > 核心服务/异步链路 > 外部/边缘/配置与资源）输出有序列表。
     */
    static List<String> computeMultiFaultRanking(JsonNode root) {
        if (root == null || !root.isObject()) {
            return List.of();
        }
        Map<String, String> abnormal = new LinkedHashMap<>();
        JsonNode downArr = root.get("down_components");
        if (downArr != null && downArr.isArray()) {
            for (JsonNode n : downArr) {
                if (n != null && n.isTextual() && !n.asText().isBlank()) {
                    abnormal.put(n.asText().trim(), "DOWN");
                }
            }
        }
        JsonNode degArr = root.get("degraded_components");
        if (degArr != null && degArr.isArray()) {
            for (JsonNode n : degArr) {
                if (n != null && n.isTextual() && !n.asText().isBlank()) {
                    abnormal.putIfAbsent(n.asText().trim(), "DEGRADED");
                }
            }
        }
        JsonNode comps = root.get("components");
        if (comps != null && comps.isObject()) {
            comps.fields().forEachRemaining(e -> {
                JsonNode v = e.getValue();
                String st = v != null && v.isObject()
                        ? v.path("status").asText("")
                        : (v != null && v.isTextual() ? v.asText("") : "");
                String upper = st.trim().toUpperCase(Locale.ROOT);
                if ("DOWN".equals(upper)) {
                    abnormal.put(e.getKey(), "DOWN");
                } else if ("DEGRADED".equals(upper) || "OUT_OF_SERVICE".equals(upper)) {
                    abnormal.putIfAbsent(e.getKey(), upper);
                }
            });
        }
        if (abnormal.size() < 2) {
            return List.of();
        }
        List<Map.Entry<String, String>> sorted = new ArrayList<>(abnormal.entrySet());
        sorted.sort(Comparator
                .comparingInt((Map.Entry<String, String> e) -> "DOWN".equals(e.getValue()) ? 0 : 1)
                .thenComparingInt(e -> blastRadiusTier(e.getKey()))
                .thenComparing(Map.Entry::getKey));
        List<String> ranked = new ArrayList<>(sorted.size());
        for (int i = 0; i < sorted.size(); i++) {
            Map.Entry<String, String> e = sorted.get(i);
            int tier = blastRadiusTier(e.getKey());
            String tierLabel = switch (tier) {
                case 1 -> "Tier1-基础依赖";
                case 2 -> "Tier2-异步/核心链路";
                default -> "Tier3-外部/边缘";
            };
            ranked.add("#" + (i + 1) + " " + e.getKey() + "(" + e.getValue() + "," + tierLabel + ")");
        }
        return List.copyOf(ranked);
    }

    private static int blastRadiusTier(String component) {
        String c = component == null ? "" : component.trim().toLowerCase(Locale.ROOT);
        if (c.contains("redis") || c.contains("db") || c.contains("mysql") || c.contains("postgres")
                || c.contains("mongo") || c.contains("storage") || c.contains("dns") || c.contains("net")) {
            return 1;
        }
        if (c.contains("api") || c.contains("gateway") || c.contains("queue") || c.contains("mq")
                || c.contains("kafka") || c.contains("worker") || c.contains("consumer")
                || c.contains("batch") || c.contains("scheduler")) {
            return 2;
        }
        return 3;
    }

    /**
     * 当日志不含完整多行堆栈或需要补充最新状态时，提取最近的 HTTP 5xx、ERROR/FATAL 与 WARN 指标日志行。
     */
    static List<RootExceptionEvidence> extractHttpOrErrorLogLines(
            String text, String sourceName, String sourceType, int maxItems) {
        return extractHttpOrErrorLogLines(text, sourceName, sourceType, maxItems, null, null);
    }

    static List<RootExceptionEvidence> extractHttpOrErrorLogLines(
            String text, String sourceName, String sourceType, int maxItems,
            Instant referenceNow, Duration maxAge) {
        if (text == null || text.isBlank() || maxItems <= 0) {
            return List.of();
        }
        String[] lines = text.split("\\R");
        List<RootExceptionEvidence> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = lines.length - 1; i >= 0 && out.size() < maxItems; i--) {
            String rawLine = lines[i];
            String line = rawLine.trim();
            if (line.isEmpty()) continue;
            // 跳过 Python Traceback 内部缩进帧/源码回显行（避免把堆栈里的 "error" 字符串误提取为独立 LOG_ERROR）
            if (rawLine.startsWith("  File \"") || rawLine.startsWith("    ")) {
                continue;
            }

            String jsonLevel = extractJsonField(line, "level", "severity");
            String jsonMsg = extractJsonField(line, "msg", "message", "event", "error");
            String inspectText = (jsonMsg != null && !jsonMsg.isBlank()) ? jsonMsg : line;

            boolean is5xx = HTTP_5XX_PATTERN.matcher(inspectText).find();
            boolean isErr;
            boolean isWarn;
            if (jsonLevel != null && !jsonLevel.isBlank()) {
                String lvl = jsonLevel.trim().toUpperCase(Locale.ROOT);
                isErr = "ERROR".equals(lvl) || "FATAL".equals(lvl) || "CRITICAL".equals(lvl) || "ERR".equals(lvl)
                        || inspectText.toLowerCase(Locale.ROOT).contains("fault enabled");
                isWarn = !isErr && ("WARN".equals(lvl) || "WARNING".equals(lvl));
            } else {
                isErr = ERROR_TEXT_PATTERN.matcher(inspectText).find();
                isWarn = !isErr && WARN_TEXT_PATTERN.matcher(inspectText).find();
            }
            if (!is5xx && !isErr && !isWarn) continue;

            Instant ts = LogTimestampParser.extractTimestamp(line);
            if (ts == null && i > 0 && isTracebackContinuationLine(lines[i - 1])) {
                ts = resolvePrecedingTracebackTimestamp(lines, i - 1);
            }
            if (LogTimestampParser.isStale(ts, referenceNow, maxAge)) {
                continue;
            }
            String tsIso = ts != null ? ts.toString() : null;

            // 按去掉 ISO / Unix epoch 时间戳后的内容去重，优先保留最近一条
            String dedupKey = line
                    .replaceFirst("^\\d{4}-\\d{2}-\\d{2}T\\S+\\s+", "")
                    .replaceAll("\"ts\"\\s*:\\s*\\d+(?:\\.\\d+)?", "\"ts\":0")
                    .replaceAll("\"timestamp\"\\s*:\\s*\\d+(?:\\.\\d+)?", "\"timestamp\":0")
                    .replaceAll("\"@timestamp\"\\s*:\\s*\"[^\"]+\"", "\"@timestamp\":\"\"")
                    .replaceAll("\"time\"\\s*:\\s*\"[^\"]+\"", "\"time\":\"\"");
            if (!seen.add(dedupKey)) continue;

            String excerpt = line.length() > 300 ? line.substring(0, 300) + "..." : line;
            String rootMsg = (jsonMsg != null && !jsonMsg.isBlank())
                    ? (jsonMsg.length() > 300 ? jsonMsg.substring(0, 300) + "..." : jsonMsg)
                    : excerpt;
            String exType = is5xx ? "HTTP_5XX" : (isErr ? "LOG_ERROR" : "LOG_WARN");
            out.add(new RootExceptionEvidence(
                    sourceName,
                    sourceType,
                    is5xx ? "HTTP_LOG" : "GENERIC_LOG",
                    exType,
                    rootMsg,
                    null,
                    null,
                    null,
                    List.of(),
                    excerpt,
                    tsIso
            ));
        }
        return out;
    }

    static void extractKeyPrometheusLines(String body, Map<String, String> target) {
        if (body == null || body.isBlank() || target == null) {
            return;
        }
        List<Map.Entry<String, String>> tier1 = new ArrayList<>();
        List<Map.Entry<String, String>> tier2 = new ArrayList<>();
        for (String line : body.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            Matcher m = PROM_LINE_PATTERN.matcher(trimmed);
            if (!m.matches()) continue;
            String key = m.group(1);
            String value = m.group(2);
            String metricName = key.contains("{") ? key.substring(0, key.indexOf('{')) : key;
            if (isNoisyPrometheusMetric(metricName)) {
                continue;
            }
            if (isHighSignalPrometheusMetric(metricName, value)) {
                tier1.add(Map.entry(key, value));
            } else {
                tier2.add(Map.entry(key, value));
            }
        }
        for (Map.Entry<String, String> e : tier1) {
            if (target.size() >= MAX_KEY_METRICS) return;
            target.put(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, String> e : tier2) {
            if (target.size() >= MAX_KEY_METRICS) return;
            target.put(e.getKey(), e.getValue());
        }
    }

    private static boolean isNoisyPrometheusMetric(String name) {
        return name.endsWith("_bucket")
                || name.endsWith("_created")
                || name.startsWith("go_gc_")
                || name.startsWith("python_gc_")
                || name.equals("python_info")
                || name.startsWith("jvm_classes_")
                || name.startsWith("jvm_buffer_");
    }

    private static boolean isHighSignalPrometheusMetric(String metricName, String value) {
        if (metricName.equals("up")
                || metricName.endsWith("_up")
                || metricName.equals("fault_enabled")
                || metricName.endsWith("_fault_enabled")
                || metricName.equals("active_faults")
                || metricName.startsWith("fault_")
                || metricName.startsWith("db_")
                || metricName.startsWith("redis_")
                || metricName.startsWith("cache_")
                || metricName.startsWith("degraded_")
                || metricName.startsWith("queue_")
                || metricName.startsWith("dlq_")
                || metricName.startsWith("jobs_")
                || metricName.startsWith("batch_")
                || metricName.startsWith("ws_")
                || metricName.startsWith("upstream_")
                || metricName.startsWith("cert_")
                || metricName.startsWith("tls_")
                || metricName.startsWith("leaked_")
                || metricName.startsWith("memory_")
                || metricName.startsWith("cpu_")
                || metricName.startsWith("rate_limited")
                || metricName.startsWith("request_rate")
                || metricName.startsWith("compose_")
                || metricName.startsWith("downstream_")
                || metricName.startsWith("worker_")
                || metricName.startsWith("origin_")
                || metricName.startsWith("http_")
                || metricName.startsWith("jvm_memory_used_bytes")
                || metricName.startsWith("jvm_threads_live_threads")
                || metricName.startsWith("hikaricp_connections_active")
                || metricName.startsWith("hikaricp_connections_pending")
                || metricName.equals("process_cpu_usage")
                || metricName.equals("process_resident_memory_bytes")
                || metricName.equals("uptime_seconds")) {
            return true;
        }
        if (metricName.contains("_error") || metricName.contains("_failure") || metricName.contains("_reject")) {
            try {
                return Double.parseDouble(value) > 0.0;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return false;
    }

    private static Instant parseEvidenceTimestamp(String ts) {
        return ts == null || ts.isBlank() ? null : LogTimestampParser.parseIsoFlexible(ts);
    }

    private static int evidencePriority(RootExceptionEvidence e) {
        if (e.sourceFile() != null && !e.sourceFile().isBlank()) return 0;
        if ("HTTP_5XX".equals(e.exceptionType())) return 1;
        if ("LOG_ERROR".equals(e.exceptionType())) return 2;
        if ("LOG_WARN".equals(e.exceptionType())) return 3;
        return 4;
    }

    private static String evidenceDedupKey(RootExceptionEvidence e) {
        return e.exceptionType() + "|" + e.sourceFile() + "|" + e.lineNumber() + "|"
                + (e.rootMessage() != null ? e.rootMessage() : "");
    }

    private static boolean isRedundantTracebackHeader(String msg) {
        if (msg == null) return false;
        String trimmed = msg.trim();
        if (REDUNDANT_TRACEBACK_HEADER.matcher(trimmed).matches()) {
            return true;
        }
        return trimmed.contains("(see traceback below)");
    }

    private static boolean isTracebackContinuationLine(String rawLine) {
        return rawLine != null && (rawLine.startsWith("  ") || rawLine.startsWith("\t"));
    }

    private static Instant resolvePrecedingTracebackTimestamp(String[] lines, int startIdx) {
        int scanned = 0;
        for (int j = startIdx; j >= 0 && scanned < 80; j--, scanned++) {
            String raw = lines[j];
            String trimmed = raw.trim();
            if (trimmed.isEmpty()
                    || raw.startsWith("  ")
                    || raw.startsWith("\t")
                    || trimmed.startsWith("Traceback (most recent call last):")
                    || trimmed.startsWith("The above exception was the direct cause")
                    || trimmed.startsWith("During handling of the above exception")) {
                continue;
            }
            Instant headerTs = LogTimestampParser.extractTimestamp(trimmed);
            if (headerTs != null) {
                return headerTs;
            }
            // 再允许跨过一条无时间戳的裸中间异常（如 chained exception 的 socket.gaierror）
            if (trimmed.matches("^[A-Za-z_][A-Za-z0-9_.]*(?:Error|Exception|Warning):.*")) {
                continue;
            }
            return null;
        }
        return null;
    }

    private static boolean isBareStackErrorEcho(String msg, Set<String> stackErrorTypes) {
        if (msg == null || stackErrorTypes.isEmpty()) return false;
        String trimmed = msg.trim();
        for (String errType : stackErrorTypes) {
            if (trimmed.equals(errType) || trimmed.startsWith(errType + ":")) {
                return true;
            }
        }
        return false;
    }

    private static String extractJsonField(String line, String... fields) {
        if (line == null || !line.startsWith("{")) {
            return null;
        }
        for (String f : fields) {
            Pattern p = Pattern.compile("\"" + Pattern.quote(f) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
            Matcher m = p.matcher(line);
            if (m.find()) {
                return m.group(1)
                        .replace("\\\"", "\"")
                        .replace("\\n", " ")
                        .replace("\\\\", "\\");
            }
        }
        return null;
    }
}
