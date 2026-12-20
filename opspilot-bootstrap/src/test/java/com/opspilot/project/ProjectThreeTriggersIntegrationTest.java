package com.opspilot.project;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.model.RcaVerdict;
import com.opspilot.common.model.Result;
import com.opspilot.controller.AlertController;
import com.opspilot.controller.AlertController.AlertIngestRequest;
import com.opspilot.controller.TargetProjectController;
import com.opspilot.controller.TargetProjectController.ProjectDiagnoseRequest;
import com.opspilot.project.ProjectDiagnosisTriggerService.ProjectDiagnoseResult;
import com.opspilot.project.ProjectPatrolScheduler.PatrolOutcome;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.ProjectUpsertRequest;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工单 03 全链路集成验收测试（真实 MySQL + Redis）：
 * 1. 入口一：POST /api/projects/{id}/diagnose 一键深度诊断 -> 建单绑定 target_project_id -> 经编排器产出并持久化结构化 RcaVerdict
 * 2. 入口二：POST /api/alerts/ingest 携带 projectKey -> 建单自动绑定 target_project_id
 * 3. 入口三：ProjectPatrolScheduler 后台定时巡检 -> 异常生成确定性指纹 patrol:{projectKey}:{rootCauseHash} 收敛防刷屏（持续故障只建 1 单）
 */
@SpringBootTest(properties = {
        "opspilot.mq.consumers.enabled=false",
        "opspilot.patrol.enabled=false",
        "opspilot.llm.api-key="
})
class ProjectThreeTriggersIntegrationTest {

    @Autowired
    private TargetProjectService targetProjectService;

    @Autowired
    private TargetProjectController targetProjectController;

    @Autowired
    private AlertController alertController;

    @Autowired
    private ProjectPatrolScheduler patrolScheduler;

    @Autowired
    private TicketStateMachineService ticketService;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("${opspilot.security.webhook.secret:dev-only-webhook-secret}")
    private String webhookSecret;

    @Test
    void shouldSupportAllThreeTriggersPatrolDeduplicationAndStructuredVerdictPersistence() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String projectKey = "it-t3-" + suffix;

        // 构造一个带不可达上游节点与连带受影响节点的临时测试项目（开启定时巡检）
        ProjectProfileDto project = targetProjectService.createProject(new ProjectUpsertRequest(
                projectKey,
                "工单03集成测试项目-" + suffix,
                "JAVA_SPRING",
                "NONE",
                null,
                null,
                "main",
                "com.example.it",
                List.of(
                        new TopologyNode("api-app", "订单主服务", "APP", "HTTP", "http://127.0.0.1:59981/health",
                                null, true, List.of("mysql-db"), "启动订单主服务"),
                        new TopologyNode("mysql-db", "订单数据库", "DB", "TCP", "127.0.0.1:59982",
                                null, true, List.of(), "docker start order-mysql")
                ),
                List.of(),
                null,
                true,
                30,
                List.of(),
                true
        ));

        Long webhookTicketId = null;
        Long patrolTicketId = null;

        try {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(
                            "it-oncall-sre",
                            "N/A",
                            List.of(new SimpleGrantedAuthority("ROLE_ONCALL_SRE"))
                    )
            );
            // ==================== 1. 入口一：手动一键深度诊断（同步执行 + 无密钥优雅降级产出 RcaVerdict） ====================
            Result<ProjectDiagnoseResult> diagResp = targetProjectController.diagnose(
                    project.id(),
                    new ProjectDiagnoseRequest(Severity.P1, "工单03手动深度锁定验收", true, true)
            );
            assertThat(diagResp.code()).isEqualTo(0);
            ProjectDiagnoseResult diag = diagResp.data();
            assertThat(diag.targetProjectId()).isEqualTo(project.id());
            assertThat(diag.projectKey()).isEqualTo(projectKey);
            assertThat(diag.status()).isEqualTo(TicketStatus.DEGRADED_DONE.name());
            assertThat(diag.diagnosisMode()).isEqualTo("RULE_DEGRADED");
            assertThat(diag.rcaVerdict()).isNotNull();
            assertThat(diag.rcaVerdict().lockLevel()).isEqualTo(RcaVerdict.LEVEL_INFRA_CONTAINER);
            assertThat(diag.rcaVerdict().primaryRootCause().target()).contains("订单数据库");
            assertThat(diag.rcaVerdict().primaryRootCause().evidenceIds()).contains("EV-1");
            assertThat(diag.rcaVerdict().cascadingImpacts()).anyMatch(s -> s.contains("订单主服务"));

