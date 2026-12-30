package com.opspilot.agent.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.RcaVerdict;
import com.opspilot.common.spi.ProjectProbePort;
import com.opspilot.common.spi.ProjectProbePort.ContainerRuntimeInfo;
import com.opspilot.common.spi.ProjectProbePort.ProjectTopologyEvidence;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回归报告缺陷修复：
 * 1) 非容器根因节点（如被杀的 MCP 进程）不得错绑到未参与拓扑的离线容器（ragent-redis）；
 * 2) ExitCode=137 仅在 OOMKilled=true 时才判 OOM，否则只表述为 SIGKILL（OOM 未确认）；
 * 3) 根因容器存在时仍按对应容器证据给出容器级结论。
 */
class RcaVerdictSynthesizerContainerBindingTest {

    private final RcaVerdictSynthesizer synthesizer = new RcaVerdictSynthesizer(new ObjectMapper());

    @Test
    void shouldNotBindUnrelatedExitedContainerToNonContainerRootCause() {
        ProjectTopologyEvidence topology = new ProjectTopologyEvidence(
                1L, "ragent-local", "Ragent AI", "DEGRADED", 8, 9,
                List.of("ragent-mcp"),
                List.of("MCP 工具服务 (:9099)"),
                List.of(),
                "2026-12-18T06:00:00Z",
                Map.of("ragent-postgres", "ragent-postgres")
        );
        List<ContainerRuntimeInfo> containers = List.of(
                new ContainerRuntimeInfo("ragent-redis", true, "exited", false, 0, false, 0,
                        "", "", "STOPPED_NORMALLY (ExitCode 0)", List.of())
        );

        RcaVerdictSynthesizer.DeterministicProjectDiagnosis result = synthesizer.buildDeterministicProjectVerdict(
                "Ragent AI", topology, "EV-1", containers, "EV-2", List.of(), null, null, null, "测试");

        RcaVerdict verdict = result.verdict();
        assertThat(verdict.primaryRootCause().target()).isEqualTo("MCP 工具服务 (:9099)");
        assertThat(verdict.primaryRootCause().summary()).doesNotContain("ragent-redis");
        assertThat(verdict.recommendedAction().type()).isEqualTo(RcaVerdict.ACTION_MANUAL_CHECK);
    }

    @Test
    void shouldTreatExitCode137WithoutOomKilledAsUnconfirmedSigkill() {
        ProjectTopologyEvidence topology = new ProjectTopologyEvidence(
                1L, "ragent-local", "Ragent AI", "DEGRADED", 8, 9,
                List.of("ragent-rustfs"),
                List.of("RustFS 对象存储 (:9000)"),
                List.of(),
                "2026-12-18T06:00:00Z",
                Map.of("ragent-rustfs", "ragent-rustfs")
        );
        List<ContainerRuntimeInfo> containers = List.of(
                new ContainerRuntimeInfo("ragent-rustfs", true, "exited", false, 137, false, 0,
                        "", "", "SIGKILL (ExitCode 137, OOM_UNCONFIRMED)", List.of())
        );

        RcaVerdictSynthesizer.DeterministicProjectDiagnosis result = synthesizer.buildDeterministicProjectVerdict(
                "Ragent AI", topology, "EV-1", containers, "EV-2", List.of(), null, null, null, "测试");

        RcaVerdict verdict = result.verdict();
        assertThat(verdict.primaryRootCause().target()).contains("ragent-rustfs");
        assertThat(verdict.primaryRootCause().summary())
                .contains("SIGKILL")
                .contains("OOMKilled=false")
                .doesNotContain("发生 OOM 内存溢出被系统强杀");
        assertThat(verdict.recommendedAction().summary())
                .contains("OOMKilled=false")
                .doesNotContain("调大容器");
    }

    @Test
    void shouldDiagnosePausedContainerWithUnpauseActionInsteadOfStoppedNormally() {
        ProjectTopologyEvidence topology = new ProjectTopologyEvidence(
                14L, "index12306-local", "12306 铁路购票系统", "DEGRADED", 3, 4,
                List.of("index12306-mysql"),
                List.of("MySQL 购票库 (:3307)"),
                List.of("12306 聚合服务 (:9005)（受上游阻塞：MySQL 购票库 (:3307)）"),
                "2026-12-18T06:51:39Z",
                Map.of("index12306-mysql", "opspilot-12306-mysql")
        );
        List<ContainerRuntimeInfo> containers = List.of(
                new ContainerRuntimeInfo("opspilot-12306-mysql", true, "paused", false, 0, false, 0,
                        "", "", "PAUSED (docker pause)", List.of())
        );

        RcaVerdict verdict = synthesizer.buildDeterministicProjectVerdict(
                "12306 铁路购票系统", topology, "EV-1", containers, "EV-2",
                List.of(), "EV-3", null, null, "MySQL 容器假死").verdict();

        assertThat(verdict.primaryRootCause().target()).contains("opspilot-12306-mysql");
        assertThat(verdict.primaryRootCause().summary())
                .contains("docker pause")
                .doesNotContain("正常退出状态");
        assertThat(verdict.recommendedAction().type()).isEqualTo(RcaVerdict.ACTION_MANUAL_CHECK);
        assertThat(verdict.recommendedAction().summary()).contains("unpause");
        assertThat(verdict.codeOrConfigLocation()).isNull();
    }

