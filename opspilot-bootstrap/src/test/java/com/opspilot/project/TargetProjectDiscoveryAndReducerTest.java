package com.opspilot.project;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.project.TargetProjectModels.ComponentHealthStatus;
import com.opspilot.project.TargetProjectModels.DiscoverDraftResponse;
import com.opspilot.project.TargetProjectModels.ProbeOutcome;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import com.opspilot.project.TopologyRootCauseReducer.ReductionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 工单 01 核心单元测试：
 * 1. 目录一键自动发现（docker-compose + application.yml + pom.xml + src/main/java + *.log）
 * 2. 安全护栏（路径白名单防穿越、容器名防注入、SSRF 云元数据与非 HTTP 协议拦截、Git 凭证拦截）
 * 3. 确定性依赖拓扑根因归约（一级根因 vs 连带受影响 + 依赖环防死循环）
 */
class TargetProjectDiscoveryAndReducerTest {

    @Test
    void autoDiscoveryShouldParseComposeSpringYamlPackageAndLogs(@TempDir Path tempRoot) throws Exception {
        Path projectDir = tempRoot.resolve("demo-shop-service");
        Files.createDirectories(projectDir.resolve("src/main/java/com/acme/shop/order"));
        Files.createDirectories(projectDir.resolve("src/main/resources"));

        Files.writeString(projectDir.resolve("pom.xml"), """
                <project>
                  <groupId>com.acme.shop</groupId>
                  <artifactId>demo-shop</artifactId>
                </project>
                """, StandardCharsets.UTF_8);

        Files.writeString(projectDir.resolve("docker-compose.yml"), """
                services:
                  mysql:
                    container_name: shop-mysql
                    image: mysql:8.0
                    ports:
                      - "3307:3306"
                  redis:
                    container_name: shop-redis
                    image: redis:7
                    ports:
                      - "6380:6379"
                  gateway:
                    container_name: shop-gateway
                    image: nginx:alpine
                    ports:
                      - "8088:80"
                    depends_on:
                      - mysql
                      - redis
                """, StandardCharsets.UTF_8);

        Files.writeString(projectDir.resolve("src/main/resources/application.yml"), """
                server:
                  port: 9091
                  servlet:
                    context-path: /api/shop
                spring:
                  application:
                    name: demo-shop
                  datasource:
                    url: jdbc:mysql://127.0.0.1:3307/shop
                  data:
                    redis:
                      host: 127.0.0.1
                      port: 6380
                """, StandardCharsets.UTF_8);

        Files.writeString(projectDir.resolve("backend.log"), "2026-12-16 INFO started\n", StandardCharsets.UTF_8);

        ProjectSecurityValidator validator = new ProjectSecurityValidator(List.of(tempRoot));
        ProjectAutoDiscoveryService discovery = new ProjectAutoDiscoveryService(validator);

        DiscoverDraftResponse draft = discovery.discover(projectDir.toString());

        assertThat(draft.projectKey()).isEqualTo("demo-shop-service");
        assertThat(draft.projectType()).isEqualTo("JAVA_SPRING");
        assertThat(draft.sourceMode()).isEqualTo("LOCAL_PATH");
        assertThat(draft.basePackage()).isEqualTo("com.acme.shop.order");
        assertThat(draft.logSources()).anyMatch(l -> "LOCAL_FILE".equals(l.type()) && "backend.log".equals(l.pathOrTarget()));
        assertThat(draft.topology()).extracting(TopologyNode::id)
                .contains("shop-mysql", "shop-redis", "shop-gateway", "demo-shop-service-app");

        TopologyNode appNode = draft.topology().stream()
                .filter(n -> "demo-shop-service-app".equals(n.id()))
                .findFirst()
                .orElseThrow();
        assertThat(appNode.endpoint()).isEqualTo("http://127.0.0.1:9091/api/shop");
        assertThat(appNode.dependsOn()).contains("shop-mysql", "shop-redis");
    }

