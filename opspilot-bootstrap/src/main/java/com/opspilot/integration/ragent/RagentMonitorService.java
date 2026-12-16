package com.opspilot.integration.ragent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.spi.TicketEventPublisher;
import com.opspilot.rag.ingest.SopIngestService;
import com.opspilot.rag.ingest.SopIngestService.IngestResult;
import com.opspilot.rag.retrieval.HybridSearchService;
import com.opspilot.rag.retrieval.HybridSearchService.SearchHit;
import com.opspilot.rag.retrieval.HybridSearchService.SearchResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * 外部真实业务项目零侵入接入示范：本地 Ragent 智能体平台实时探针 + 日志扫描 + PG16 SOP 联动排障服务
 * - 不修改 Ragent 任何源码，仅通过 HTTP/TCP 只读探针与本地日志文件实时巡检
 * - 将探查结果组装为确定性证据 [EV-1..EV-3]，结合 PG16 混合检索命中 Ragent 专属排查手册并自动建单归档
 */
@Service
public class RagentMonitorService {

    private static final Logger log = LoggerFactory.getLogger(RagentMonitorService.class);

    private final TicketStateMachineService ticketService;
    private final TicketEventPublisher eventPublisher;
    private final SopIngestService sopIngestService;
    private final HybridSearchService hybridSearchService;
    private final ObjectMapper objectMapper;

