package com.opspilot.project.remediation;

import com.opspilot.agent.hitl.HitlActionService;
import com.opspilot.agent.hitl.HitlActionService.HitlDecisionResult;
import com.opspilot.agent.toolkit.RemediationToolRegistry;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketAction;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.ApprovalStatus;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.model.Result;
import com.opspilot.controller.RagentMonitorController;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.ProjectStatusSnapshot;
import com.opspilot.project.TargetProjectModels.ProjectUpsertRequest;
import com.opspilot.project.TargetProjectModels.RemediationWebhookConfig;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import com.opspilot.project.TargetProjectService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 工单 04 全链路集成验收测试（真实 MySQL + Redis + 嵌入式远端健康/自愈 Webhook 桩）：
 * 1. 高危自愈工具注册校验（仅允许白名单 Docker 启停与预登记 Webhook，绝无改代码/改盘工具）
 * 2. 远端白名单 Webhook HITL 并发审批仲裁（8 线程竞争仅 1 次胜出）-> 事务外调用 Webhook -> VerifierAgent 复查翻绿闭环 RESOLVED
 * 3. 零信任纵深防越权：跨工单 IDOR 拦截、跨项目 projectId 越权篡改拦截
 * 4. VerifierAgent 复查持续未恢复：最多回退重查 1 次后 CAS 转 MANUAL_REQUIRED
 * 5. 旧 /api/targets/ragent/status 薄代理兼容 ragent-local 档案
 */
@SpringBootTest(properties = {
        "opspilot.mq.consumers.enabled=false",
        "opspilot.patrol.enabled=false",
        "opspilot.verifier.settle-ms=50"
})
class ProjectHitlRemediationAndVerifierIntegrationTest {

    @Autowired
    private TargetProjectService targetProjectService;

    @Autowired
    private TicketStateMachineService ticketService;

    @Autowired
    private HitlActionService hitlActionService;

    @Autowired
    private RemediationToolRegistry remediationToolRegistry;

    @Autowired
    private RagentMonitorController ragentMonitorController;

