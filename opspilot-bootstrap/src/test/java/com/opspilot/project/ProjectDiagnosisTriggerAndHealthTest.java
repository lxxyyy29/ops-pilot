package com.opspilot.project;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.project.TargetProjectModels.ComponentHealthStatus;
import com.opspilot.project.TargetProjectModels.ProjectStatusSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ProjectDiagnosisTriggerAndHealthTest {

    @Test
    void shouldDistinguishDifferentFaultsOnSameNodeInRootCauseHash() {
        ProjectStatusSnapshot dbPool = snapshotWithDetail(
                "cfm-app", "服务在线但健康检查返回 HTTP 503（status=DOWN, down=[db], active_faults=[db-pool]）");
        ProjectStatusSnapshot dbDeadlock = snapshotWithDetail(
                "cfm-app", "服务在线但健康检查返回 HTTP 503（status=DOWN, down=[db], active_faults=[db-deadlock]）");
        ProjectStatusSnapshot dbSlow = snapshotWithDetail(
                "cfm-app", "服务在线但健康检查返回 HTTP 503（status=DEGRADED, degraded=[db], active_faults=[db-slow]）");
        ProjectStatusSnapshot memLeak = snapshotWithDetail(
                "cfm-app", "服务在线但健康检查返回 HTTP 503（status=DEGRADED, degraded=[resources], active_faults=[memory-leak]）");
        ProjectStatusSnapshot cpuSpike = snapshotWithDetail(
                "cfm-app", "服务在线但健康检查返回 HTTP 503（status=DEGRADED, degraded=[resources], active_faults=[cpu-spike]）");
        ProjectStatusSnapshot trafficSpike = snapshotWithDetail(
                "cfm-app", "服务在线但健康检查返回 HTTP 503（status=DEGRADED, degraded=[resources], active_faults=[traffic-spike]）");

        String hPool = ProjectDiagnosisTriggerService.computeRootCauseHash(dbPool);
        String hDeadlock = ProjectDiagnosisTriggerService.computeRootCauseHash(dbDeadlock);
        String hSlow = ProjectDiagnosisTriggerService.computeRootCauseHash(dbSlow);
        String hMem = ProjectDiagnosisTriggerService.computeRootCauseHash(memLeak);
        String hCpu = ProjectDiagnosisTriggerService.computeRootCauseHash(cpuSpike);
        String hTraffic = ProjectDiagnosisTriggerService.computeRootCauseHash(trafficSpike);

        assertThat(List.of(hPool, hDeadlock, hSlow, hMem, hCpu, hTraffic)).doesNotHaveDuplicates();

        // 仅耗时毫秒数或时间戳变化时，指纹必须保持稳定以支持持续故障去重
        ProjectStatusSnapshot sameA = snapshotWithDetail(
                "cfm-app", "服务在线但健康检查返回 HTTP 503（status=DEGRADED, degraded=[db], latency=120.5ms at 2026-12-24T01:00:00Z）");
        ProjectStatusSnapshot sameB = snapshotWithDetail(
                "cfm-app", "服务在线但健康检查返回 HTTP 503（status=DEGRADED, degraded=[db], latency=980ms at 2026-12-24T01:01:00Z）");
        assertThat(ProjectDiagnosisTriggerService.computeRootCauseHash(sameA))
                .isEqualTo(ProjectDiagnosisTriggerService.computeRootCauseHash(sameB));
    }

    @Test
    void shouldExtractFlatAndNestedComponentsAndActiveFaultsFrom503Body() {
        TargetProjectService svc = new TargetProjectService(
                null, null, null, null, new ObjectMapper(), null, null, "");

        String flatBody = "{\"status\":\"DEGRADED\",\"fault\":true,\"active_faults\":[\"db-slow\"],"
                + "\"components\":{\"api\":\"UP\",\"db\":\"DEGRADED\"},\"degraded_components\":[\"db\"],\"down_components\":[]}";
        String flatHint = svc.describe503Body(flatBody);
        assertThat(flatHint)
                .isEqualTo("status=DEGRADED, degraded=[db], active_faults=[db-slow]");

        String nestedBody = "{\"status\":\"DOWN\",\"components\":{\"db\":{\"status\":\"DOWN\"},\"redis\":{\"status\":\"DEGRADED\"},\"api\":{\"status\":\"UP\"}}}";
        String nestedHint = svc.describe503Body(nestedBody);
        assertThat(nestedHint)
                .isEqualTo("status=DOWN, down=[db], degraded=[redis]");
    }

    @Test
    void shouldDetectSilentWorkerFailureAndStabilizeRootCauseHash() {
        ObjectMapper mapper = new ObjectMapper();
        String healthy = "{\"status\":\"ok\",\"components\":{\"api\":\"UP\",\"queue\":\"UP\",\"batch\":\"UP\"},"
                + "\"queue\":{\"depth\":0,\"worker_heartbeat_age_seconds\":1,\"consumer\":\"UP\"},"
                + "\"batch\":{\"consecutive_failures\":0,\"last_success_age_seconds\":15}}";
        assertThat(TargetProjectService.evaluateHealthBodyAssertions(healthy, mapper).healthy()).isTrue();

        String staleWorker18 = "{\"status\":\"ok\",\"components\":{\"api\":\"UP\",\"queue\":\"UP\",\"batch\":\"UP\"},"
                + "\"queue\":{\"depth\":2,\"worker_heartbeat_age_seconds\":18,\"consumer\":\"UP\"},"
                + "\"batch\":{\"consecutive_failures\":0,\"last_success_age_seconds\":45}}";
        var r18 = TargetProjectService.evaluateHealthBodyAssertions(staleWorker18, mapper);
        assertThat(r18.healthy()).isFalse();
        assertThat(r18.anomalyTags()).contains("queue:worker_heartbeat_stale");
        assertThat(r18.summary()).contains("worker_heartbeat_age_seconds=18s").contains("queue/batch");

        String staleWorker48 = "{\"status\":\"ok\",\"components\":{\"api\":\"UP\",\"queue\":\"UP\",\"batch\":\"UP\"},"
                + "\"queue\":{\"depth\":5,\"worker_heartbeat_age_seconds\":48,\"consumer\":\"UP\"},"
                + "\"batch\":{\"consecutive_failures\":0,\"last_success_age_seconds\":135}}";
        var r48 = TargetProjectService.evaluateHealthBodyAssertions(staleWorker48, mapper);
        assertThat(r48.healthy()).isFalse();
        assertThat(r48.anomalyTags()).contains("queue:worker_heartbeat_stale", "batch:last_success_stale");

        // 同一 worker 心跳陈旧持续增长时哈希稳定收敛（忽略 age/depth 波动）
        String staleWorker25 = staleWorker18.replace("18", "25").replace("\"depth\":2", "\"depth\":4");
        var r25 = TargetProjectService.evaluateHealthBodyAssertions(staleWorker25, mapper);
        assertThat(ProjectDiagnosisTriggerService.computeRootCauseHash(snapshotWithDetail("cfm-app", r18.summary())))
                .isEqualTo(ProjectDiagnosisTriggerService.computeRootCauseHash(snapshotWithDetail("cfm-app", r25.summary())));

        // 但与 db-pool 不同，绝不吞单
        String dbPoolDetail = "服务在线但健康检查返回 HTTP 503（status=DOWN, down=[db], active_faults=[db-pool]）";
        assertThat(ProjectDiagnosisTriggerService.computeRootCauseHash(snapshotWithDetail("cfm-app", r18.summary())))
                .isNotEqualTo(ProjectDiagnosisTriggerService.computeRootCauseHash(snapshotWithDetail("cfm-app", dbPoolDetail)));

        // queue_depth >= 10 与 batch consecutive_failures > 0 亦触发异常
        String backlog = "{\"status\":\"ok\",\"queue\":{\"depth\":12,\"worker_heartbeat_age_seconds\":1},\"batch\":{\"consecutive_failures\":2}}";
        var rb = TargetProjectService.evaluateHealthBodyAssertions(backlog, mapper);
        assertThat(rb.healthy()).isFalse();
        assertThat(rb.anomalyTags()).contains("queue:backlog", "batch:consecutive_failures");
    }

    @Test
    void shouldProbeOriginLivenessWhenHealthEndpointTimesOut() throws Exception {
        com.sun.net.httpserver.HttpServer srv = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        int port = srv.getAddress().getPort();
        srv.createContext("/", ex -> {
            byte[] b = "ok".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        srv.start();
        try {
            java.net.URI healthUri = java.net.URI.create("http://127.0.0.1:" + port + "/health");
            assertThat(TargetProjectService.isHealthCheckUri(healthUri)).isTrue();
            var live = TargetProjectService.probeOriginLiveness(
                    healthUri, java.net.http.HttpClient.newHttpClient());
            assertThat(live.httpAlive()).isTrue();
            assertThat(live.statusCode()).isEqualTo(200);
        } finally {
            srv.stop(0);
        }
    }

    private static ProjectStatusSnapshot snapshotWithDetail(String nodeId, String detail) {
        ComponentHealthStatus c = new ComponentHealthStatus(
                nodeId, "云端矩阵", "APP", "HTTP", "http://35.201.208.251:8080/health",
                null, false, 150L, detail, List.of(), "ROOT_CAUSE_CANDIDATE", List.of(), null
        );
        return new ProjectStatusSnapshot(
                37L, "cloud-full-matrix", "cloud-full-matrix", "PYTHON", "NONE",
                "DOWN", 0, 1, "2026-12-24T01:30:00Z", List.of(c), List.of(c), List.of()
        );
    }
}
