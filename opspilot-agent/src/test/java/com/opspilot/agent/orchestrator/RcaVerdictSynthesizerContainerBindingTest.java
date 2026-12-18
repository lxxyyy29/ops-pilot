package com.opspilot.agent.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.model.RcaVerdict;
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
}