    @Test
    void shouldCompleteRemoteWebhookHitlConcurrentApprovalVerificationAndBlockCrossProjectTampering() throws Exception {
        // 校验通用外部项目高危工具集：仅含 Docker 白名单启停与预登记自愈 Webhook，绝不含代码写盘工具
        List<ToolDefinition> projHighRisk = remediationToolRegistry.projectHighRiskTools();
        assertThat(projHighRisk).extracting(ToolDefinition::name)
                .containsExactlyInAnyOrder(
                        RemediationToolRegistry.TOOL_PROJECT_CONTAINER_ACTION,
                        RemediationToolRegistry.TOOL_PROJECT_REMEDIATION_WEBHOOK
                );
        assertThat(projHighRisk).allMatch(ToolDefinition::highRisk);

        // 校验旧 Ragent 兼容薄代理指向 ragent-local 档案
        Result<ProjectStatusSnapshot> legacyRagentStatus = ragentMonitorController.status();
        assertThat(legacyRagentStatus.code()).isEqualTo(0);
        assertThat(legacyRagentStatus.data().projectKey()).isEqualTo("ragent-local");

        // 启动本地受控 HTTP 测试桩：/health 初始 503，/ops/recover 被调用后翻绿 200；/always-down 始终 503
        AtomicBoolean remoteRecovered = new AtomicBoolean(false);
        AtomicInteger webhookCallCount = new AtomicInteger(0);
        HttpServer stubServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubServer.createContext("/health", exchange -> {
            int code = remoteRecovered.get() ? 200 : 503;
            byte[] body = (remoteRecovered.get() ? "{\"status\":\"UP\"}" : "{\"status\":\"DOWN\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        stubServer.createContext("/ops/recover", exchange -> {
            webhookCallCount.incrementAndGet();
            remoteRecovered.set(true);
            byte[] body = "{\"ok\":true,\"recovered\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        stubServer.createContext("/always-down", exchange -> {
            byte[] body = "{\"status\":\"DOWN\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        stubServer.createContext("/ops/noop", exchange -> {
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        stubServer.start();

        int port = stubServer.getAddress().getPort();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        ProjectProfileDto projectA = null;
        ProjectProfileDto projectB = null;
        List<Long> createdTickets = new ArrayList<>();

        try {
            projectA = targetProjectService.createProject(new ProjectUpsertRequest(
                    "it-hitl-a-" + suffix, "远端自愈项目A", "JAVA_SPRING", "NONE",
                    null, null, "main", "com.example.a",
                    List.of(new TopologyNode("svc-a", "远端订单服务", "APP", "HTTP",
                            "http://127.0.0.1:" + port + "/health", null, false, List.of(), "")),
                    List.of(), null, false, 60,
                    List.of(new RemediationWebhookConfig("wh-recover", "远端自愈恢复", "svc-a",
                            "http://127.0.0.1:" + port + "/ops/recover", "POST", "{\"action\":\"recover\"}", null)),
                    true
            ));

            projectB = targetProjectService.createProject(new ProjectUpsertRequest(
                    "it-hitl-b-" + suffix, "持续异常项目B", "JAVA_SPRING", "NONE",
                    null, null, "main", "com.example.b",
                    List.of(new TopologyNode("svc-b", "持续故障服务", "APP", "HTTP",
                            "http://127.0.0.1:" + port + "/always-down", "proj-b-app", false, List.of(), "")),
                    List.of(), null, false, 60,
                    List.of(new RemediationWebhookConfig("wh-noop", "无效自愈", "svc-b",
                            "http://127.0.0.1:" + port + "/ops/noop", "POST", "{}", null)),
                    true
            ));

            // ==================== 1. 远端白名单 Webhook HITL 并发审批仲裁 + VerifierAgent 翻绿闭环 ====================
            CreateTicketResult created1 = ticketService.createOrConvergeTicket(
                    projectA.displayName(), "it:hitl:webhook:" + suffix,
                    FaultDomain.APP, Severity.P1, "{\"summary\":\"远端订单服务 503\"}", projectA.id());
            Long ticket1Id = created1.ticket().getId();
            createdTickets.add(ticket1Id);

            ticketService.transition(ticket1Id, TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                    TransitionPatch.investigating("it-node"));
            String webhookParams = "{\"projectId\":" + projectA.id() + ",\"webhookId\":\"wh-recover\"}";
            OpsTicketAction action1 = hitlActionService.createPendingAction(
                    ticket1Id, RemediationToolRegistry.TOOL_PROJECT_REMEDIATION_WEBHOOK,
                    webhookParams, "HIGH", Duration.ofMinutes(15));
            ticketService.transition(ticket1Id, TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                    TransitionPatch.pendingApproval(FaultDomain.APP, "锁定远端服务异常，建议触发白名单自愈", "[]", "等待审批"));

            // 1a. 跨工单 IDOR 越权拦截验证（拿错误的 ticketId 提交审批）
            Long wrongTicketId = ticket1Id + 99999L;
            assertThatThrownBy(() -> hitlActionService.decide(
                    wrongTicketId, action1.getId(), "APPROVE", "attacker", "idor"))
                    .isInstanceOf(BizException.class)
                    .extracting(e -> ((BizException) e).getErrorCode())
                    .isEqualTo(ErrorCode.HITL_ACTION_CONFLICT);

            // 1b. 8 线程并发提交 APPROVE -> 仅 1 次成功，Webhook 仅调用 1 次，VerifierAgent 复查翻绿闭环 RESOLVED
            int threads = 8;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<HitlDecisionResult>> futures = new ArrayList<>();
            AtomicInteger conflicts = new AtomicInteger(0);
            for (int i = 0; i < threads; i++) {
                final String op = "sre-" + i;
                futures.add(pool.submit(() -> {
                    startGate.await();
                    try {
                        return hitlActionService.decide(ticket1Id, action1.getId(), "APPROVE", op, "并发审批");
                    } catch (BizException ex) {
                        if (ex.getErrorCode() == ErrorCode.HITL_ACTION_CONFLICT) {
                            conflicts.incrementAndGet();
                            return null;
                        }
                        throw ex;
                    }
                }));
            }
            startGate.countDown();
            List<HitlDecisionResult> winners = new ArrayList<>();
            for (Future<HitlDecisionResult> f : futures) {
                HitlDecisionResult r = f.get();
                if (r != null) winners.add(r);
            }
            pool.shutdownNow();

            assertThat(winners).hasSize(1);
            assertThat(conflicts.get()).isEqualTo(threads - 1);
            assertThat(webhookCallCount.get()).isEqualTo(1);
            assertThat(winners.get(0).actionStatus()).isEqualTo(ApprovalStatus.EXECUTED.name());
            assertThat(winners.get(0).ticketStatus()).isEqualTo(TicketStatus.RESOLVED.name());
            assertThat(winners.get(0).verification()).isNotNull();
            assertThat(winners.get(0).verification().passed()).isTrue();

            OpsTicket finalTicket1 = ticketService.getById(ticket1Id);
            assertThat(finalTicket1.getStatus()).isEqualTo(TicketStatus.RESOLVED.name());
            assertThat(finalTicket1.getActiveFingerprint()).isNull();

            // ==================== 2. 跨项目越权篡改拦截（项目 A 工单企图操作项目 B 的容器） ====================
            CreateTicketResult created2 = ticketService.createOrConvergeTicket(
                    projectA.displayName(), "it:hitl:cross-project:" + suffix,
                    FaultDomain.APP, Severity.P1, "{\"summary\":\"跨项目越权测试\"}", projectA.id());
            Long ticket2Id = created2.ticket().getId();
            createdTickets.add(ticket2Id);

            ticketService.transition(ticket2Id, TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                    TransitionPatch.investigating("it-node"));
            String tamperedCrossProjectParams = "{\"projectId\":" + projectB.id()
                    + ",\"containerName\":\"proj-b-app\",\"action\":\"START\"}";
            OpsTicketAction action2 = hitlActionService.createPendingAction(
                    ticket2Id, RemediationToolRegistry.TOOL_PROJECT_CONTAINER_ACTION,
                    tamperedCrossProjectParams, "HIGH", Duration.ofMinutes(15));
            ticketService.transition(ticket2Id, TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                    TransitionPatch.pendingApproval(FaultDomain.APP, "跨项目越权测试提案", "[]", "等待审批"));

            HitlDecisionResult blocked = hitlActionService.decide(
                    ticket2Id, action2.getId(), "APPROVE", "sre-audit", "检验跨项目拦截");
            assertThat(blocked.actionStatus()).isEqualTo(ApprovalStatus.FAILED.name());
            assertThat(blocked.ticketStatus()).isEqualTo(TicketStatus.EXEC_FAILED.name());
            assertThat(blocked.executeResult()).contains("跨项目越权拦截");

            // ==================== 3. VerifierAgent 复查持续未恢复：最多回退重查 1 次 -> MANUAL_REQUIRED ====================
            CreateTicketResult created3 = ticketService.createOrConvergeTicket(
                    projectB.displayName(), "it:hitl:manual-fallback:" + suffix,
                    FaultDomain.APP, Severity.P1, "{\"summary\":\"持续不可达服务\"}", projectB.id());
            Long ticket3Id = created3.ticket().getId();
            createdTickets.add(ticket3Id);

            ticketService.transition(ticket3Id, TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                    TransitionPatch.investigating("it-node"));
            String noopParams = "{\"projectId\":" + projectB.id() + ",\"webhookId\":\"wh-noop\"}";
            OpsTicketAction action3a = hitlActionService.createPendingAction(
                    ticket3Id, RemediationToolRegistry.TOOL_PROJECT_REMEDIATION_WEBHOOK,
                    noopParams, "HIGH", Duration.ofMinutes(15));
            ticketService.transition(ticket3Id, TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                    TransitionPatch.pendingApproval(FaultDomain.APP, "第1次修复提案", "[]", "等待审批"));

            // 第 1 次验证失败 -> 回退 INVESTIGATING（reinvestigateCount = 1）
            HitlDecisionResult firstVerify = hitlActionService.decide(
                    ticket3Id, action3a.getId(), "APPROVE", "sre-1", "第1次尝试");
            assertThat(firstVerify.verification()).isNotNull();
            assertThat(firstVerify.verification().passed()).isFalse();
            assertThat(firstVerify.verification().reinvestigateTriggered()).isTrue();
            assertThat(firstVerify.ticketStatus()).isEqualTo(TicketStatus.INVESTIGATING.name());

            // 第 2 次再次尝试仍未恢复 -> 命中重查上限转 MANUAL_REQUIRED 终态并释放指纹
            OpsTicketAction action3b = hitlActionService.createPendingAction(
                    ticket3Id, RemediationToolRegistry.TOOL_PROJECT_REMEDIATION_WEBHOOK,
                    noopParams, "HIGH", Duration.ofMinutes(15));
            ticketService.transition(ticket3Id, TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                    TransitionPatch.pendingApproval(FaultDomain.APP, "第2次修复提案", "[]", "等待审批"));

            HitlDecisionResult secondVerify = hitlActionService.decide(
                    ticket3Id, action3b.getId(), "APPROVE", "sre-1", "第2次尝试");
            assertThat(secondVerify.verification()).isNotNull();
            assertThat(secondVerify.verification().passed()).isFalse();
            assertThat(secondVerify.verification().reinvestigateTriggered()).isFalse();
            assertThat(secondVerify.ticketStatus()).isEqualTo(TicketStatus.MANUAL_REQUIRED.name());

            OpsTicket finalTicket3 = ticketService.getById(ticket3Id);
            assertThat(finalTicket3.getStatus()).isEqualTo(TicketStatus.MANUAL_REQUIRED.name());
            assertThat(finalTicket3.getActiveFingerprint()).isNull();
        } finally {
            stubServer.stop(0);
            for (Long tid : createdTickets) {
                try {
                    OpsTicket t = ticketService.getById(tid);
                    TicketStatus st = TicketStatus.valueOf(t.getStatus());
                    if (!st.isTerminal()) {
                        ticketService.transition(tid, st, TicketStatus.FAILED,
                                TransitionPatch.terminal("测试结束清理", "cleanup"));
                    }
                } catch (Exception ignored) {
                    // ignore
                }
            }
            if (projectA != null) targetProjectService.deleteProject(projectA.id());
            if (projectB != null) targetProjectService.deleteProject(projectB.id());
        }
    }
}