    @Test
    void shouldNotCiteStaleThirdPartyLibraryExceptionForDownRootNode() {
        ProjectTopologyEvidence topology = new ProjectTopologyEvidence(
                14L, "index12306-local", "12306 铁路购票系统", "DEGRADED", 3, 4,
                List.of("index12306-aggregation"),
                List.of("12306 聚合服务 (:9005)"),
                List.of(),
                "2026-12-18T06:49:33Z",
                Map.of()
        );
        List<ProjectProbePort.RootExceptionEvidence> staleExceptions = List.of(
                new ProjectProbePort.RootExceptionEvidence(
                        "agg-run.log", "LOCAL_FILE", "JAVA",
                        "io.netty.channel.StacklessClosedChannelException", "null",
                        "org.redisson.spring.data.connection.RedissonBaseReactive.lambda$read$5",
                        "org/redisson/spring/data/connection/RedissonBaseReactive.java", 91,
                        List.of(), "Caused by: io.netty.channel.StacklessClosedChannelException: null")
        );

        RcaVerdict verdict = synthesizer.buildDeterministicProjectVerdict(
                "12306 铁路购票系统", topology, "EV-1", List.of(), "EV-2",
                staleExceptions, "EV-3", null, null, "聚合服务进程崩溃").verdict();

        assertThat(verdict.primaryRootCause().summary())
                .contains("12306 聚合服务")
                .doesNotContain("StacklessClosedChannelException");
        assertThat(verdict.codeOrConfigLocation()).isNull();
    }

    @Test
    void shouldKeepOomDiagnosisWhenOomKilledTrue() {
        ProjectTopologyEvidence topology = new ProjectTopologyEvidence(
                1L, "ragent-local", "Ragent AI", "DEGRADED", 8, 9,
                List.of("neo4j"),
                List.of("Neo4j 图数据库 (:7474)"),
                List.of(),
                "2026-12-18T06:00:00Z",
                Map.of("neo4j", "neo4j")
        );
        List<ContainerRuntimeInfo> containers = List.of(
                new ContainerRuntimeInfo("neo4j", true, "exited", false, 137, true, 0,
                        "", "", "OOM_KILLED (ExitCode 137)", List.of())
        );

        RcaVerdict verdict = synthesizer.buildDeterministicProjectVerdict(
                "Ragent AI", topology, "EV-1", containers, "EV-2", List.of(), null, null, null, "测试").verdict();

        assertThat(verdict.primaryRootCause().summary()).contains("发生 OOM 内存溢出被系统强杀");
        assertThat(verdict.recommendedAction().summary()).contains("调大容器");
    }

    @Test
    void shouldDiagnoseReachableHttp503WithPhpSqliteLockWithoutInfraContainerMislabel() {
        ProjectTopologyEvidence topology = new ProjectTopologyEvidence(
                30L, "cloud-php-api", "云端 PHP API", "DOWN", 0, 1,
                List.of("cloud-php-api-http"),
                List.of("cloud-php-api HTTP (:8080)"),
                List.of(),
                "2026-12-23T06:57:33Z",
                Map.of()
        );
        List<ProjectProbePort.RootExceptionEvidence> phpExceptions = List.of(
                new ProjectProbePort.RootExceptionEvidence(
                        "PHP 远端日志", "REMOTE_HTTP_TAIL", "PHP",
                        "PhpLogError", "OrderService.list failed: database is locked at /opt/cloud-php-api/src/db.php:31",
                        null, "/opt/cloud-php-api/src/db.php", 31,
                        List.of("/opt/cloud-php-api/src/db.php:31"), "OrderService.list failed")
        );
        ProjectProbePort.RuntimeMetricsEvidence metrics = new ProjectProbePort.RuntimeMetricsEvidence(
                true, "http://35.201.208.251:8080/health", true, "DOWN",
                "{\"status\":\"DOWN\"}", "http://35.201.208.251:8080/metrics", true,
                Map.of("fault_enabled", "1", "up{service=\"cloud-php-api\"}", "0")
        );

        RcaVerdict verdict = synthesizer.buildDeterministicProjectVerdict(
                "云端 PHP API", topology, "EV-1", List.of(), "EV-2",
                phpExceptions, "EV-3", null, null, metrics, "EV-4", "budget").verdict();

        assertThat(verdict.lockLevel()).isEqualTo(RcaVerdict.LEVEL_RESOURCE);
        assertThat(verdict.confidence()).isEqualTo(RcaVerdict.CONF_HIGH);
        assertThat(verdict.primaryRootCause().target()).isEqualTo("/opt/cloud-php-api/src/db.php:31");
        assertThat(verdict.primaryRootCause().summary())
                .contains("服务端口可达")
                .contains("非容器停止或端口不可达")
                .contains("fault_enabled=1")
                .contains("EV-3")
                .contains("EV-4")
                .doesNotContain("不可达（在线");
        assertThat(verdict.codeOrConfigLocation()).isNotNull();
        assertThat(verdict.codeOrConfigLocation().language()).isEqualTo("PHP");
        assertThat(verdict.codeOrConfigLocation().line()).isEqualTo(31);
    }

