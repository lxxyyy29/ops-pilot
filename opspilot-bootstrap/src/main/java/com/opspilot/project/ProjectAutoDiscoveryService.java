package com.opspilot.project;

import com.opspilot.project.TargetProjectModels.DiscoverDraftResponse;
import com.opspilot.project.TargetProjectModels.LogSourceConfig;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通用项目零配置自动发现引擎：
 * 扫描白名单本地目录，自动解析 docker-compose*.yml、application*.yml/.properties、
 * pom.xml/package.json/pyproject.toml/go.mod 与 *.log 文件，产出可微调的接入草案。
 */
@Service
public class ProjectAutoDiscoveryService {

    private static final Logger log = LoggerFactory.getLogger(ProjectAutoDiscoveryService.class);

    private static final Set<String> SKIP_DIRS = Set.of(
            ".git", "node_modules", "target", "dist", "build", ".idea", ".vscode",
            ".mvn", "__pycache__", "venv", ".venv", ".claude", ".qoder"
    );
    private static final Pattern GROUP_ID_PATTERN = Pattern.compile("<groupId>([^<\\s]+)</groupId>");
    private static final Pattern PORT_NUMBER_PATTERN = Pattern.compile("(\\d{2,5})");
    private static final Pattern JDBC_HOST_PORT_PATTERN = Pattern.compile("jdbc:[a-z0-9]+://([^:/\\s]+):(\\d{2,5})", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTTP_HOST_PORT_PATTERN = Pattern.compile("https?://([^:/\\s]+):(\\d{2,5})", Pattern.CASE_INSENSITIVE);

    private final ProjectSecurityValidator securityValidator;

    public ProjectAutoDiscoveryService(ProjectSecurityValidator securityValidator) {
        this.securityValidator = securityValidator;
    }

    public DiscoverDraftResponse discover(String rawRepoRoot) {
        Path root = securityValidator.validateLocalPath(rawRepoRoot, true, true);
        String folderName = root.getFileName() != null ? root.getFileName().toString() : "project";
        String projectKey = sanitizeKey(folderName);

        List<Path> composeFiles = new ArrayList<>();
        List<Path> appYamlFiles = new ArrayList<>();
        List<Path> appPropFiles = new ArrayList<>();
        List<Path> logFiles = new ArrayList<>();
        List<Path> javaRoots = new ArrayList<>();
        List<String> discoveredFiles = new ArrayList<>();
        String detectedType = "GENERIC";
        String pomGroupId = null;

        try {
            Files.walkFileTree(root, Set.of(), 4, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root)) {
                        String name = dir.getFileName().toString();
                        if (SKIP_DIRS.contains(name)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (dir.endsWith(Path.of("src", "main", "java"))) {
                            javaRoots.add(dir);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                    String rel = root.relativize(file).toString().replace('\\', '/');
                    if (name.startsWith("docker-compose") || name.startsWith("compose")) {
                        if (name.endsWith(".yml") || name.endsWith(".yaml")) {
                            composeFiles.add(file);
                            discoveredFiles.add(rel);
                        }
                    } else if ((name.equals("application.yml") || name.equals("application.yaml"))
                            && !rel.contains("/test/")) {
                        appYamlFiles.add(file);
                        discoveredFiles.add(rel);
                    } else if (name.equals("application.properties") && !rel.contains("/test/")) {
                        appPropFiles.add(file);
                        discoveredFiles.add(rel);
                    } else if (name.endsWith(".log") && !rel.contains("node_modules")) {
                        logFiles.add(file);
                        discoveredFiles.add(rel);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            log.warn("自动发现遍历目录异常: root={}, err={}", root, ex.getMessage());
        }

        // 推断项目语言类型与包前缀
        if (Files.exists(root.resolve("pom.xml"))) {
            detectedType = "JAVA_SPRING";
            discoveredFiles.add("pom.xml");
            pomGroupId = extractGroupIdFromPom(root.resolve("pom.xml"));
        } else if (Files.exists(root.resolve("build.gradle")) || Files.exists(root.resolve("build.gradle.kts"))) {
            detectedType = "JAVA_SPRING";
        } else if (Files.exists(root.resolve("go.mod"))) {
            detectedType = "GO";
            discoveredFiles.add("go.mod");
        } else if (Files.exists(root.resolve("pyproject.toml")) || Files.exists(root.resolve("requirements.txt"))) {
            detectedType = "PYTHON";
        } else if (Files.exists(root.resolve("package.json"))) {
            detectedType = "NODE";
            discoveredFiles.add("package.json");
        } else if (!composeFiles.isEmpty()) {
            detectedType = "DOCKER_COMPOSE";
        }

        String basePackage = inferBasePackage(javaRoots, pomGroupId);

        Map<String, TopologyNode> topologyMap = new LinkedHashMap<>();

        // 1. 解析 docker-compose*.yml 提取容器、端口与 depends_on
        for (Path composeFile : composeFiles) {
            parseComposeFile(composeFile, topologyMap);
        }

        // 2. 解析 application.yml / application.properties 提取主服务与下游依赖
        String discoveredAppName = null;
        for (Path yamlFile : appYamlFiles) {
            String appName = parseSpringYaml(yamlFile, projectKey, topologyMap);
            if (discoveredAppName == null && appName != null) {
                discoveredAppName = appName;
            }
        }
        for (Path propFile : appPropFiles) {
            String appName = parseSpringProperties(propFile, projectKey, topologyMap);
            if (discoveredAppName == null && appName != null) {
                discoveredAppName = appName;
            }
        }

        // 3. 组装日志源（本地 *.log 文件 + compose 容器日志）
        List<LogSourceConfig> logSources = new ArrayList<>();
        int logIdx = 1;
        for (Path logFile : logFiles) {
            String rel = root.relativize(logFile).toString().replace('\\', '/');
            logSources.add(new LogSourceConfig(
                    "log-file-" + (logIdx++),
                    logFile.getFileName().toString(),
                    "LOCAL_FILE",
                    rel,
                    null
            ));
        }

        String displayName = (discoveredAppName != null && !discoveredAppName.isBlank())
                ? discoveredAppName + "（自动发现）"
                : folderName + "（本地接入）";

        return new DiscoverDraftResponse(
                projectKey,
                displayName,
                detectedType,
                "LOCAL_PATH",
                root.toString(),
                basePackage,
                List.copyOf(topologyMap.values()),
                List.copyOf(logSources),
                discoveredFiles.stream().distinct().limit(20).toList()
        );
    }

    @SuppressWarnings("unchecked")
    private void parseComposeFile(Path composeFile, Map<String, TopologyNode> topologyMap) {
        try {
            String text = Files.readString(composeFile, StandardCharsets.UTF_8);
            Object parsed = new Yaml().load(text);
            if (!(parsed instanceof Map<?, ?> rootMap)) {
                return;
            }
            Object servicesObj = rootMap.get("services");
            if (!(servicesObj instanceof Map<?, ?> services)) {
                return;
            }

            // 第一遍记录 serviceKey -> nodeId 映射，便于还原 depends_on
            Map<String, String> serviceKeyToNodeId = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : services.entrySet()) {
                String serviceKey = String.valueOf(entry.getKey());
                if (!(entry.getValue() instanceof Map<?, ?> svcMap)) {
                    continue;
                }
                String containerName = svcMap.get("container_name") != null
                        ? String.valueOf(svcMap.get("container_name")).trim()
                        : serviceKey;
                serviceKeyToNodeId.put(serviceKey, sanitizeKey(containerName));
            }

            for (Map.Entry<?, ?> entry : services.entrySet()) {
                String serviceKey = String.valueOf(entry.getKey());
                if (!(entry.getValue() instanceof Map<?, ?> svcMap)) {
                    continue;
                }
                String containerName = svcMap.get("container_name") != null
                        ? String.valueOf(svcMap.get("container_name")).trim()
                        : serviceKey;
                String nodeId = serviceKeyToNodeId.getOrDefault(serviceKey, sanitizeKey(serviceKey));
                String image = svcMap.get("image") != null ? String.valueOf(svcMap.get("image")) : "";

                Integer hostPort = extractPrimaryHostPort(svcMap.get("ports"));
                if (hostPort == null) {
                    continue;
                }

                String domain = inferDomain(serviceKey + " " + containerName + " " + image, hostPort);
                String protocol = inferProtocol(serviceKey + " " + image, domain, hostPort);
                String endpoint = "HTTP".equals(protocol)
                        ? "http://127.0.0.1:" + hostPort
                        : "127.0.0.1:" + hostPort;

                List<String> deps = extractDependsOn(svcMap.get("depends_on"), serviceKeyToNodeId);
                String name = buildDisplayNodeName(containerName, hostPort);
                topologyMap.putIfAbsent(nodeId, new TopologyNode(
                        nodeId,
                        name,
                        domain,
                        protocol,
                        endpoint,
                        containerName,
                        true,
                        deps,
                        "docker start " + containerName
                ));
            }
        } catch (Exception ex) {
            log.debug("解析 compose 文件跳过: file={}, err={}", composeFile, ex.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private String parseSpringYaml(Path yamlFile, String projectKey, Map<String, TopologyNode> topologyMap) {
        try {
            String text = Files.readString(yamlFile, StandardCharsets.UTF_8);
            Object parsed = new Yaml().load(text);
            if (!(parsed instanceof Map<?, ?> map)) {
                return null;
            }
            Integer serverPort = asInteger(getNested(map, "server", "port"));
            String contextPath = asString(getNested(map, "server", "servlet", "context-path"));
            String appName = asString(getNested(map, "spring", "application", "name"));
            if (appName != null) {
                appName = appName.replaceAll("\\$\\{[^}]*}", "").trim();
            }

            List<String> discoveredDeps = new ArrayList<>();

            // 识别 JDBC 数据库
            String jdbcUrl = asString(getNested(map, "spring", "datasource", "url"));
            if (jdbcUrl != null) {
                Matcher m = JDBC_HOST_PORT_PATTERN.matcher(jdbcUrl);
                if (m.find()) {
                    String host = resolvePlaceholderHost(m.group(1));
                    int port = Integer.parseInt(m.group(2));
                    String depId = findOrAddInfraNode(topologyMap, "db-" + port, "数据库 (:" + port + ")", "DB", "TCP", host + ":" + port);
                    discoveredDeps.add(depId);
                }
            }

            // 识别 Redis
            Integer redisPort = asInteger(getNested(map, "spring", "data", "redis", "port"));
            String redisHost = resolvePlaceholderHost(asString(getNested(map, "spring", "data", "redis", "host")));
            if (redisPort != null) {
                String depId = findOrAddInfraNode(topologyMap, "redis-" + redisPort, "Redis 缓存 (:" + redisPort + ")", "REDIS", "TCP", redisHost + ":" + redisPort);
                discoveredDeps.add(depId);
            }

            // 识别 RocketMQ
            String rmqNs = asString(getNested(map, "rocketmq", "name-server"));
            if (rmqNs != null && rmqNs.contains(":")) {
                String cleanNs = rmqNs.split(";")[0].trim();
                String[] parts = cleanNs.split(":");
                if (parts.length == 2) {
                    try {
                        int port = Integer.parseInt(parts[1].trim());
                        String depId = findOrAddInfraNode(topologyMap, "rocketmq-" + port, "RocketMQ (:" + port + ")", "MQ", "TCP", resolvePlaceholderHost(parts[0]) + ":" + port);
                        discoveredDeps.add(depId);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            // 识别 LightRAG / 其他 HTTP 依赖
            String lightragUrl = asString(getNested(map, "rag", "graph", "lightrag", "base-url"));
            if (lightragUrl != null) {
                Matcher m = HTTP_HOST_PORT_PATTERN.matcher(lightragUrl);
                if (m.find()) {
                    int port = Integer.parseInt(m.group(2));
                    String depId = findOrAddInfraNode(topologyMap, "lightrag-" + port, "LightRAG (:" + port + ")", "APP", "HTTP", lightragUrl);
                    discoveredDeps.add(depId);
                }
            }

            // 加入主应用节点并关联所有既有基础设施节点作为依赖
            if (serverPort != null) {
                String appId = projectKey + "-app";
                Set<String> allDeps = new LinkedHashSet<>(discoveredDeps);
                for (TopologyNode existing : topologyMap.values()) {
                    if (!existing.id().equals(appId) && !"APP".equals(existing.domain())) {
                        allDeps.add(existing.id());
                    }
                }
                String pathSuffix = (contextPath != null && !contextPath.isBlank())
                        ? (contextPath.startsWith("/") ? contextPath : "/" + contextPath)
                        : "/";
                String endpoint = "http://127.0.0.1:" + serverPort + pathSuffix;
                String display = (appName != null && !appName.isBlank() ? appName : projectKey) + " 主服务 (:" + serverPort + ")";
                topologyMap.putIfAbsent(appId, new TopologyNode(
                        appId,
                        display,
                        "APP",
                        "HTTP",
                        endpoint,
                        null,
                        true,
                        List.copyOf(allDeps),
                        "启动主应用服务 (port " + serverPort + ")"
                ));
            }
            return appName;
        } catch (Exception ex) {
            log.debug("解析 application.yml 跳过: file={}, err={}", yamlFile, ex.getMessage());
            return null;
        }
    }

    private String parseSpringProperties(Path propFile, String projectKey, Map<String, TopologyNode> topologyMap) {
        try (InputStream in = Files.newInputStream(propFile)) {
            Properties props = new Properties();
            props.load(in);
            String portStr = props.getProperty("server.port");
            String appName = props.getProperty("spring.application.name");
            if (portStr != null) {
                int port = Integer.parseInt(portStr.trim());
                String appId = projectKey + "-app";
                Set<String> deps = new LinkedHashSet<>();
                for (TopologyNode existing : topologyMap.values()) {
                    if (!existing.id().equals(appId)) {
                        deps.add(existing.id());
                    }
                }
                topologyMap.putIfAbsent(appId, new TopologyNode(
                        appId,
                        (appName != null ? appName : projectKey) + " 主服务 (:" + port + ")",
                        "APP",
                        "HTTP",
                        "http://127.0.0.1:" + port + "/",
                        null,
                        true,
                        List.copyOf(deps),
                        "启动主应用服务 (port " + port + ")"
                ));
            }
            return appName;
        } catch (Exception ex) {
            return null;
        }
    }

    private String findOrAddInfraNode(
            Map<String, TopologyNode> topologyMap,
            String fallbackId,
            String name,
            String domain,
            String protocol,
            String endpoint) {
        // 如果 compose 里已经发现了同端口节点，直接复用该节点 ID 建立依赖边
        String portToken = ":" + endpoint.substring(endpoint.lastIndexOf(':') + 1).replaceAll("\\D.*", "");
        for (TopologyNode existing : topologyMap.values()) {
            if (existing.endpoint() != null && existing.endpoint().contains(portToken)) {
                return existing.id();
            }
        }
        topologyMap.put(fallbackId, new TopologyNode(
                fallbackId, name, domain, protocol, endpoint, null, true, List.of(), "检查依赖服务 " + endpoint
        ));
        return fallbackId;
    }

    private Integer extractPrimaryHostPort(Object portsObj) {
        if (!(portsObj instanceof Collection<?> ports)) {
            return null;
        }
        for (Object item : ports) {
            if (item == null) continue;
            if (item instanceof Map<?, ?> portMap) {
                Integer published = asInteger(portMap.get("published"));
                if (published != null) return published;
            }
            String text = String.valueOf(item).trim().replace("\"", "");
            // 形如 "15432:5432" 或 "127.0.0.1:6379:6379" 或 "8080:8080/tcp"
            String[] parts = text.split(":");
            if (parts.length == 2) {
                Integer p = parseFirstInt(parts[0]);
                if (p != null) return p;
            } else if (parts.length >= 3) {
                Integer p = parseFirstInt(parts[1]);
                if (p != null) return p;
            }
        }
        return null;
    }

    private List<String> extractDependsOn(Object dependsObj, Map<String, String> serviceKeyToNodeId) {
        List<String> deps = new ArrayList<>();
        if (dependsObj instanceof Collection<?> col) {
            for (Object o : col) {
                String key = String.valueOf(o);
                deps.add(serviceKeyToNodeId.getOrDefault(key, sanitizeKey(key)));
            }
        } else if (dependsObj instanceof Map<?, ?> map) {
            for (Object o : map.keySet()) {
                String key = String.valueOf(o);
                deps.add(serviceKeyToNodeId.getOrDefault(key, sanitizeKey(key)));
            }
        }
        return deps;
    }

    private String inferBasePackage(List<Path> javaRoots, String pomGroupId) {
        for (Path javaRoot : javaRoots) {
            try {
                Path cur = javaRoot;
                List<String> segments = new ArrayList<>();
                for (int depth = 0; depth < 4; depth++) {
                    List<Path> subDirs;
                    try (var stream = Files.list(cur)) {
                        subDirs = stream.filter(Files::isDirectory).toList();
                    }
                    if (subDirs.size() == 1) {
                        cur = subDirs.get(0);
                        segments.add(cur.getFileName().toString());
                    } else {
                        break;
                    }
                }
                if (segments.size() >= 2) {
                    return String.join(".", segments);
                }
            } catch (IOException ignored) {
            }
        }
        return pomGroupId;
    }

    private String extractGroupIdFromPom(Path pomFile) {
        try {
            String content = Files.readString(pomFile, StandardCharsets.UTF_8);
            // 优先跳过 <parent> 块里的 groupId
            String withoutParent = content.replaceAll("(?s)<parent>.*?</parent>", "");
            Matcher m = GROUP_ID_PATTERN.matcher(withoutParent);
            if (m.find()) {
                return m.group(1).trim();
            }
            Matcher fallback = GROUP_ID_PATTERN.matcher(content);
            return fallback.find() ? fallback.group(1).trim() : null;
        } catch (IOException ex) {
            return null;
        }
    }

    private static String inferDomain(String hint, int port) {
        String lower = hint.toLowerCase(Locale.ROOT);
        if (lower.contains("redis") || port == 6379 || port == 16379) return "REDIS";
        if (lower.contains("rocketmq") || lower.contains("rmq") || lower.contains("kafka") || lower.contains("rabbit") || port == 9876) return "MQ";
        if (lower.contains("postgres") || lower.contains("mysql") || lower.contains("mariadb") || lower.contains("neo4j") || lower.contains("mongo")
                || port == 5432 || port == 3306 || port == 7474) return "DB";
        return "APP";
    }

    private static String inferProtocol(String hint, String domain, int port) {
        String lower = hint.toLowerCase(Locale.ROOT);
        if (lower.contains("neo4j") && port == 7474) return "HTTP";
        if ("DB".equals(domain) || "REDIS".equals(domain) || "MQ".equals(domain)) return "TCP";
        return "HTTP";
    }

    private static String buildDisplayNodeName(String containerName, int port) {
        return containerName + " (:" + port + ")";
    }

    private static Object getNested(Map<?, ?> map, String... keys) {
        Object cur = map;
        for (String key : keys) {
            if (!(cur instanceof Map<?, ?> m)) {
                return null;
            }
            cur = m.get(key);
        }
        return cur;
    }

    private static String asString(Object obj) {
        return obj == null ? null : String.valueOf(obj).trim();
    }

    private static Integer asInteger(Object obj) {
        if (obj instanceof Number n) return n.intValue();
        if (obj == null) return null;
        return parseFirstInt(String.valueOf(obj));
    }

    private static Integer parseFirstInt(String text) {
        if (text == null) return null;
        Matcher m = PORT_NUMBER_PATTERN.matcher(text);
        if (!m.find()) return null;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String resolvePlaceholderHost(String host) {
        if (host == null || host.isBlank() || host.contains("${")) {
            return "127.0.0.1";
        }
        return host.trim();
    }

    static String sanitizeKey(String raw) {
        String cleaned = raw.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9_-]+", "-")
                .replaceAll("^-+|-+$", "");
        if (cleaned.length() < 2) {
            cleaned = "proj-" + cleaned;
        }
        return cleaned.length() > 48 ? cleaned.substring(0, 48) : cleaned;
    }
}
