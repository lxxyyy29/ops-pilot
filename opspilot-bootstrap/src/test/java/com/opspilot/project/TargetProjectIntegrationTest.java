package com.opspilot.project;

import com.opspilot.project.TargetProjectModels.LogSourceConfig;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.ProjectStatusSnapshot;
import com.opspilot.project.TargetProjectModels.ProjectUpsertRequest;
import com.opspilot.project.TargetProjectModels.RemediationWebhookConfig;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工单 01 真实 MySQL 集成验收测试：
 * 验证预置 ragent-local 档案、通用项目档案 CRUD 及并发拓扑探活与依赖归约闭环
 */
@SpringBootTest(properties = "opspilot.mq.consumers.enabled=false")
class TargetProjectIntegrationTest {

    @Autowired
    private TargetProjectService targetProjectService;

    @Test
    void shouldSeedDefaultRagentAndSupportFullCrudAndTopologyStatus() {
        List<ProjectProfileDto> initial = targetProjectService.listProjects();
        assertThat(initial).anyMatch(p -> "ragent-local".equals(p.projectKey()));

        String uniqueKey = "it-proj-" + UUID.randomUUID().toString().substring(0, 8);
        ProjectUpsertRequest createReq = new ProjectUpsertRequest(
                uniqueKey,
                "集成测试项目",
                "JAVA_SPRING",
                "REMOTE_GIT",
                null,
                "https://github.com/example/demo.git",
                "main",
                "com.example.demo",
                List.of(
                        new TopologyNode("web", "Web 主服务", "APP", "HTTP", "http://127.0.0.1:59991/health",
                                null, true, List.of("db"), "启动 Web"),
                        new TopologyNode("db", "依赖数据库", "DB", "TCP", "127.0.0.1:59992",
                                "it-demo-db", true, List.of(), "docker start it-demo-db")
                ),
                List.of(
                        new LogSourceConfig("remote-log", "远端日志", "REMOTE_HTTP_TAIL",
                                "http://127.0.0.1:59991/internal/logs", "DEMO_LOG_TOKEN")
                ),
                null,
                true,
                45,
                List.of(
                        new RemediationWebhookConfig("wh-1", "触发降级", "web",
                                "http://127.0.0.1:59991/internal/degrade", "POST", "{}", "DEMO_HOOK_TOKEN")
                ),
                true
        );

        ProjectProfileDto created = targetProjectService.createProject(createReq);
        try {
            assertThat(created.id()).isNotNull();
            assertThat(created.projectKey()).isEqualTo(uniqueKey);
            assertThat(created.patrolEnabled()).isTrue();
            assertThat(created.patrolIntervalSec()).isEqualTo(45);
            assertThat(created.remediationWebhooks()).hasSize(1);

            ProjectStatusSnapshot snap = targetProjectService.inspectProjectStatus(created.id());
            assertThat(snap.totalCount()).isEqualTo(2);
            assertThat(snap.rootCauseCandidates()).extracting(TargetProjectModels.ComponentHealthStatus::id)
                    .containsExactly("db");
            assertThat(snap.cascadingNodes()).extracting(TargetProjectModels.ComponentHealthStatus::id)
                    .containsExactly("web");
            assertThat(snap.cascadingNodes().get(0).blockedBy()).containsExactly("依赖数据库");
        } finally {
            targetProjectService.deleteProject(created.id());
        }
    }
}