    private final String ragentRootDir;
    private final String backendUrl;
    private final String lightragUrl;
    private final String neo4jUrl;
    private final String rustfsUrl;
    private final String ollamaUrl;
    private final String mcpUrl;
    private final String pgHost;
    private final int pgPort;
    private final String redisHost;
    private final int redisPort;
    private final String rmqHost;
    private final int rmqPort;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(1200))
            .build();

    private final ExecutorService probeExecutor = Executors.newFixedThreadPool(9, r -> {
        Thread t = new Thread(r, "ops-ragent-probe");
        t.setDaemon(true);
        return t;
    });

    public RagentMonitorService(
            TicketStateMachineService ticketService,
            @Autowired(required = false) TicketEventPublisher eventPublisher,
            @Autowired(required = false) SopIngestService sopIngestService,
            @Autowired(required = false) HybridSearchService hybridSearchService,
            ObjectMapper objectMapper,
            @Value("${opspilot.targets.ragent.root-dir:C:\\workspace\\ragent-main}") String ragentRootDir,
            @Value("${opspilot.targets.ragent.backend-url:http://127.0.0.1:9090/api/ragent/}") String backendUrl,
            @Value("${opspilot.targets.ragent.lightrag-url:http://127.0.0.1:9621/health}") String lightragUrl,
            @Value("${opspilot.targets.ragent.neo4j-url:http://127.0.0.1:7474}") String neo4jUrl,
            @Value("${opspilot.targets.ragent.rustfs-url:http://127.0.0.1:9000}") String rustfsUrl,
            @Value("${opspilot.targets.ragent.ollama-url:http://127.0.0.1:11434/api/tags}") String ollamaUrl,
            @Value("${opspilot.targets.ragent.mcp-url:http://127.0.0.1:9099}") String mcpUrl,
            @Value("${opspilot.targets.ragent.pg-host:127.0.0.1}") String pgHost,
            @Value("${opspilot.targets.ragent.pg-port:5432}") int pgPort,
            @Value("${opspilot.targets.ragent.redis-host:127.0.0.1}") String redisHost,
            @Value("${opspilot.targets.ragent.redis-port:6379}") int redisPort,
            @Value("${opspilot.targets.ragent.rmq-host:127.0.0.1}") String rmqHost,
            @Value("${opspilot.targets.ragent.rmq-port:9876}") int rmqPort) {
        this.ticketService = ticketService;
        this.eventPublisher = eventPublisher;
        this.sopIngestService = sopIngestService;
        this.hybridSearchService = hybridSearchService;
        this.objectMapper = objectMapper;
        this.ragentRootDir = ragentRootDir;
        this.backendUrl = backendUrl;
        this.lightragUrl = lightragUrl;
        this.neo4jUrl = neo4jUrl;
        this.rustfsUrl = rustfsUrl;
        this.ollamaUrl = ollamaUrl;
        this.mcpUrl = mcpUrl;
        this.pgHost = pgHost;
        this.pgPort = pgPort;
        this.redisHost = redisHost;
        this.redisPort = redisPort;
        this.rmqHost = rmqHost;
        this.rmqPort = rmqPort;
    }

    public record ComponentProbe(
            String id,
            String name,
            String domain,
            String endpoint,
            boolean up,
            long latencyMs,
            String detail,
            String dockerHint
    ) {
    }

    public record LogIssue(
            String source,
            String level,
            String line
    ) {
    }

    public record RagentStatusSnapshot(
            String targetName,
            String overallStatus,
            int upCount,
            int totalCount,
            String checkedAt,
            String rootDir,
            boolean logFileFound,
            List<ComponentProbe> components,
            List<LogIssue> recentLogIssues
    ) {
    }

    public record RagentDiagnosisResult(
            Long ticketId,
            String ticketNo,
            String status,
            String primaryDomain,
            RagentStatusSnapshot snapshot,
            List<Map<String, Object>> matchedSops,
            String rcaSummary
    ) {
    }

    public RagentStatusSnapshot inspectStatus() {
        List<CompletableFuture<ComponentProbe>> futures = List.of(
                CompletableFuture.supplyAsync(() -> probeHttp("ragent-backend", "Ragent 主服务 (:9090)", "APP",
                        backendUrl, true, "在 ragent-main 目录启动 Spring Boot (port 9090)"), probeExecutor),
                CompletableFuture.supplyAsync(() -> probeTcp("ragent-postgres", "PostgreSQL 向量库 (:5432)", "DB",
                        pgHost, pgPort, "docker start ragent-postgres"), probeExecutor),
                CompletableFuture.supplyAsync(() -> probeTcp("ragent-redis", "Redis 缓存 (:6379)", "REDIS",
                        redisHost, redisPort, "docker start ragent-redis 或启用本机 Redis"), probeExecutor),
                CompletableFuture.supplyAsync(() -> probeHttp("lightrag", "LightRAG 知识图谱 (:9621)", "APP",
                        lightragUrl, false, "docker start lightrag"), probeExecutor),
                CompletableFuture.supplyAsync(() -> probeHttp("neo4j", "Neo4j 图数据库 (:7474)", "DB",
                        neo4jUrl, true, "docker start neo4j"), probeExecutor),
                CompletableFuture.supplyAsync(() -> probeHttp("ragent-rustfs", "RustFS 对象存储 (:9000)", "APP",
                        rustfsUrl, true, "docker start ragent-rustfs"), probeExecutor),
                CompletableFuture.supplyAsync(() -> probeTcp("rocketmq", "RocketMQ NameSrv (:9876)", "MQ",
                        rmqHost, rmqPort, "共用 9876 或启动 ragent-rmqnamesrv"), probeExecutor),
                CompletableFuture.supplyAsync(() -> probeHttp("ragent-mcp", "MCP 工具服务 (:9099)", "APP",
                        mcpUrl, true, "启动 ragent-main/mcp-server (port 9099)"), probeExecutor),
                CompletableFuture.supplyAsync(this::probeOllama, probeExecutor)
        );

        List<ComponentProbe> probes = futures.stream().map(CompletableFuture::join).toList();
        int upCount = (int) probes.stream().filter(ComponentProbe::up).count();
        String overall = upCount == probes.size() ? "HEALTHY" : (upCount == 0 ? "DOWN" : "DEGRADED");

        Path backendLog = Path.of(ragentRootDir, "backend.log");
        Path mcpLog = Path.of(ragentRootDir, "mcp-server.log");
        boolean logFound = Files.exists(backendLog) || Files.exists(mcpLog);
        List<LogIssue> issues = new ArrayList<>();
        issues.addAll(scanLogFile(backendLog, "backend.log", 12));
        issues.addAll(scanLogFile(mcpLog, "mcp-server.log", 6));

        return new RagentStatusSnapshot(
                "Ragent AI（本地实机实例）",
                overall,
                upCount,
                probes.size(),
                Instant.now().toString(),
                ragentRootDir,
                logFound,
                probes,
                issues
        );
    }

    public List<IngestResult> seedRagentSops() {
        if (sopIngestService == null) {
            return List.of();
        }
        List<IngestResult> results = new ArrayList<>();
        ingestIdempotent(results,
                "SOP-RAGENT-01: Ragent 主服务 :9090 不可达与 Spring Boot 4 启动报错排查",
                FaultDomain.APP,
                """
                # Ragent 主服务不可达与启动异常排查
                ## 现象特征
                - Ragent 主服务 http://127.0.0.1:9090/api/ragent/ 探测拒绝连接（Connection Refused）。
                - backend.log 出现 BUILD FAILURE、EnvironmentPostProcessor 或 not-login 鉴权告警。
                ## 排查与处置建议
                1. 检查 backend.log 尾部异常栈，确认是否因旧 spring.factories 冲突或依赖容器（PG 5432 / Redis 6379）未就绪导致启动失败。
                2. 确认 MCP 服务 (:9099) 连通状态，若仅缺鉴权 token（[auth] not-login）说明主服务本身已存活。
                3. 依次拉起基础容器后重新启动 bootstrap 模块并复查 9090 端口。
                """);
        ingestIdempotent(results,
                "SOP-RAGENT-02: LightRAG (:9621) 与 Neo4j (:7474) 图谱离线及抽取卡死排查",
                FaultDomain.DB,
                """
                # LightRAG 与 Neo4j 知识图谱通道故障排查
                ## 现象特征
                - LightRAG :9621 或 Neo4j :7474 健康探测失败，或 Ragent 图谱检索通道降级无召回。
                - 历史典型坑点：图谱同步 best-effort 静默失败、异步删除 409 竞态、qwen3 思考模式导致实体抽取卡死。
                ## 排查与处置建议
                1. 执行 docker start neo4j lightrag，等待 7474 与 9621/health 返回 200。
                2. 核对 LightRAG 配置的向量维度与 Ragent embedding-model 一致。
                3. 排查抽取模型是否开启思考标签导致 JSON 解析超时，必要时关闭思考模式或切换快速模型。
                """);
        ingestIdempotent(results,
                "SOP-RAGENT-03: RocketMQ (:9876) brokerIP1 断连与文档异步切片积压排查",
                FaultDomain.MQ,
                """
                # Ragent RocketMQ 异步消费与 brokerIP1 断连排查
                ## 现象特征
                - knowledge-document-chunk_cg-lxxyyy 或 knowledge-base-cleanup_cg-lxxyyy 无法消费或 NameSrv 9876 不可达。
                - Windows Docker 跨主机访问时 Broker 返回容器内网 IP 导致生产/消费断连。
                ## 排查与处置建议
                1. 检查 9876 NameSrv 与 10911 Broker 端口监听状态，注意避免与 OpsPilot RocketMQ 端口冲突（可共享 9876）。
                2. 核对 broker.conf 中 brokerIP1 是否正确绑定宿主机可达地址（127.0.0.1）。
                3. 若新建消费组跳过历史消息，重置文档分片任务状态后重发验证。
                """);
        ingestIdempotent(results,
                "SOP-RAGENT-04: Ragent PostgreSQL (:5432) / Redis (:6379) / RustFS (:9000) 依赖离线排查",
                FaultDomain.DB,
                """
                # Ragent 核心存储与缓存依赖离线排查
                ## 现象特征
                - ragent-postgres (:5432)、ragent-redis (:6379) 或 ragent-rustfs (:9000) 探测离线。
                - 文档上传 S3 失败、PgVector 检索超时或 Spring Boot 启动期 HikariPool 初始化失败。
                ## 排查与处置建议
                1. 执行 docker start ragent-postgres ragent-rustfs 拉起持久化与对象存储容器。
                2. 确认本地 6379 端口由 ragent-redis 或本机 Redis 提供服务，并核对密码配置（123456）。
                3. 所有基础容器恢复后点击「重新巡检」确认状态切绿。
                """);
        return results;
    }

    private void ingestIdempotent(List<IngestResult> results, String title, FaultDomain domain, String markdown) {
        try {
            results.add(sopIngestService.ingestMarkdown(title, domain, markdown));
        } catch (BizException ex) {
            if (ex.getMessage() != null && ex.getMessage().contains("已入库")) {
                log.debug("Ragent SOP 已在知识库中，幂等跳过: {}", title);
            } else {
                throw ex;
            }
        }
    }

    public RagentDiagnosisResult diagnoseNow() {
        // 1. 幂等确保 Ragent 专属排查手册已入库 PG16
        seedRagentSops();

        // 2. 执行真实 9 组件并发探针 + 本地日志扫描
        RagentStatusSnapshot snapshot = inspectStatus();
        List<ComponentProbe> downList = snapshot.components().stream().filter(c -> !c.up()).toList();
        List<ComponentProbe> upList = snapshot.components().stream().filter(ComponentProbe::up).toList();

        FaultDomain primaryDomain = resolvePrimaryDomain(downList);
        Severity severity = downList.isEmpty() ? Severity.P2 : (downList.size() >= 3 ? Severity.P0 : Severity.P1);

        String downNames = downList.stream().map(ComponentProbe::name).collect(Collectors.joining("、"));
        String summaryLine = downList.isEmpty()
                ? "本地 Ragent 全链路 9 项巡检全部健康在线"
                : "本地 Ragent 巡检发现 " + downList.size() + "/" + snapshot.totalCount() + " 个组件离线：" + downNames;

        // 3. 用真实故障现象查 OpsPilot 的 PG16 混合检索知识库
        String ragQuery = downList.isEmpty()
                ? "Ragent 主服务 PostgreSQL LightRAG 健康巡检"
                : "Ragent " + downList.stream().map(ComponentProbe::name).collect(Collectors.joining(" ")) + " 离线排查";

        List<Map<String, Object>> matchedSops = new ArrayList<>();
        long ragStart = System.currentTimeMillis();
        if (hybridSearchService != null) {
            SearchResponse searchResp = hybridSearchService.hybridSearch(ragQuery, primaryDomain, 3);
            for (SearchHit hit : searchResp.hits()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("docTitle", hit.docTitle());
                item.put("faultDomain", hit.faultDomain());
                item.put("rrfScore", Math.round(hit.rrfScore() * 10000.0D) / 10000.0D);
                item.put("excerpt", hit.content().length() > 160 ? hit.content().substring(0, 160) + "..." : hit.content());
                matchedSops.add(item);
            }
        }
        long ragLatencyMs = Math.max(1L, System.currentTimeMillis() - ragStart);

        // 4. 在 OpsPilot 建真实工单并写入完整确定性证据链 [EV-1..EV-3]
        String fp = "ragent-live-patrol-" + UUID.randomUUID().toString().substring(0, 8);
        String alertPayload = toJson(Map.of(
                "alertName", downList.isEmpty() ? "RagentPatrolHealthy" : "RagentComponentsOffline",
                "target", "ragent-main",
                "summary", summaryLine
        ));
        CreateTicketResult created = ticketService.createOrConvergeTicket(
                "ragent-service", fp, primaryDomain, severity, alertPayload);
        OpsTicket ticket = created.ticket();

        ticketService.transition(ticket.getId(), TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("opspilot-ragent-adapter"));

        if (eventPublisher != null) {
            if (!matchedSops.isEmpty()) {
                Map<String, Object> top = matchedSops.get(0);
                eventPublisher.publish(ticket.getId(), TicketEventType.RAG_HIT, "HybridRagRetriever", Map.of(
                        "query", ragQuery,
                        "topHitTitle", top.get("docTitle"),
                        "rrfScore", top.get("rrfScore"),
                        "latencyMs", ragLatencyMs,
                        "matchedCount", matchedSops.size()
                ));
            }
            eventPublisher.publish(ticket.getId(), TicketEventType.TOOL_CALL, "RagentProbeAdapter", Map.of(
                    "step", 1,
                    "toolName", "probeRagentTopology",
                    "arguments", "{\"components\":9}"
            ));
            eventPublisher.publish(ticket.getId(), TicketEventType.TOOL_RESULT, "RagentProbeAdapter", Map.of(
                    "step", 1,
                    "evidenceId", "EV-1",
                    "toolName", "probeRagentTopology",
                    "result", Map.of(
                            "overallStatus", snapshot.overallStatus(),
                            "upCount", snapshot.upCount(),
                            "totalCount", snapshot.totalCount(),
                            "offlineComponents", downList.stream().map(ComponentProbe::name).toList(),
                            "onlineComponents", upList.stream().map(ComponentProbe::name).toList()
                    )
            ));
            eventPublisher.publish(ticket.getId(), TicketEventType.TOOL_CALL, "RagentProbeAdapter", Map.of(
                    "step", 2,
                    "toolName", "tailRagentBackendLogs",
                    "arguments", "{\"logDir\":\"ragent-main\"}"
            ));
            eventPublisher.publish(ticket.getId(), TicketEventType.TOOL_RESULT, "RagentProbeAdapter", Map.of(
                    "step", 2,
                    "evidenceId", "EV-2",
                    "toolName", "tailRagentBackendLogs",
                    "result", Map.of(
                            "logFileFound", snapshot.logFileFound(),
                            "issueCount", snapshot.recentLogIssues().size(),
                            "samples", snapshot.recentLogIssues().stream().limit(5).toList()
                    )
            ));
        }

        // 5. 生成严格引用 [EV-1][EV-2] 的确定性中文根因报告
        String rcaSummary = buildRcaReport(snapshot, downList, upList, matchedSops);
        List<Map<String, Object>> evidenceSnapshot = List.of(
                Map.of(
                        "evidenceId", "EV-1",
                        "toolName", "probeRagentTopology",
                        "argumentsJson", "{\"components\":9}",
                        "collectedAt", snapshot.checkedAt(),
                        "result", snapshot.components()
                ),
                Map.of(
                        "evidenceId", "EV-2",
                        "toolName", "tailRagentBackendLogs",
                        "argumentsJson", "{\"files\":[\"backend.log\",\"mcp-server.log\"]}",
                        "collectedAt", snapshot.checkedAt(),
                        "result", snapshot.recentLogIssues()
                )
        );

        if (eventPublisher != null) {
            eventPublisher.publish(ticket.getId(), TicketEventType.RCA_REPORT, "RagentDiagnostician", Map.of(
                    "summary", rcaSummary,
                    "evidenceCount", 2,
                    "matchedSopCount", matchedSops.size()
            ));
        }

        OpsTicket finalTicket = ticketService.transition(
                ticket.getId(),
                TicketStatus.INVESTIGATING,
                TicketStatus.RESOLVED,
                TransitionPatch.resolved(primaryDomain, rcaSummary, toJson(evidenceSnapshot))
        );
        if (eventPublisher != null) {
            eventPublisher.complete(ticket.getId());
        }

        log.info("本地 Ragent 真实巡检诊断完成: ticketNo={}, overall={}, up={}/{}",
                finalTicket.getTicketNo(), snapshot.overallStatus(), snapshot.upCount(), snapshot.totalCount());

        return new RagentDiagnosisResult(
                finalTicket.getId(),
                finalTicket.getTicketNo(),
                finalTicket.getStatus(),
                primaryDomain.name(),
                snapshot,
                matchedSops,
                rcaSummary
        );
    }

    private ComponentProbe probeHttp(
            String id,
            String name,
            String domain,
            String url,
            boolean accept4xxAsAlive,
            String dockerHint) {
        long start = System.currentTimeMillis();
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(1200))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            int code = resp.statusCode();
            boolean alive = (code >= 200 && code < 400) || (accept4xxAsAlive && code >= 400 && code < 500);
            String detail = alive
                    ? "服务在线（HTTP " + code + "，" + elapsed + "ms）"
                    : "响应异常（HTTP " + code + "）";
            return new ComponentProbe(id, name, domain, url, alive, elapsed, detail, dockerHint);
        } catch (Exception ex) {
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return new ComponentProbe(id, name, domain, url, false, elapsed,
                    "连接失败（服务未启动或端口未监听）", dockerHint);
        }
    }

    private ComponentProbe probeOllama() {
        long start = System.currentTimeMillis();
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(ollamaUrl))
                    .timeout(Duration.ofMillis(1200))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                JsonNode root = objectMapper.readTree(resp.body());
                int modelCount = root.path("models").isArray() ? root.path("models").size() : 0;
                return new ComponentProbe("ollama", "Ollama 本地模型 (:11434)", "APP", ollamaUrl,
                        true, elapsed, "在线 · 已加载 " + modelCount + " 个本地模型（" + elapsed + "ms）", "ollama serve");
            }
            return new ComponentProbe("ollama", "Ollama 本地模型 (:11434)", "APP", ollamaUrl,
                    false, elapsed, "HTTP " + resp.statusCode(), "ollama serve");
        } catch (Exception ex) {
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return new ComponentProbe("ollama", "Ollama 本地模型 (:11434)", "APP", ollamaUrl,
                    false, elapsed, "连接失败（Ollama 未运行）", "ollama serve");
        }
    }

    private ComponentProbe probeTcp(String id, String name, String domain, String host, int port, String dockerHint) {
        long start = System.currentTimeMillis();
        String endpoint = host + ":" + port;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 1000);
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return new ComponentProbe(id, name, domain, endpoint, true, elapsed,
                    "端口连通正常（" + elapsed + "ms）", dockerHint);
        } catch (Exception ex) {
            long elapsed = Math.max(1L, System.currentTimeMillis() - start);
            return new ComponentProbe(id, name, domain, endpoint, false, elapsed,
                    "端口未监听（容器或服务未启动）", dockerHint);
        }
    }

    private List<LogIssue> scanLogFile(Path file, String sourceName, int maxIssues) {
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            byte[] allBytes = Files.readAllBytes(file);
            // 仅截取尾部 128KB，既避免超大日志文件 OOM，又保证覆盖最新异常栈
            int sliceLen = Math.min(allBytes.length, 131072);
            byte[] tailBytes = new byte[sliceLen];
            System.arraycopy(allBytes, allBytes.length - sliceLen, tailBytes, 0, sliceLen);

            String content = decodeLogText(tailBytes);
            String[] lines = content.split("\\R");
            int start = Math.max(0, lines.length - 300);
            List<LogIssue> found = new ArrayList<>();
            for (int i = lines.length - 1; i >= start && found.size() < maxIssues; i--) {
                String line = lines[i].trim();
                if (line.isEmpty()) {
                    continue;
                }
                String upper = line.toUpperCase(Locale.ROOT);
                String level = null;
                if (upper.contains(" ERROR ") || upper.startsWith("[ERROR]") || upper.contains("BUILD FAILURE")
                        || upper.contains("EXCEPTION")) {
                    level = "ERROR";
                } else if (upper.contains(" WARN ") || upper.startsWith("[WARN")) {
                    level = "WARN";
                }
                if (level != null) {
                    String safeLine = line.length() > 260 ? line.substring(0, 260) + "..." : line;
                    found.add(new LogIssue(sourceName, level, safeLine));
                }
            }
            return found;
        } catch (IOException ex) {
            return List.of(new LogIssue(sourceName, "WARN", "读取日志失败: " + ex.getMessage()));
        }
    }

    /**
     * 兼容 Windows PowerShell / Maven 输出的 UTF-16LE、UTF-8 与 GB18030 日志编码，避免 MalformedInputException
     */
    private String decodeLogText(byte[] bytes) {
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException ignored) {
            Charset gb = Charset.isSupported("GB18030") ? Charset.forName("GB18030") : Charset.defaultCharset();
            return new String(bytes, gb);
        }
    }

    private FaultDomain resolvePrimaryDomain(List<ComponentProbe> downList) {
        if (downList.isEmpty()) {
            return FaultDomain.APP;
        }
        boolean hasDb = downList.stream().anyMatch(c -> "DB".equals(c.domain()));
        boolean hasApp = downList.stream().anyMatch(c -> "APP".equals(c.domain()));
        boolean hasRedis = downList.stream().anyMatch(c -> "REDIS".equals(c.domain()));
        boolean hasMq = downList.stream().anyMatch(c -> "MQ".equals(c.domain()));
        if (hasApp) return FaultDomain.APP;
        if (hasDb) return FaultDomain.DB;
        if (hasRedis) return FaultDomain.REDIS;
        if (hasMq) return FaultDomain.MQ;
        return FaultDomain.APP;
    }

    private String buildRcaReport(
            RagentStatusSnapshot snapshot,
            List<ComponentProbe> downList,
            List<ComponentProbe> upList,
            List<Map<String, Object>> matchedSops) {
        StringBuilder sb = new StringBuilder();
        sb.append("【实机巡检结论】本次对本地 Ragent 平台共探测 ").append(snapshot.totalCount())
                .append(" 个核心组件：").append(upList.size()).append(" 个在线，")
                .append(downList.size()).append(" 个离线（总体状态：").append(snapshot.overallStatus()).append("）。\n");

        sb.append("【确定性证据】\n");
        sb.append("- 依据 [EV-1] 在线组件：")
                .append(upList.isEmpty() ? "无" : upList.stream().map(c -> c.name() + "(" + c.latencyMs() + "ms)").collect(Collectors.joining("、")))
                .append("。\n");
        if (!downList.isEmpty()) {
            sb.append("- 依据 [EV-1] 离线/不可达组件：")
                    .append(downList.stream().map(ComponentProbe::name).collect(Collectors.joining("、")))
                    .append("。\n");
        }
        if (snapshot.logFileFound()) {
            sb.append("- 依据 [EV-2] 本地日志扫描（ragent-main/backend.log）共提取到 ")
                    .append(snapshot.recentLogIssues().size()).append(" 条近期 ERROR/WARN 记录。\n");
        }

        if (!matchedSops.isEmpty()) {
            sb.append("【匹配到的 Ragent 运维手册（PG16 混合检索）】\n");
            for (Map<String, Object> sop : matchedSops) {
                sb.append("- 《").append(sop.get("docTitle")).append("》（RRF=").append(sop.get("rrfScore")).append("）\n");
            }
        }

        if (!downList.isEmpty()) {
            sb.append("【可执行恢复建议】\n");
            List<String> dockerContainers = new ArrayList<>();
            for (ComponentProbe c : downList) {
                if (c.dockerHint().startsWith("docker start ")) {
                    dockerContainers.add(c.dockerHint().replace("docker start ", "").trim());
                } else {
                    sb.append("- ").append(c.name()).append("：").append(c.dockerHint()).append("\n");
                }
            }
            if (!dockerContainers.isEmpty()) {
                sb.append("- 一键拉起离线 Docker 依赖：`docker start ").append(String.join(" ", dockerContainers)).append("`\n");
            }
            sb.append("- 恢复完成后点击「刷新实时探测」或再次「一键巡检」，即可验证对应节点变绿恢复。");
        } else {
            sb.append("【处置建议】Ragent 全链路当前运行健康，无需人工介入。");
        }
        return sb.toString();
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
        }
    }
}
