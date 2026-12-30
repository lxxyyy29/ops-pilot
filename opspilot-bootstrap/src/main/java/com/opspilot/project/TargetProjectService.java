package com.opspilot.project;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsTargetProject;
import com.opspilot.alert.mapper.OpsTargetProjectMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.project.TargetProjectModels.LogSourceConfig;
import com.opspilot.project.TargetProjectModels.ProbeConfig;
import com.opspilot.project.TargetProjectModels.ProbeOutcome;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.ProjectStatusSnapshot;
import com.opspilot.project.TargetProjectModels.ProjectUpsertRequest;
import com.opspilot.notify.NotifyCrypto;
import com.opspilot.project.TargetProjectModels.RemediationWebhookConfig;
import com.opspilot.project.TargetProjectModels.SignalConfig;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import com.opspilot.project.TopologyRootCauseReducer.ReductionResult;
import com.opspilot.project.probe.SafeCommandRunner;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 通用接入项目档案管理与拓扑探活服务：
 * - 启动时自动保障控制面表结构幂等就绪，并预置 ragent-local 默认档案（含完整 dependsOn 依赖边）
 * - 提供 CRUD + 安全白名单校验 + 并发拓扑探活 + 确定性依赖根因归约
 */
@Service
public class TargetProjectService {

    private static final Logger log = LoggerFactory.getLogger(TargetProjectService.class);
    private static final Set<String> ALLOWED_SOURCE_MODES = Set.of("NONE", "LOCAL_PATH", "REMOTE_GIT");
    private static final Set<String> ALLOWED_LOG_TYPES = Set.of("LOCAL_FILE", "DOCKER_CONTAINER", "REMOTE_HTTP_TAIL");