    @Test
    void shouldIncludeHttp503AndEv3DatabaseTimeoutWithoutInternalNamesInReport() {
        ProjectTopologyEvidence topology = new ProjectTopologyEvidence(
                2L, "demo-api", "演示服务", "DEGRADED", 0, 1,
                List.of("primary"),
                List.of("主服务 (:19123)"),
                List.of(),
                "2026-12-30T13:00:00Z",
                Map.of(),
                List.of(),
                Map.of("primary", "服务在线但健康检查返回 HTTP 503（status=DOWN, database timeout after 5000ms）")
        );
        List<ProjectProbePort.RootExceptionEvidence> exceptions = List.of(
                new ProjectProbePort.RootExceptionEvidence(
                        "远端日志", "REMOTE_HTTP_TAIL", "PYTHON",
                        "Http503Error", "503 database timeout after 5000ms",
                        null, null, null, List.of(), "503 database timeout after 5000ms"
                )
        );

        RcaVerdictSynthesizer.DeterministicProjectDiagnosis diag = synthesizer.buildDeterministicProjectVerdict(
                "演示服务", topology, "EV-1", List.of(), "EV-2", exceptions, "EV-3", null, null,
                "OPSPILOT_LLM_API_KEY 未配置，无法调用大模型");

        assertThat(diag.verdict().primaryRootCause().summary())
                .contains("503")
                .contains("database timeout after 5000ms")
                .contains("[EV-3]")
                .doesNotContain("不可达（");
        assertThat(diag.verdict().lockLevel()).isNotEqualTo(RcaVerdict.LEVEL_INFRA_CONTAINER);

        String report = diag.summaryText();
        assertThat(report).contains("未填 AI Key（去设置填，可选）");
        for (String forbidden : List.of(
                "OPSPILOT_LLM_API_KEY", "RULE_DEGRADED", "INFRA_CONTAINER",
                "MEDIUM", "HIGH", "LOW", "CODE_LINE", "RESOURCE",
                "EXTERNAL_DEP", "INCONCLUSIVE", "MANUAL_CHECK")) {
            assertThat(report).doesNotContain(forbidden);
        }
    }

    @Test
    void shouldIncludeEv3TimeoutEvenWithoutRootProbeDetail() {
        ProjectTopologyEvidence topology = new ProjectTopologyEvidence(
                3L, "demo-api-2", "演示服务2", "DEGRADED", 0, 1,
                List.of("primary"),
                List.of("主服务 (:19124)"),
                List.of(),
                "2026-12-30T13:00:00Z",
                Map.of()
        );
        List<ProjectProbePort.RootExceptionEvidence> exceptions = List.of(
                new ProjectProbePort.RootExceptionEvidence(
                        "远端日志", "REMOTE_HTTP_TAIL", "PYTHON",
                        "DatabaseTimeoutError", "503 database timeout after 5000ms",
                        null, null, null, List.of(), "503 database timeout after 5000ms"
                )
        );

        RcaVerdictSynthesizer.DeterministicProjectDiagnosis diag = synthesizer.buildDeterministicProjectVerdict(
                "演示服务2", topology, "EV-1", List.of(), "EV-2", exceptions, "EV-3", null, null,
                "未填 AI Key（去设置填，可选）");

        assertThat(diag.verdict().primaryRootCause().summary())
                .contains("503 database timeout after 5000ms")
                .contains("[EV-3]")
                .doesNotContain("不可达");
    }
}