    @Test
    void securityValidatorShouldBlockOutOfWhitelistPathSsrfAndInjection(@TempDir Path allowedRoot, @TempDir Path outsideDir) {
        ProjectSecurityValidator validator = new ProjectSecurityValidator(List.of(allowedRoot));

        // 1. 越出白名单根目录必须拦截
        assertThatThrownBy(() -> validator.validateLocalPath(outsideDir.toString(), true, true))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);

        // 2. 路径穿越逃逸必须拦截
        Path escaped = allowedRoot.resolve("..").resolve(outsideDir.getFileName());
        assertThatThrownBy(() -> validator.validateLocalPath(escaped.toString(), false, false))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);

        // 3. SSRF 非法协议与云元数据地址必须拦截
        for (String dangerousUrl : List.of(
                "file:///etc/passwd",
                "gopher://127.0.0.1:6379/_INFO",
                "http://169.254.169.254/latest/meta-data/",
                "http://metadata.google.internal/computeMetadata/v1/",
                "http://0.0.0.0:8080/health"
        )) {
            assertThatThrownBy(() -> validator.validateRemoteHttpUrl(dangerousUrl, "testUrl"))
                    .isInstanceOf(BizException.class)
                    .extracting(e -> ((BizException) e).getErrorCode())
                    .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);
        }

        // 4. 容器名命令注入必须拦截
        assertThatThrownBy(() -> validator.validateContainerName("ragent-postgres; rm -rf /"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);

        // 5. Git URL 内嵌凭证必须拦截
        assertThatThrownBy(() -> validator.validateGitRepoUrl("https://user:secret123@github.com/org/repo.git"))
                .isInstanceOf(BizException.class)
                .extracting(e -> ((BizException) e).getErrorCode())
                .isEqualTo(ErrorCode.PROJECT_SECURITY_BLOCKED);
    }

    @Test
    void topologyReducerShouldMarkOnlineNodeWithDownDependencyAsCascadingImpact() {
        TopologyRootCauseReducer reducer = new TopologyRootCauseReducer();
        List<TopologyNode> nodes = List.of(
                new TopologyNode("lightrag", "LightRAG 知识图谱", "APP", "HTTP", "http://127.0.0.1:9621/health", "lightrag", false, List.of("neo4j"), ""),
                new TopologyNode("neo4j", "Neo4j 图数据库", "DB", "HTTP", "http://127.0.0.1:7474", "neo4j", true, List.of(), ""),
                new TopologyNode("redis", "Redis 缓存", "REDIS", "TCP", "127.0.0.1:6379", null, true, List.of(), "")
        );
        Map<String, ProbeOutcome> outcomes = Map.of(
                "lightrag", new ProbeOutcome(true, 5, "HTTP 200"),
                "neo4j", new ProbeOutcome(false, 2, "连接失败"),
                "redis", new ProbeOutcome(true, 1, "在线")
        );

        ReductionResult result = reducer.reduce(nodes, outcomes);

        assertThat(result.rootCauseCandidates()).extracting(ComponentHealthStatus::id).containsExactly("neo4j");
        ComponentHealthStatus lightrag = result.components().stream()
                .filter(c -> "lightrag".equals(c.id())).findFirst().orElseThrow();
        assertThat(lightrag.up()).isTrue();
        assertThat(lightrag.role()).isEqualTo("CASCADING_IMPACT");
        assertThat(lightrag.blockedBy()).containsExactly("Neo4j 图数据库");
        assertThat(result.cascadingNodes()).extracting(ComponentHealthStatus::id).contains("lightrag");

        ComponentHealthStatus redis = result.components().stream()
                .filter(c -> "redis".equals(c.id())).findFirst().orElseThrow();
        assertThat(redis.role()).isEqualTo("HEALTHY");
        assertThat(redis.blockedBy()).isEmpty();
    }

    @Test
    void containerStateGuardShouldParseDockerInspectAndDetectPausedContainers() {
        Map<String, String> states = TargetProjectService.parseDockerContainerStates("""
                /opspilot-12306-mysql|paused
                /opspilot-12306-redis|running
                (bad line without separator)
                /opspilot-12306-rocketmq|exited
                """);

        assertThat(states)
                .containsEntry("opspilot-12306-mysql", "paused")
                .containsEntry("opspilot-12306-redis", "running")
                .containsEntry("opspilot-12306-rocketmq", "exited");
        assertThat(TargetProjectService.unavailableContainerDetail("paused"))
                .contains("paused")
                .contains("docker pause");
        assertThat(TargetProjectService.unavailableContainerDetail("exited")).contains("exited");
        assertThat(TargetProjectService.unavailableContainerDetail("running")).isNull();
    }

    @Test
    void topologyReducerShouldDistinguishRootCauseFromCascadingImpactAndHandleCycles() {
        TopologyRootCauseReducer reducer = new TopologyRootCauseReducer();

        List<TopologyNode> nodes = List.of(
                new TopologyNode("app", "主服务", "APP", "HTTP", "http://127.0.0.1:9090", null, true, List.of("pg", "redis", "lightrag"), ""),
                new TopologyNode("lightrag", "图谱服务", "APP", "HTTP", "http://127.0.0.1:9621", "lightrag", false, List.of("neo4j"), ""),
                new TopologyNode("pg", "PostgreSQL", "DB", "TCP", "127.0.0.1:5432", "ragent-postgres", true, List.of(), ""),
                new TopologyNode("redis", "Redis", "REDIS", "TCP", "127.0.0.1:6379", "ragent-redis", true, List.of(), ""),
                new TopologyNode("neo4j", "Neo4j", "DB", "HTTP", "http://127.0.0.1:7474", "neo4j", true, List.of(), "")
        );

        Map<String, ProbeOutcome> outcomes = Map.of(
                "app", new ProbeOutcome(false, 2, "连接失败"),
                "lightrag", new ProbeOutcome(false, 2, "连接失败"),
                "pg", new ProbeOutcome(false, 2, "端口未监听"),
                "redis", new ProbeOutcome(true, 1, "在线"),
                "neo4j", new ProbeOutcome(false, 2, "连接失败")
        );

        ReductionResult result = reducer.reduce(nodes, outcomes);

        assertThat(result.rootCauseCandidates()).extracting(ComponentHealthStatus::id)
                .containsExactlyInAnyOrder("pg", "neo4j");
        assertThat(result.cascadingNodes()).extracting(ComponentHealthStatus::id)
                .containsExactlyInAnyOrder("app", "lightrag");

        ComponentHealthStatus appStatus = result.cascadingNodes().stream()
                .filter(c -> "app".equals(c.id())).findFirst().orElseThrow();
        assertThat(appStatus.blockedBy()).containsExactlyInAnyOrder("PostgreSQL", "Neo4j");

        // 环路兜底：A <-> B 都离线且无外部根因时，双方均兜底标为 ROOT_CAUSE_CANDIDATE
        List<TopologyNode> cycleNodes = List.of(
                new TopologyNode("a", "SvcA", "APP", "HTTP", "http://127.0.0.1:8001", null, true, List.of("b"), ""),
                new TopologyNode("b", "SvcB", "APP", "HTTP", "http://127.0.0.1:8002", null, true, List.of("a"), "")
        );
        ReductionResult cycleResult = reducer.reduce(cycleNodes, Map.of(
                "a", new ProbeOutcome(false, 1, "down"),
                "b", new ProbeOutcome(false, 1, "down")
        ));
        assertThat(cycleResult.rootCauseCandidates()).extracting(ComponentHealthStatus::id)
                .containsExactlyInAnyOrder("a", "b");
        assertThat(cycleResult.cascadingNodes()).isEmpty();
    }
}