    private final OpsTargetProjectMapper projectMapper;
    private final JdbcTemplate opspilotJdbcTemplate;
    private final ProjectSecurityValidator securityValidator;
    private final TopologyRootCauseReducer rootCauseReducer;
    private final ObjectMapper objectMapper;
    private final SafeCommandRunner commandRunner;
    private final NotifyCrypto secretCrypto;
    private final String defaultRagentRootDir;
    private final boolean standaloneEnabled;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(1200))
            .build();

    private final ExecutorService probeExecutor = Executors.newFixedThreadPool(12, r -> {
        Thread t = new Thread(r, "ops-project-probe");
        t.setDaemon(true);
        return t;
    });

    public TargetProjectService(
            OpsTargetProjectMapper projectMapper,
            @Qualifier("opspilotJdbcTemplate") JdbcTemplate opspilotJdbcTemplate,
            ProjectSecurityValidator securityValidator,
            TopologyRootCauseReducer rootCauseReducer,
            ObjectMapper objectMapper,
            SafeCommandRunner commandRunner,
            NotifyCrypto secretCrypto,
            @Value("${opspilot.targets.ragent.root-dir:}") String defaultRagentRootDir) {
        this(projectMapper, opspilotJdbcTemplate, securityValidator, rootCauseReducer,
                objectMapper, commandRunner, secretCrypto, defaultRagentRootDir, false);
    }

    @Autowired
    public TargetProjectService(
            OpsTargetProjectMapper projectMapper,
            @Qualifier("opspilotJdbcTemplate") JdbcTemplate opspilotJdbcTemplate,
            ProjectSecurityValidator securityValidator,
            TopologyRootCauseReducer rootCauseReducer,
            ObjectMapper objectMapper,
            SafeCommandRunner commandRunner,
            NotifyCrypto secretCrypto,
            @Value("${opspilot.targets.ragent.root-dir:}") String defaultRagentRootDir,
            @Value("${opspilot.standalone.enabled:false}") boolean standaloneEnabled) {
        this.projectMapper = projectMapper;
        this.opspilotJdbcTemplate = opspilotJdbcTemplate;
        this.securityValidator = securityValidator;
        this.rootCauseReducer = rootCauseReducer;
        this.objectMapper = objectMapper;
        this.commandRunner = commandRunner;
        this.secretCrypto = secretCrypto;
        this.defaultRagentRootDir = defaultRagentRootDir;
        this.standaloneEnabled = standaloneEnabled;
    }

    @PostConstruct
    public void initializeSchemaAndDefaultProfiles() {
        ensureSchemaExists();
        if (!standaloneEnabled) {
            seedDefaultRagentProfileIfAbsent();
            migrateLegacyRagentProfileIfNeeded();
        } else {
            log.info("Standalone 模式：跳过预置 ragent-local 示例项目档案（保留已有用户数据）");
        }
    }

    public List<ProjectProfileDto> listProjects() {
        return projectMapper.selectAllOrdered().stream()
                .map(this::toDto)
                .toList();
    }

    public ProjectProfileDto getProject(Long id) {
        OpsTargetProject entity = projectMapper.selectById(id);
        if (entity == null) {
            throw new BizException(ErrorCode.PROJECT_NOT_FOUND, "项目不存在: id=" + id);
        }
        return toDto(entity);
    }

    public ProjectProfileDto getProjectByKey(String projectKey) {
        OpsTargetProject entity = projectMapper.selectByProjectKey(projectKey);
        if (entity == null) {
            throw new BizException(ErrorCode.PROJECT_NOT_FOUND, "项目不存在: projectKey=" + projectKey);
        }
        return toDto(entity);
    }

    public ProjectProfileDto createProject(ProjectUpsertRequest req) {
        validateUpsertRequest(req);
        String normalizedKey = req.projectKey().trim();
        if (projectMapper.selectByProjectKey(normalizedKey) != null) {
            throw new BizException(ErrorCode.PROJECT_KEY_CONFLICT, "projectKey 已存在: " + normalizedKey);
        }

        OpsTargetProject entity = new OpsTargetProject();
        applyRequest(entity, req);
        LocalDateTime now = LocalDateTime.now();
        entity.setCreateTime(now);
        entity.setUpdateTime(now);
        projectMapper.insert(entity);
        log.info("创建通用接入项目档案: id={}, projectKey={}, nodes={}",
                entity.getId(), entity.getProjectKey(), req.topology() != null ? req.topology().size() : 0);
        return toDto(entity);
    }

    public ProjectProfileDto updateProject(Long id, ProjectUpsertRequest req) {
        OpsTargetProject existing = projectMapper.selectById(id);
        if (existing == null) {
            throw new BizException(ErrorCode.PROJECT_NOT_FOUND, "项目不存在: id=" + id);
        }
        validateUpsertRequest(req);

        String normalizedKey = req.projectKey().trim();
        OpsTargetProject conflict = projectMapper.selectByProjectKey(normalizedKey);
        if (conflict != null && !conflict.getId().equals(id)) {
            throw new BizException(ErrorCode.PROJECT_KEY_CONFLICT, "projectKey 已被其他项目占用: " + normalizedKey);
        }

        applyRequest(existing, req);
        existing.setUpdateTime(LocalDateTime.now());
        projectMapper.updateById(existing);
        return toDto(existing);
    }

    public void deleteProject(Long id) {
        OpsTargetProject existing = projectMapper.selectById(id);
        if (existing == null) {
            throw new BizException(ErrorCode.PROJECT_NOT_FOUND, "项目不存在: id=" + id);
        }
        projectMapper.deleteById(id);
        log.info("删除通用接入项目档案: id={}, projectKey={}", id, existing.getProjectKey());
    }

    /**
     * 并发探测项目全部拓扑节点并执行确定性依赖根因归约
     */
    public ProjectStatusSnapshot inspectProjectStatus(Long id) {
        ProjectProfileDto profile = getProject(id);
        List<TopologyNode> nodes = profile.topology();
        Map<String, String> containerStates = inspectBoundContainerStates(nodes);

        Map<String, CompletableFuture<ProbeOutcome>> futureMap = new LinkedHashMap<>();
        for (TopologyNode node : nodes) {
            futureMap.put(node.id(), CompletableFuture.supplyAsync(
                    () -> probeNode(node, containerStates), probeExecutor));
        }

        Map<String, ProbeOutcome> outcomes = new LinkedHashMap<>();
        for (Map.Entry<String, CompletableFuture<ProbeOutcome>> entry : futureMap.entrySet()) {
            outcomes.put(entry.getKey(), entry.getValue().join());
        }

        ReductionResult reduced = rootCauseReducer.reduce(nodes, outcomes);
        int upCount = (int) reduced.components().stream().filter(c -> c.up()).count();
        int total = reduced.components().size();
        String overall = total == 0 ? "HEALTHY"
                : (upCount == total ? "HEALTHY" : (upCount == 0 ? "DOWN" : "DEGRADED"));

        return new ProjectStatusSnapshot(
                profile.id(),
                profile.projectKey(),
                profile.displayName(),
                profile.projectType(),
                profile.sourceMode(),
                overall,
                upCount,
                total,
                Instant.now().toString(),
                reduced.components(),
                reduced.rootCauseCandidates(),
                reduced.cascadingNodes()
        );
    }

    /**
     * 对绑定了 Docker 容器的拓扑节点做一次批量运行态核验：
     * Docker 端口映射（docker-proxy）在容器 paused 时仍可能完成 TCP 三次握手，
     * 单靠端口连通会把 docker pause 假死误判为 HEALTHY，因此需要用容器真实状态兜底。
     */
    private Map<String, String> inspectBoundContainerStates(List<TopologyNode> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return Map.of();
        }
        List<String> containerNames = new ArrayList<>();
        for (TopologyNode node : nodes) {
            String name = node.containerName();
            if (name == null || name.isBlank()) {
                continue;
            }
            try {
                securityValidator.validateContainerName(name);
                String trimmed = name.trim();
                if (!containerNames.contains(trimmed)) {
                    containerNames.add(trimmed);
                }
            } catch (Exception ex) {
                log.debug("拓扑节点容器名未通过校验，跳过状态核验: node={}, container={}, err={}",
                        node.id(), name, ex.getMessage());
            }
        }
        if (containerNames.isEmpty()) {
            return Map.of();
        }
        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        cmd.add("inspect");
        cmd.add("--format");
        cmd.add("{{.Name}}|{{.State.Status}}");
        cmd.addAll(containerNames);
        try {
            SafeCommandRunner.CommandOutput out = commandRunner.run(
                    cmd, null, 2500L, SafeCommandRunner.DEFAULT_MAX_BYTES);
            return parseDockerContainerStates(out != null ? out.output() : null);
        } catch (Exception ex) {
            log.debug("批量查询容器状态失败，回退为纯端口探测: err={}", ex.getMessage());
            return Map.of();
        }
    }

    static Map<String, String> parseDockerContainerStates(String output) {
        Map<String, String> states = new LinkedHashMap<>();
        if (output == null || output.isBlank()) {
            return states;
        }
        for (String rawLine : output.split("\\R")) {
            String line = rawLine.trim();
            int sep = line.indexOf('|');
            if (sep <= 0 || sep >= line.length() - 1) {
                continue;
            }
            String name = line.substring(0, sep).trim();
            if (name.startsWith("/")) {
                name = name.substring(1);
            }
            String status = line.substring(sep + 1).trim().toLowerCase(Locale.ROOT);
            if (!name.isBlank() && !status.isBlank()) {
                states.put(name, status);
            }
        }
        return states;
    }

    static String unavailableContainerDetail(String state) {
        if (state == null || state.isBlank()) {
            return null;
        }
        return switch (state.trim().toLowerCase(Locale.ROOT)) {
            case "paused" -> "容器处于暂停状态（paused · docker pause），进程被冻结，端口连通不代表服务可用";
            case "exited" -> "容器已退出（exited），服务不可用";
            case "dead" -> "容器处于 dead 状态，服务不可用";
            case "created" -> "容器已创建但尚未启动（created）";
            case "restarting" -> "容器正在重启（restarting），服务暂不可用";
            case "removing" -> "容器正在被移除（removing）";
            default -> null;
        };
    }

    private ProbeOutcome probeNode(TopologyNode node, Map<String, String> containerStates) {
        String protocol = node.protocol() == null ? "HTTP" : node.protocol().toUpperCase(Locale.ROOT);
        long start = System.currentTimeMillis();
        ProbeOutcome outcome = "TCP".equals(protocol)
                ? probeTcp(node.endpoint())
                : probeHttp(node.endpoint(), node.accept4xxAsAlive());
        String containerName = node.containerName();
        if (containerName != null && !containerName.isBlank()) {
            String state = containerStates.get(containerName.trim());
            String blockingDetail = unavailableContainerDetail(state);
            if (blockingDetail != null) {
                long elapsed = Math.max(1L, System.currentTimeMillis() - start);
                return new ProbeOutcome(false, elapsed, blockingDetail);
            }
        }
        return outcome;
    }

    private ProbeOutcome probeHttp(String url, boolean accept4xxAsAlive) {
        long start = System.currentTimeMillis();
        URI uri = URI.create(url);
        try {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMillis(2500))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            int code = resp.statusCode();
            boolean httpOk = (code >= 200 && code < 400) || (accept4xxAsAlive && code >= 400 && code < 500);
            if (httpOk) {
                if (code >= 200 && code < 400) {
                    HealthAssertionResult assertion = evaluateHealthBodyAssertions(resp.body(), objectMapper);
                    if (!assertion.healthy()) {
                        return new ProbeOutcome(false, elapsed, assertion.summary());
                    }
                }
                return new ProbeOutcome(true, elapsed, "服务在线（HTTP " + code + "，" + elapsed + "ms）");
            }
            String detail;
            if (code == 503) {
                String bodyHint = describe503Body(resp.body());
                detail = bodyHint != null
                        ? "服务在线但健康检查返回 HTTP 503（" + bodyHint + "）"
                        : "服务在线但健康检查返回 HTTP 503（依赖处于 DOWN）";
            } else {
                detail = "响应异常（HTTP " + code + "）";
            }
            return new ProbeOutcome(false, elapsed, detail);
        } catch (HttpTimeoutException ex) {
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            if (isHealthCheckUri(uri)) {
                OriginLiveness liveness = probeOriginLiveness(uri, httpClient);
                if (liveness.httpAlive()) {
                    return new ProbeOutcome(false, elapsed,
                            "服务进程在线但健康检查超时（>2500ms，根路径 / 响应 HTTP " + liveness.statusCode()
                                    + "，" + liveness.latencyMs() + "ms，疑似下游依赖不可达导致健康检查阻塞）");
                }
                if (liveness.tcpConnectable()) {
                    return new ProbeOutcome(false, elapsed,
                            "端口可连接但健康检查超时（>2500ms，根路径无响应，服务可能假死或连接池/线程池耗尽）");
                }
                return new ProbeOutcome(false, elapsed, "请求超时且端口不可达（>2500ms，目标服务可能离线或网络中断）");
            }
            return new ProbeOutcome(false, elapsed, "请求超时（>2500ms，服务可能假死或健康检查阻塞）");
        } catch (Exception ex) {
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return new ProbeOutcome(false, elapsed, "连接失败（服务未启动或端口未监听）");
        }
    }

    public record HealthAssertionResult(boolean healthy, List<String> anomalyTags, String summary) {
    }

    public record OriginLiveness(boolean httpAlive, boolean tcpConnectable, int statusCode, long latencyMs) {
    }

    public static final double WORKER_HEARTBEAT_STALE_SEC = 15.0;
    public static final double WORKER_HEARTBEAT_STALLED_WITH_BACKLOG_SEC = 10.0;
    public static final double QUEUE_BACKLOG_THRESHOLD = 10.0;
    public static final double BATCH_SUCCESS_STALE_SEC = 120.0;

    public static HealthAssertionResult evaluateHealthBodyAssertions(String body, ObjectMapper mapper) {
        if (body == null || body.isBlank() || mapper == null) {
            return new HealthAssertionResult(true, List.of(), null);
        }
        String trimmed = body.strip();
        if (!trimmed.startsWith("{")) {
            return new HealthAssertionResult(true, List.of(), null);
        }
        try {
            com.fasterxml.jackson.databind.JsonNode root = mapper.readTree(trimmed);
            if (!root.isObject()) {
                return new HealthAssertionResult(true, List.of(), null);
            }
            List<String> tags = new ArrayList<>();
            List<String> details = new ArrayList<>();
            boolean workerIssue = false;

            String status = root.path("status").asText("").trim().toUpperCase(Locale.ROOT);
            if ("DOWN".equals(status) || "DEGRADED".equals(status)
                    || "OUT_OF_SERVICE".equals(status) || "ERROR".equals(status) || "UNHEALTHY".equals(status)) {
                tags.add("health:status=" + status);
            }

            com.fasterxml.jackson.databind.JsonNode comps = root.get("components");
            if (comps != null && comps.isObject()) {
                comps.fields().forEachRemaining(entry -> {
                    String name = entry.getKey();
                    com.fasterxml.jackson.databind.JsonNode val = entry.getValue();
                    String compStatus = val != null && val.isObject()
                            ? val.path("status").asText("")
                            : (val != null && val.isTextual() ? val.asText("") : "");
                    String upper = compStatus.trim().toUpperCase(Locale.ROOT);
                    if ("DOWN".equals(upper) || "DEGRADED".equals(upper) || "OUT_OF_SERVICE".equals(upper)) {
                        tags.add("component:" + name + "=" + upper);
                    }
                });
            }

            com.fasterxml.jackson.databind.JsonNode queueNode = root.get("queue");
            Double hbAge = firstNumericField(queueNode, "worker_heartbeat_age_seconds");
            if (hbAge == null) {
                hbAge = firstNumericField(root, "worker_heartbeat_age_seconds");
            }
            Double queueDepth = firstNumericField(queueNode, "depth");
            if (queueDepth == null) {
                queueDepth = firstNumericField(root, "queue_depth");
            }
            String consumerStatus = queueNode != null && queueNode.isObject()
                    ? queueNode.path("consumer").asText("").trim().toUpperCase(Locale.ROOT)
                    : "";
            if ("DOWN".equals(consumerStatus) || "DEGRADED".equals(consumerStatus)) {
                tags.add("queue:consumer=" + consumerStatus);
                workerIssue = true;
            }
            if (hbAge != null && hbAge >= WORKER_HEARTBEAT_STALE_SEC) {
                tags.add("queue:worker_heartbeat_stale");
                details.add("worker_heartbeat_age_seconds=" + formatNum(hbAge) + "s");
                workerIssue = true;
            } else if (hbAge != null && hbAge >= WORKER_HEARTBEAT_STALLED_WITH_BACKLOG_SEC
                    && queueDepth != null && queueDepth > 0.0) {
                tags.add("queue:worker_stalled_with_backlog");
                details.add("worker_heartbeat_age_seconds=" + formatNum(hbAge) + "s");
                workerIssue = true;
            }
            if (queueDepth != null && queueDepth >= QUEUE_BACKLOG_THRESHOLD) {
                tags.add("queue:backlog");
                details.add("queue_depth=" + formatNum(queueDepth));
                workerIssue = true;
            } else if (queueDepth != null && queueDepth > 0.0 && workerIssue) {
                details.add("queue_depth=" + formatNum(queueDepth));
            }

            com.fasterxml.jackson.databind.JsonNode batchNode = root.get("batch");
            Double consecFail = firstNumericField(batchNode, "consecutive_failures");
            if (consecFail == null) {
                consecFail = firstNumericField(root, "batch_consecutive_failures");
            }
            if (consecFail != null && consecFail > 0.0) {
                tags.add("batch:consecutive_failures");
                details.add("batch_consecutive_failures=" + formatNum(consecFail));
                workerIssue = true;
            }
            Double batchAge = firstNumericField(batchNode, "last_success_age_seconds");
            if (batchAge == null) {
                batchAge = firstNumericField(root, "batch_last_success_age_seconds");
            }
            if (batchAge != null && batchAge >= BATCH_SUCCESS_STALE_SEC) {
                tags.add("batch:last_success_stale");
                details.add("batch_last_success_age_seconds=" + formatNum(batchAge) + "s");
                workerIssue = true;
            }

            if (tags.isEmpty()) {
                return new HealthAssertionResult(true, List.of(), null);
            }
            StringBuilder summary = new StringBuilder();
            summary.append("服务在线但健康检查语义断言异常（status=DEGRADED, anomalies=[")
                    .append(String.join(",", tags)).append("]");
            if (!details.isEmpty()) {
                summary.append(", detail={").append(String.join(", ", details)).append("}");
            }
            if (workerIssue) {
                summary.append("，疑似 queue/batch worker 心跳陈旧或消费停滞");
            }
            summary.append("）");
            return new HealthAssertionResult(false, List.copyOf(tags), summary.toString());
        } catch (Exception ignored) {
            return new HealthAssertionResult(true, List.of(), null);
        }
    }

    public static boolean isHealthCheckUri(URI uri) {
        if (uri == null || uri.getPath() == null) {
            return false;
        }
        String p = uri.getPath().toLowerCase(Locale.ROOT);
        return p.endsWith("/health") || p.endsWith("/healthz")
                || p.endsWith("/ready") || p.endsWith("/readyz")
                || p.endsWith("/live") || p.endsWith("/livez")
                || p.contains("/actuator/health");
    }

    public static OriginLiveness probeOriginLiveness(URI uri, HttpClient client) {
        if (uri == null || uri.getHost() == null || uri.getScheme() == null) {
            return new OriginLiveness(false, false, -1, 0L);
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        int port = uri.getPort();
        int effectivePort = port > 0 ? port : ("https".equalsIgnoreCase(scheme) ? 443 : 80);
        long start = System.currentTimeMillis();
        try {
            URI rootUri = URI.create(scheme + "://" + host + (port > 0 ? ":" + port : "") + "/");
            HttpRequest rootReq = HttpRequest.newBuilder(rootUri)
                    .timeout(Duration.ofMillis(1200))
                    .GET()
                    .build();
            HttpResponse<Void> resp = client.send(rootReq, HttpResponse.BodyHandlers.discarding());
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return new OriginLiveness(true, true, resp.statusCode(), elapsed);
        } catch (Exception ignored) {
            // 回退 TCP 连通性检测，区分进程卡死 vs 端口不可达
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, effectivePort), 800);
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return new OriginLiveness(false, true, -1, elapsed);
        } catch (Exception ignored) {
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return new OriginLiveness(false, false, -1, elapsed);
        }
    }

    private static Double firstNumericField(com.fasterxml.jackson.databind.JsonNode obj, String field) {
        if (obj == null || !obj.isObject()) {
            return null;
        }
        com.fasterxml.jackson.databind.JsonNode n = obj.get(field);
        if (n == null || !n.isNumber()) {
            return null;
        }
        return n.asDouble();
    }

    private static String formatNum(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.format(Locale.ROOT, "%.1f", value);
    }

    String describe503Body(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(body);
            if (!root.isObject()) return null;
            boolean faultFlag = root.path("fault").asBoolean(false);
            String status = root.path("status").asText("").trim();

            java.util.TreeSet<String> down = new java.util.TreeSet<>();
            java.util.TreeSet<String> degraded = new java.util.TreeSet<>();
            java.util.TreeSet<String> activeFaults = new java.util.TreeSet<>();

            collectStringArray(root.get("down_components"), down);
            collectStringArray(root.get("degraded_components"), degraded);
            collectStringArray(root.get("active_faults"), activeFaults);

            com.fasterxml.jackson.databind.JsonNode comps = root.get("components");
            if (comps != null && comps.isObject()) {
                comps.fields().forEachRemaining(entry -> {
                    String name = entry.getKey();
                    com.fasterxml.jackson.databind.JsonNode val = entry.getValue();
                    String compStatus = val != null && val.isObject()
                            ? val.path("status").asText("")
                            : (val != null && val.isTextual() ? val.asText("") : "");
                    String upper = compStatus.trim().toUpperCase(Locale.ROOT);
                    if ("DOWN".equals(upper)) {
                        down.add(name);
                    } else if ("DEGRADED".equals(upper) || "OUT_OF_SERVICE".equals(upper)) {
                        degraded.add(name);
                    }
                });
            }

            List<String> parts = new ArrayList<>();
            if (!status.isBlank()) {
                parts.add("status=" + status);
            }
            if (!down.isEmpty()) {
                parts.add("down=[" + String.join(",", down) + "]");
            }
            if (!degraded.isEmpty()) {
                parts.add("degraded=[" + String.join(",", degraded) + "]");
            }
            if (!activeFaults.isEmpty()) {
                parts.add("active_faults=[" + String.join(",", activeFaults) + "]");
            } else if (faultFlag) {
                parts.add("fault=true");
            }
            for (String key : List.of("error", "message", "detail", "reason")) {
                com.fasterxml.jackson.databind.JsonNode n = root.get(key);
                if (n != null && n.isTextual() && !n.asText().isBlank()) {
                    String txt = n.asText().trim();
                    if (txt.length() > 120) {
                        txt = txt.substring(0, 120) + "...";
                    }
                    parts.add(txt);
                    break;
                }
            }
            if (parts.isEmpty()) {
                return null;
            }
            if (parts.size() == 1 && status.equalsIgnoreCase("DOWN") && down.isEmpty() && degraded.isEmpty()
                    && activeFaults.isEmpty() && !faultFlag) {
                return null;
            }
            return String.join(", ", parts);
        } catch (Exception ignored) {
            // 非 JSON 返回体走默认文案
        }
        return null;
    }

    private static void collectStringArray(com.fasterxml.jackson.databind.JsonNode node, java.util.Set<String> target) {
        if (node != null && node.isArray()) {
            for (com.fasterxml.jackson.databind.JsonNode item : node) {
                if (item != null && item.isTextual() && !item.asText().isBlank()) {
                    target.add(item.asText().trim());
                }
            }
        }
    }

    private ProbeOutcome probeTcp(String endpoint) {
        long start = System.currentTimeMillis();
        try {
            int colon = endpoint.lastIndexOf(':');
            String host = endpoint.substring(0, colon).trim();
            int port = Integer.parseInt(endpoint.substring(colon + 1).trim());
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 1000);
            }
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return new ProbeOutcome(true, elapsed, "端口连通正常（" + elapsed + "ms）");
        } catch (Exception ex) {
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return new ProbeOutcome(false, elapsed, "端口未监听（容器或服务未启动）");
        }
    }

    private void validateUpsertRequest(ProjectUpsertRequest req) {
        securityValidator.validateProjectKey(req.projectKey());

        String sourceMode = normalizeSourceMode(req.sourceMode());
        if ("LOCAL_PATH".equals(sourceMode)) {
            securityValidator.validateLocalPath(req.repoRoot(), false, false);
        } else if ("REMOTE_GIT".equals(sourceMode)) {
            if (req.gitRepoUrl() == null || req.gitRepoUrl().isBlank()) {
                throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "sourceMode=REMOTE_GIT 时必须填写 gitRepoUrl");
            }
            securityValidator.validateGitRepoUrl(req.gitRepoUrl());
        } else if (req.repoRoot() != null && !req.repoRoot().isBlank()) {
            securityValidator.validateLocalPath(req.repoRoot(), false, false);
        }

        if (req.gitRepoUrl() != null && !req.gitRepoUrl().isBlank()) {
            securityValidator.validateGitRepoUrl(req.gitRepoUrl());
        }

        if (req.topology() != null) {
            for (TopologyNode node : req.topology()) {
                if (node.id() == null || node.id().isBlank() || node.name() == null || node.name().isBlank()) {
                    throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "拓扑节点必须包含 id 与 name");
                }
                securityValidator.validateContainerName(node.containerName());
                String protocol = node.protocol() == null ? "HTTP" : node.protocol().toUpperCase(Locale.ROOT);
                if ("TCP".equals(protocol)) {
                    securityValidator.validateTcpEndpoint(node.endpoint(), "topology.endpoint(" + node.id() + ")");
                } else {
                    securityValidator.validateRemoteHttpUrl(node.endpoint(), "topology.endpoint(" + node.id() + ")");
                }
            }
        }

        if (req.logSources() != null) {
            for (LogSourceConfig src : req.logSources()) {
                String type = src.type() == null ? "LOCAL_FILE" : src.type().toUpperCase(Locale.ROOT);
                if (!ALLOWED_LOG_TYPES.contains(type)) {
                    throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "不支持的日志源类型: " + type);
                }
                if ("REMOTE_HTTP_TAIL".equals(type)) {
                    securityValidator.validateRemoteHttpUrl(src.pathOrTarget(), "logSource.url");
                } else if ("DOCKER_CONTAINER".equals(type)) {
                    securityValidator.validateContainerName(src.pathOrTarget());
                } else if (src.pathOrTarget() != null && src.pathOrTarget().contains("..")) {
                    throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "本地日志路径禁止包含 .. 目录穿越");
                }
            }
        }

        if (req.probeConfig() != null) {
            if (req.probeConfig().actuatorHealthUrl() != null && !req.probeConfig().actuatorHealthUrl().isBlank()) {
                securityValidator.validateRemoteHttpUrl(req.probeConfig().actuatorHealthUrl(), "probeConfig.actuatorHealthUrl");
            }
            if (req.probeConfig().metricsUrl() != null && !req.probeConfig().metricsUrl().isBlank()) {
                securityValidator.validateRemoteHttpUrl(req.probeConfig().metricsUrl(), "probeConfig.metricsUrl");
            }
        }

        if (req.signalConfig() != null) {
            SignalConfig sc = req.signalConfig();
            if (sc.serverBaseUrl() != null && !sc.serverBaseUrl().isBlank()) {
                securityValidator.validateRemoteHttpUrl(sc.serverBaseUrl(), "signalConfig.serverBaseUrl");
            }
            if (sc.healthUrl() != null && !sc.healthUrl().isBlank()) {
                securityValidator.validateRemoteHttpUrl(sc.healthUrl(), "signalConfig.healthUrl");
            }
            if (sc.logsUrl() != null && !sc.logsUrl().isBlank()) {
                securityValidator.validateRemoteHttpUrl(sc.logsUrl(), "signalConfig.logsUrl");
            }
            if (sc.metricsUrl() != null && !sc.metricsUrl().isBlank()) {
                securityValidator.validateRemoteHttpUrl(sc.metricsUrl(), "signalConfig.metricsUrl");
            }
            String collectMode = sc.collectMode() == null ? "PULL" : sc.collectMode().toUpperCase(Locale.ROOT);
            if (!collectMode.equals("PULL") && !collectMode.equals("PUSH")) {
                throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "signalConfig.collectMode 仅支持 PULL / PUSH");
            }
        }

        if (req.remediationWebhooks() != null) {
            for (RemediationWebhookConfig wh : req.remediationWebhooks()) {
                securityValidator.validateRemoteHttpUrl(wh.url(), "remediationWebhook.url");
            }
        }
    }

    private void applyRequest(OpsTargetProject entity, ProjectUpsertRequest req) {
        entity.setProjectKey(req.projectKey().trim());
        entity.setDisplayName(req.displayName().trim());
        entity.setProjectType(req.projectType() != null && !req.projectType().isBlank()
                ? req.projectType().trim().toUpperCase(Locale.ROOT)
                : "GENERIC");
        entity.setSourceMode(normalizeSourceMode(req.sourceMode()));
        entity.setRepoRoot(trimToNull(req.repoRoot()));
        entity.setGitRepoUrl(trimToNull(req.gitRepoUrl()));
        entity.setGitBranch(req.gitBranch() != null && !req.gitBranch().isBlank() ? req.gitBranch().trim() : "main");
        entity.setBasePackage(trimToNull(req.basePackage()));
        entity.setTopologyJson(toJson(req.topology() != null ? req.topology() : List.of()));
        entity.setLogSourcesJson(toJson(req.logSources() != null ? req.logSources() : List.of()));
        entity.setProbeConfigJson(req.probeConfig() != null ? toJson(req.probeConfig()) : null);
        entity.setPatrolEnabled(Boolean.TRUE.equals(req.patrolEnabled()));
        int interval = req.patrolIntervalSec() != null ? req.patrolIntervalSec() : 60;
        entity.setPatrolIntervalSec(Math.max(15, Math.min(interval, 3600)));
        entity.setRemediationWebhooksJson(req.remediationWebhooks() != null ? toJson(req.remediationWebhooks()) : "[]");
        entity.setEnabled(req.enabled() == null || req.enabled());
        // 私有仓库令牌：只写不回显；留空不修改，clear 显式清除；密文落库，明文不进日志
        if (Boolean.TRUE.equals(req.clearGitAccessToken())) {
            entity.setGitTokenCipher(null);
        } else if (req.gitAccessToken() != null && !req.gitAccessToken().isBlank()) {
            entity.setGitTokenCipher(secretCrypto.encrypt(req.gitAccessToken().trim()));
        }
        entity.setSignalConfigJson(req.signalConfig() != null ? toJson(req.signalConfig()) : null);
        deriveProbeAndLogSourceFromSignalConfig(entity, req);
    }

    /**
     * 信号配置派生（PULL 采集真正生效）：未单独配 probeConfig 时用 signalConfig 的 health/metrics 填充；
     * 未配远端日志源时把 logsUrl 登记为 REMOTE_HTTP_TAIL 日志源。已有显式配置不覆盖。
     */
    private void deriveProbeAndLogSourceFromSignalConfig(OpsTargetProject entity, ProjectUpsertRequest req) {
        SignalConfig sc = req.signalConfig();
        if (sc == null) {
            return;
        }
        boolean probeEmpty = req.probeConfig() == null
                || ((req.probeConfig().actuatorHealthUrl() == null || req.probeConfig().actuatorHealthUrl().isBlank())
                && (req.probeConfig().metricsUrl() == null || req.probeConfig().metricsUrl().isBlank()));
        if (probeEmpty
                && ((sc.healthUrl() != null && !sc.healthUrl().isBlank())
                || (sc.metricsUrl() != null && !sc.metricsUrl().isBlank()))) {
            entity.setProbeConfigJson(toJson(new ProbeConfig(
                    trimToNull(sc.healthUrl()), trimToNull(sc.metricsUrl()))));
        }
        if (sc.logsUrl() != null && !sc.logsUrl().isBlank()) {
            List<LogSourceConfig> sources = new ArrayList<>(
                    req.logSources() != null ? req.logSources() : List.of());
            boolean already = sources.stream().anyMatch(s -> sc.logsUrl().trim().equals(
                    s.pathOrTarget() == null ? "" : s.pathOrTarget().trim()));
            if (!already) {
                sources.add(new LogSourceConfig("signal-logs", "服务器信号日志",
                        "REMOTE_HTTP_TAIL", sc.logsUrl().trim(), null));
                entity.setLogSourcesJson(toJson(sources));
            }
        }
    }

    /**
     * 内部使用：解密私有仓库令牌供 git 克隆注入（不经任何 API 回显；无令牌返回 null）。
     */
    public String resolveGitAccessToken(String projectKey) {
        OpsTargetProject entity = projectMapper.selectByProjectKey(projectKey);
        if (entity == null || entity.getGitTokenCipher() == null || entity.getGitTokenCipher().isBlank()) {
            return null;
        }
        try {
            return secretCrypto.decrypt(entity.getGitTokenCipher());
        } catch (Exception ex) {
            log.warn("私有仓库令牌解密失败（加密主密钥可能已变更）: projectKey={}", projectKey);
            return null;
        }
    }

    private ProjectProfileDto toDto(OpsTargetProject e) {
        return new ProjectProfileDto(
                e.getId(),
                e.getProjectKey(),
                e.getDisplayName(),
                e.getProjectType(),
                e.getSourceMode(),
                e.getRepoRoot(),
                e.getGitRepoUrl(),
                e.getGitBranch(),
                e.getBasePackage(),
                parseList(e.getTopologyJson(), new TypeReference<>() {}),
                parseList(e.getLogSourcesJson(), new TypeReference<>() {}),
                parseObject(e.getProbeConfigJson(), ProbeConfig.class),
                Boolean.TRUE.equals(e.getPatrolEnabled()),
                e.getPatrolIntervalSec() != null ? e.getPatrolIntervalSec() : 60,
                parseList(e.getRemediationWebhooksJson(), new TypeReference<>() {}),
                e.getEnabled() == null || e.getEnabled(),
                e.getGitTokenCipher() != null && !e.getGitTokenCipher().isBlank(),
                parseObject(e.getSignalConfigJson(), SignalConfig.class),
                e.getCreateTime() != null ? e.getCreateTime().toString() : null,
                e.getUpdateTime() != null ? e.getUpdateTime().toString() : null
        );
    }

    private void ensureSchemaExists() {
        try {
            opspilotJdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS ops_target_project (
                        id                        BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
                        project_key               VARCHAR(64)  NOT NULL,
                        display_name              VARCHAR(128) NOT NULL,
                        project_type              VARCHAR(32)  NOT NULL DEFAULT 'GENERIC',
                        source_mode               VARCHAR(16)  NOT NULL DEFAULT 'NONE',
                        repo_root                 VARCHAR(512) NULL,
                        git_repo_url              VARCHAR(512) NULL,
                        git_branch                VARCHAR(64)  NULL DEFAULT 'main',
                        base_package              VARCHAR(128) NULL,
                        topology_json             JSON         NOT NULL,
                        log_sources_json          JSON         NOT NULL,
                        probe_config_json         JSON         NULL,
                        patrol_enabled            TINYINT(1)   NOT NULL DEFAULT 0,
                        patrol_interval_sec       INT          NOT NULL DEFAULT 60,
                        remediation_webhooks_json JSON         NULL,
                        git_token_cipher          VARCHAR(1024) NULL,
                        signal_config_json        JSON         NULL,
                        enabled                   TINYINT(1)   NOT NULL DEFAULT 1,
                        create_time               DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                        update_time               DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                        UNIQUE KEY uk_project_key (project_key)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            addColumnIfMissing("ops_target_project", "git_token_cipher",
                    "ALTER TABLE ops_target_project ADD COLUMN git_token_cipher VARCHAR(1024) NULL COMMENT '私有仓库令牌AES-GCM密文'");
            addColumnIfMissing("ops_target_project", "signal_config_json",
                    "ALTER TABLE ops_target_project ADD COLUMN signal_config_json JSON NULL COMMENT '服务器信号配置'");
            addColumnIfMissing("ops_ticket", "target_project_id",
                    "ALTER TABLE ops_ticket ADD COLUMN target_project_id BIGINT NULL COMMENT '关联通用接入项目ID' AFTER alert_payload");
            addColumnIfMissing("ops_ticket", "rca_verdict_json",
                    "ALTER TABLE ops_ticket ADD COLUMN rca_verdict_json TEXT NULL COMMENT '结构化故障锁定结论' AFTER rca_summary");
        } catch (Exception ex) {
            log.warn("自动初始化 ops_target_project 表结构跳过或异常: {}", ex.getMessage());
        }
    }

    private void addColumnIfMissing(String table, String column, String alterSql) {
        Integer count = opspilotJdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA IN (DATABASE(), SCHEMA()) AND TABLE_NAME = ? AND COLUMN_NAME = ?",
                Integer.class, table, column);
        if (count == null || count == 0) {
            opspilotJdbcTemplate.execute(alterSql);
            log.info("自动补齐控制面表字段: {}.{}", table, column);
        }
    }

    private void seedDefaultRagentProfileIfAbsent() {
        try {
            if (projectMapper.selectByProjectKey("ragent-local") != null) {
                return;
            }
            List<TopologyNode> ragentTopology = List.of(
                    new TopologyNode("ragent-backend", "Ragent 主服务 (:9090)", "APP", "HTTP",
                            "http://127.0.0.1:9090/api/ragent/", null, true,
                            List.of("ragent-postgres", "ragent-redis", "rocketmq", "ragent-rustfs", "lightrag", "ragent-mcp"),
                            "在 ragent-main 目录启动 Spring Boot (port 9090)"),
                    new TopologyNode("ragent-postgres", "PostgreSQL 向量库 (:5432)", "DB", "TCP",
                            "127.0.0.1:5432", "ragent-postgres", true, List.of(), "docker start ragent-postgres"),
                    new TopologyNode("ragent-redis", "Redis 缓存 (:6379)", "REDIS", "TCP",
                            "127.0.0.1:6379", null, true, List.of(), "检查本机 Redis 服务 (127.0.0.1:6379) 是否运行"),
                    new TopologyNode("lightrag", "LightRAG 知识图谱 (:9621)", "APP", "HTTP",
                            "http://127.0.0.1:9621/health", "lightrag", false,
                            List.of("neo4j", "ollama"), "docker start lightrag"),
                    new TopologyNode("neo4j", "Neo4j 图数据库 (:7474)", "DB", "HTTP",
                            "http://127.0.0.1:7474", "neo4j", true, List.of(), "docker start neo4j"),
                    new TopologyNode("ragent-rustfs", "RustFS 对象存储 (:9000)", "APP", "HTTP",
                            "http://127.0.0.1:9000", "ragent-rustfs", true, List.of(), "docker start ragent-rustfs"),
                    new TopologyNode("rocketmq", "RocketMQ NameSrv (:9876)", "MQ", "TCP",
                            "127.0.0.1:9876", "ragent-rmqnamesrv", true, List.of(), "共用 9876 或启动 ragent-rmqnamesrv"),
                    new TopologyNode("ragent-mcp", "MCP 工具服务 (:9099)", "APP", "HTTP",
                            "http://127.0.0.1:9099", null, true, List.of(), "启动 ragent-main/mcp-server (port 9099)"),
                    new TopologyNode("ollama", "Ollama 本地模型 (:11434)", "APP", "HTTP",
                            "http://127.0.0.1:11434/api/tags", null, false, List.of(), "ollama serve")
            );
            List<LogSourceConfig> logSources = List.of(
                    new LogSourceConfig("ragent-backend-run-log", "backend-run.log（当前运行日志）", "LOCAL_FILE", "backend-run.log", null),
                    new LogSourceConfig("ragent-backend-run-err-log", "backend-run.err.log（当前运行错误流）", "LOCAL_FILE", "backend-run.err.log", null),
                    new LogSourceConfig("ragent-mcp-run-log", "mcp-run.log（MCP 当前运行日志）", "LOCAL_FILE", "mcp-run.log", null),
                    new LogSourceConfig("ragent-mcp-run-err-log", "mcp-run.err.log（MCP 当前错误流）", "LOCAL_FILE", "mcp-run.err.log", null)
            );
            OpsTargetProject entity = new OpsTargetProject();
            entity.setProjectKey("ragent-local");
            entity.setDisplayName("Ragent AI（预置本地档案）");
            entity.setProjectType("JAVA_SPRING");
            entity.setSourceMode("LOCAL_PATH");
            entity.setRepoRoot(defaultRagentRootDir);
            entity.setGitBranch("main");
            entity.setBasePackage("com.nageoffer.ai.ragent");
            entity.setTopologyJson(toJson(ragentTopology));
            entity.setLogSourcesJson(toJson(logSources));
            entity.setPatrolEnabled(false);
            entity.setPatrolIntervalSec(60);
            entity.setRemediationWebhooksJson("[]");
            entity.setEnabled(true);
            LocalDateTime now = LocalDateTime.now();
            entity.setCreateTime(now);
            entity.setUpdateTime(now);
            projectMapper.insert(entity);
            log.info("已自动预置默认项目档案: ragent-local (id={})", entity.getId());
        } catch (Exception ex) {
            log.warn("预置 ragent-local 档案跳过: {}", ex.getMessage());
        }
    }

    /**
     * 兼容修复旧版预置档案：
     * 1) ragent-redis 实际为本机 Windows Redis 进程，移除错误的 Docker 容器绑定与 docker start 提示；
     * 2) 旧默认日志源 backend.log / mcp-server.log 指向过期历史文件，升级为当前运行日志流（*-run.log），
     *    避免已废弃的旧构建报错被当作本次故障的根异常证据。
     */
    private void migrateLegacyRagentProfileIfNeeded() {
        try {
            OpsTargetProject entity = projectMapper.selectByProjectKey("ragent-local");
            if (entity == null) {
                return;
            }
            boolean changed = false;

            List<TopologyNode> topology = parseList(entity.getTopologyJson(), new TypeReference<List<TopologyNode>>() {});
            List<TopologyNode> upgradedTopology = new ArrayList<>();
            for (TopologyNode node : topology) {
                if ("ragent-redis".equals(node.id())
                        && ("ragent-redis".equalsIgnoreCase(node.containerName())
                        || (node.dockerHint() != null && node.dockerHint().toLowerCase(Locale.ROOT).contains("ragent-redis")))) {
                    upgradedTopology.add(new TopologyNode(
                            node.id(), node.name(), node.domain(), node.protocol(), node.endpoint(),
                            null, node.accept4xxAsAlive(), node.dependsOn(),
                            "检查本机 Redis 服务 (127.0.0.1:6379) 是否运行"
                    ));
                    changed = true;
                } else {
                    upgradedTopology.add(node);
                }
            }

            List<LogSourceConfig> sources = parseList(entity.getLogSourcesJson(), new TypeReference<List<LogSourceConfig>>() {});
            boolean hasLegacyLog = sources.stream().anyMatch(s ->
                    s.pathOrTarget() != null && ("backend.log".equalsIgnoreCase(s.pathOrTarget().trim())
                            || "mcp-server.log".equalsIgnoreCase(s.pathOrTarget().trim())));
            if (hasLegacyLog) {
                Set<String> activePaths = Set.of("backend-run.log", "backend-run.err.log", "mcp-run.log", "mcp-run.err.log");
                List<LogSourceConfig> upgradedSources = new ArrayList<>(List.of(
                        new LogSourceConfig("ragent-backend-run-log", "backend-run.log（当前运行日志）", "LOCAL_FILE", "backend-run.log", null),
                        new LogSourceConfig("ragent-backend-run-err-log", "backend-run.err.log（当前运行错误流）", "LOCAL_FILE", "backend-run.err.log", null),
                        new LogSourceConfig("ragent-mcp-run-log", "mcp-run.log（MCP 当前运行日志）", "LOCAL_FILE", "mcp-run.log", null),
                        new LogSourceConfig("ragent-mcp-run-err-log", "mcp-run.err.log（MCP 当前错误流）", "LOCAL_FILE", "mcp-run.err.log", null)
                ));
                for (LogSourceConfig src : sources) {
                    String path = src.pathOrTarget() != null ? src.pathOrTarget().trim() : "";
                    boolean legacy = "backend.log".equalsIgnoreCase(path) || "mcp-server.log".equalsIgnoreCase(path);
                    if (!legacy && !activePaths.contains(path)) {
                        upgradedSources.add(src);
                    }
                }
                entity.setLogSourcesJson(toJson(upgradedSources));
                changed = true;
            }

            if (changed) {
                if (!upgradedTopology.isEmpty()) {
                    entity.setTopologyJson(toJson(upgradedTopology));
                }
                entity.setUpdateTime(LocalDateTime.now());
                projectMapper.updateById(entity);
                log.info("已自动升级旧版 ragent-local 预置档案（Redis 节点绑定与当前运行日志源）: id={}", entity.getId());
            }
        } catch (Exception ex) {
            log.warn("旧版 ragent-local 档案兼容迁移跳过: {}", ex.getMessage());
        }
    }

    private static String normalizeSourceMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "NONE";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_SOURCE_MODES.contains(upper)) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "不支持的 sourceMode: " + raw);
        }
        return upper;
    }

    private static String trimToNull(String val) {
        return (val == null || val.isBlank()) ? null : val.trim();
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private <T> List<T> parseList(String json, TypeReference<List<T>> typeRef) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, typeRef);
        } catch (Exception ex) {
            return List.of();
        }
    }

    private <T> T parseObject(String json, Class<T> clazz) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, clazz);
        } catch (Exception ex) {
            return null;
        }
    }
}
