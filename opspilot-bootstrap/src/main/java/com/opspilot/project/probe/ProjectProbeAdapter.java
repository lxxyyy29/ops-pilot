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
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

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
                containerNamesByNodeId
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
                List<RootExceptionEvidence> parsed = stackParserRegistry.parse(
                        safeText,
                        src.name() != null && !src.name().isBlank() ? src.name() : src.pathOrTarget(),
                        type,
                        profile.basePackage(),
                        safeLimit - allFound.size()
                );
                if (parsed.isEmpty()) {
                    parsed = extractHttpOrErrorLogLines(
                            safeText,
                            src.name() != null && !src.name().isBlank() ? src.name() : src.pathOrTarget(),
                            type,
                            safeLimit - allFound.size()
                    );
                }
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
        return readSourceWindowFromRoot(profile.projectKey(), repoRoot, relativePath, focusLine, radiusLines);
    }

    /**
     * 核心只读源码/配置最小窗口读取（可供单测直接验证沙箱、黑名单、脱敏与 ±25 行截断）
     */
    public SourceSnippetEvidence readSourceWindowFromRoot(
            String projectKey,
            Path verifiedRoot,
            String relativePath,
            Integer focusLine,
            int radiusLines) {
        if (relativePath == null || relativePath.isBlank() || relativePath.indexOf('\0') >= 0) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "目标相对路径不能为空");
        }
        String normalizedRel = relativePath.trim().replace('\\', '/');
        if (normalizedRel.startsWith("/") || normalizedRel.matches("^[A-Za-z]:/.*")) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "安全沙箱拦截：仅允许传入项目内相对路径，禁止绝对路径: " + relativePath);
        }

        Path candidate = verifiedRoot.resolve(normalizedRel).normalize();
        if (!candidate.startsWith(verifiedRoot)) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "路径穿越拦截：目标文件超出项目根目录范围: " + relativePath);
        }

        // 若直接相对路径不存在（例如堆栈只给出 com/acme/OrderService.java），在项目内按后缀安全定位
        if (!Files.exists(candidate)) {
            Path located = locateByRelativeSuffix(verifiedRoot, normalizedRel);
            if (located != null) {
                candidate = located;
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
            try {
                URI uri = securityValidator.validateRemoteHttpUrl(cfg.actuatorHealthUrl(), "actuatorHealthUrl");
                HttpResponse<String> resp = httpClient.send(
                        HttpRequest.newBuilder(uri).timeout(Duration.ofMillis(5000)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                // 收到任意 HTTP 响应都说明 Actuator 端口可达，即使健康状态是 503 DOWN
                actuatorReachable = true;
                String safeBody = redactor.redact(resp.body());
                actuatorSummary = safeBody.length() > 400 ? safeBody.substring(0, 400) + "..." : safeBody;
                try {
                    actuatorStatus = objectMapper.readTree(resp.body()).path("status").asText("HTTP_" + resp.statusCode());
                } catch (Exception ignored) {
                    actuatorStatus = "HTTP_" + resp.statusCode();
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
                "当前项目 sourceMode=NONE，未配置本地源码或远端 Git 仓库");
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
        if (authHeaderEnv != null && !authHeaderEnv.isBlank()) {
            String spec = authHeaderEnv.trim();
            String headerName = "Authorization";
            String envName = spec;
            int colon = spec.indexOf(':');
            if (colon > 0) {
                headerName = spec.substring(0, colon).trim();
                envName = spec.substring(colon + 1).trim();
            }
            if (!envName.isEmpty() && isAllowedCustomAuthHeader(headerName)) {
                String tokenVal = System.getenv(envName);
                if (tokenVal != null && !tokenVal.isBlank()) {
                    String headerVal = "Authorization".equalsIgnoreCase(headerName)
                            ? (tokenVal.startsWith("Bearer ") ? tokenVal : "Bearer " + tokenVal)
                            : tokenVal;
                    builder.header(headerName, headerVal);
                }
            }
        }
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

    private static boolean isAllowedCustomAuthHeader(String headerName) {
        if (headerName == null || !headerName.matches("[A-Za-z0-9-]+")) {
            return false;
        }
        String lower = headerName.toLowerCase(Locale.ROOT);
        return !lower.equals("host")
                && !lower.equals("content-length")
                && !lower.equals("transfer-encoding")
                && !lower.equals("connection")
                && !lower.equals("cookie");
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
     * 当日志不含完整多行堆栈时，兜底提取最近的 HTTP 5xx 或明确 ERROR/FATAL/fault enabled 行。
     */
    static List<RootExceptionEvidence> extractHttpOrErrorLogLines(
            String text, String sourceName, String sourceType, int maxItems) {
        if (text == null || text.isBlank() || maxItems <= 0) {
            return List.of();
        }
        String[] lines = text.split("\\R");
        List<RootExceptionEvidence> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = lines.length - 1; i >= 0 && out.size() < maxItems; i--) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            boolean is5xx = line.matches(".*\\b(?:GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\s+\\S+\\s+5\\d{2}\\b.*");
            boolean isErr = line.matches(".*(?i)\\b(ERROR|FATAL|CRITICAL|fault enabled)\\b.*");
            if (!is5xx && !isErr) continue;
            // 按去掉 ISO 时间戳后的内容去重，优先保留最近一条
            String dedupKey = line.replaceFirst("^\\d{4}-\\d{2}-\\d{2}T\\S+\\s+", "");
            if (!seen.add(dedupKey)) continue;
            String excerpt = line.length() > 300 ? line.substring(0, 300) + "..." : line;
            out.add(new RootExceptionEvidence(
                    sourceName,
                    sourceType,
                    is5xx ? "HTTP_LOG" : "GENERIC_LOG",
                    is5xx ? "HTTP_5XX" : "LOG_ERROR",
                    excerpt,
                    null,
                    null,
                    null,
                    List.of(),
                    excerpt
            ));
        }
        return out;
    }

    private static void extractKeyPrometheusLines(String body, Map<String, String> target) {
        for (String line : body.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            int space = trimmed.lastIndexOf(' ');
            if (space <= 0 || target.size() >= 16) continue;
            String key = trimmed.substring(0, space);
            String metricName = key.contains("{") ? key.substring(0, key.indexOf('{')) : key;
            if (metricName.startsWith("jvm_memory_used_bytes")
                    || metricName.startsWith("jvm_threads_live_threads")
                    || metricName.startsWith("hikaricp_connections_active")
                    || metricName.startsWith("hikaricp_connections_pending")
                    || metricName.startsWith("http_server_requests_seconds_count")
                    || metricName.equals("http_requests_total")
                    || metricName.equals("http_errors_total")
                    || metricName.equals("http_server_requests_total")
                    || metricName.equals("up")
                    || metricName.equals("fault_enabled")
                    || metricName.endsWith("_fault_enabled")
                    || metricName.equals("process_cpu_usage")
                    || metricName.equals("process_resident_memory_bytes")
                    || metricName.equals("uptime_seconds")) {
                target.put(key, trimmed.substring(space + 1));
            }
        }
    }
}