            // 回查 MySQL 确认 target_project_id 与 rca_verdict_json 完整落库
            OpsTicket dbDiagTicket = ticketService.getById(diag.ticketId());
            assertThat(dbDiagTicket.getTargetProjectId()).isEqualTo(project.id());
            assertThat(dbDiagTicket.getRcaVerdictJson()).isNotBlank();
            RcaVerdict persistedVerdict = objectMapper.readValue(dbDiagTicket.getRcaVerdictJson(), RcaVerdict.class);
            assertThat(persistedVerdict.lockLevel()).isEqualTo(RcaVerdict.LEVEL_INFRA_CONTAINER);

            // ==================== 2. 入口二：标准告警 Webhook 携带 projectKey ====================
            String webhookFp = "webhook:" + projectKey + ":" + suffix;
            AlertIngestRequest webhookPayload = new AlertIngestRequest(
                    project.displayName(),
                    webhookFp,
                    FaultDomain.APP,
                    Severity.P1,
                    Map.of("summary", "Prometheus 告警：订单接口 500 飙升"),
                    false,
                    projectKey
            );
            byte[] rawBody = objectMapper.writeValueAsBytes(webhookPayload);
            String signature = hmacSha256Hex(webhookSecret, rawBody);
            Result<Map<String, Object>> ingestResp = alertController.ingest(signature, rawBody, null);
            assertThat(ingestResp.code()).isEqualTo(0);
            assertThat(ingestResp.data().get("projectKey")).isEqualTo(projectKey);
            assertThat(((Number) ingestResp.data().get("targetProjectId")).longValue()).isEqualTo(project.id());
            webhookTicketId = ((Number) ingestResp.data().get("ticketId")).longValue();

            OpsTicket dbWebhookTicket = ticketService.getById(webhookTicketId);
            assertThat(dbWebhookTicket.getTargetProjectId()).isEqualTo(project.id());
            assertThat(dbWebhookTicket.getAlertPayload()).contains("ALERT_WEBHOOK");

            // ==================== 3. 入口三：后台定时巡检同指纹防刷屏收敛 ====================
            patrolScheduler.resetPatrolClock(project.id());
            PatrolOutcome firstPatrol = patrolScheduler.patrolSingleProject(project.id(), false);
            assertThat(firstPatrol.triggered()).isTrue();
            assertThat(firstPatrol.deduplicated()).isFalse();
            assertThat(firstPatrol.alertCount()).isEqualTo(1);
            assertThat(firstPatrol.ticketId()).isNotNull();
            patrolTicketId = firstPatrol.ticketId();

            OpsTicket dbPatrolTicket = ticketService.getById(patrolTicketId);
            assertThat(dbPatrolTicket.getTargetProjectId()).isEqualTo(project.id());
            assertThat(dbPatrolTicket.getAlertFingerprint()).startsWith("patrol:" + projectKey + ":");

            // 故障持续期间第 2 次巡检必须命中同指纹收敛：同一 ticketId、deduplicated=true、alertCount=2
            PatrolOutcome secondPatrol = patrolScheduler.patrolSingleProject(project.id(), false);
            assertThat(secondPatrol.triggered()).isTrue();
            assertThat(secondPatrol.deduplicated()).isTrue();
            assertThat(secondPatrol.ticketId()).isEqualTo(patrolTicketId);
            assertThat(secondPatrol.alertCount()).isEqualTo(2);

            // 再次确认关闭 patrolEnabled 后自动跳过
            targetProjectService.updateProject(project.id(), new ProjectUpsertRequest(
                    projectKey, project.displayName(), project.projectType(), project.sourceMode(),
                    null, null, "main", project.basePackage(), project.topology(), List.of(),
                    null, false, 30, List.of(), true
            ));
            PatrolOutcome disabledPatrol = patrolScheduler.patrolSingleProject(project.id(), false);
            assertThat(disabledPatrol.triggered()).isFalse();
            assertThat(disabledPatrol.overallStatus()).isEqualTo("SKIPPED_DISABLED");
        } finally {
            SecurityContextHolder.clearContext();
            // 释放测试建出的活跃工单指纹并清理测试项目
            closeActiveTicketQuietly(webhookTicketId);
            closeActiveTicketQuietly(patrolTicketId);
            targetProjectService.deleteProject(project.id());
        }
    }

    private static String hmacSha256Hex(String secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception ex) {
            throw new IllegalStateException("计算 Webhook HMAC 签名失败", ex);
        }
    }

    private void closeActiveTicketQuietly(Long ticketId) {
        if (ticketId == null) return;
        try {
            OpsTicket t = ticketService.getById(ticketId);
            TicketStatus st = TicketStatus.valueOf(t.getStatus());
            if (!st.isTerminal()) {
                ticketService.transition(ticketId, st, TicketStatus.FAILED,
                        TransitionPatch.terminal("测试结束清理", "cleanup"));
            }
        } catch (Exception ignored) {
            // ignore cleanup errors
        }
    }
}
