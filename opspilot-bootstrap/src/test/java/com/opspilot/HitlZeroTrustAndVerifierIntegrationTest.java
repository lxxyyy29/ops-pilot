package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.hitl.HitlActionService;
import com.opspilot.agent.hitl.HitlActionService.HitlDecisionResult;
import com.opspilot.agent.hitl.VerifierAgent;
import com.opspilot.agent.hitl.VerifierAgent.VerificationOutcome;
import com.opspilot.agent.llm.LlmClient;
import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.agent.llm.LlmClient.ToolCallRequest;
import com.opspilot.agent.orchestrator.InvestigationOrchestrator;
import com.opspilot.agent.watchdog.ZombieTicketWatchdog;
import com.opspilot.agent.watchdog.ZombieTicketWatchdog.SweepReport;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketAction;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.TargetRemediationPort.RemediationResult;
import com.opspilot.security.JwtTokenService;
import com.opspilot.simulator.FaultSimulator;
import com.opspilot.sse.SseTicketEventPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 3 第二关真库全维度验收（真 Docker MySQL 8.0 + 真故障靶场 + MockMvc HTTP）：
 * 1. HITL 挂起 -> 前端篡改参数攻击被零信任忽略 -> 服务端固化参数执行修复 -> VerifierAgent 自动回归验证 -> RESOLVED
 * 2. 20 线程并发竞争同一 actionId（7 批准 + 7 驳回 + 6 超时关单），仅 1 次成功且双表状态 100% 一致
 * 3. IDOR 跨工单审批越权拦截 + 过期审批单拦截 + 纵深白名单拦截（禁止删 opspilot:* 键）
 * 4. VerifierAgent 失败受限重查（最多 1 次，超限转 MANUAL_REQUIRED）+ ZombieTicketWatchdog 僵尸与过期兜底巡检
 */
@SpringBootTest(properties = {
        "opspilot.mq.consumers.enabled=false",
        "opspilot.verifier.settle-ms=100"
})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class HitlZeroTrustAndVerifierIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TicketStateMachineService ticketService;

    @Autowired
    private InvestigationOrchestrator orchestrator;

    @Autowired
    private HitlActionService hitlActionService;

    @Autowired
    private VerifierAgent verifierAgent;

    @Autowired
    private ZombieTicketWatchdog watchdog;

    @Autowired
    private FaultSimulator faultSimulator;

    @Autowired
    private SseTicketEventPublisher ssePublisher;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    @Qualifier("opspilotJdbcTemplate")
    private JdbcTemplate opspilotJdbcTemplate;

    @MockBean
    private LlmClient llmClient;

    private final List<Long> createdTicketIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        faultSimulator.recoverDbFault();
        faultSimulator.recoverAppFault();
        faultSimulator.clearErrorLogs();
        for (Long ticketId : createdTicketIds) {
            opspilotJdbcTemplate.update("DELETE FROM ops_audit_log WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket_action WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket_event WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket WHERE id = ?", ticketId);
        }
        createdTicketIds.clear();
    }

    @Test
    void shouldSuspendAtHitlIgnoreTamperedRequestExecuteFrozenParamsAndVerifyResolved() throws Exception {
        // 1. 点燃真实 APP 故障（NPE + 塞满线程池）
        faultSimulator.triggerAppFault(true);

        String fp = "p3-hitl-e2e-" + UUID.randomUUID().toString().substring(0, 8);
        OpsTicket ticket = ticketService.createOrConvergeTicket(
                "order-service", fp, FaultDomain.APP, Severity.P0,
                "{\"alertName\":\"OrderNpeAndPoolFull\",\"summary\":\"订单接口报错且线程池积压\"}"
        ).ticket();
        createdTicketIds.add(ticket.getId());

        // 2. LLM 第 1 轮取证，第 2 轮尝试直接调用高危工具 toggleDegradeSwitch -> 被切面 B 第 5 层 HITL 拦截挂起
        when(llmClient.chat(anyList(), anyList()))
                .thenReturn(new LlmResponse(
                        "先拉取错误日志确认异常。",
                        List.of(new ToolCallRequest("tc_1", "tailAppErrorLogs", "{\"limit\":5}")),
                        120, 30, 20
                ))
                .thenReturn(new LlmResponse(
                        "已定位 NPE 与队列积压 [EV-1]，申请开启降级开关。",
                        List.of(new ToolCallRequest("tc_2", "toggleDegradeSwitch",
                                "{\"endpoint\":\"/api/simulator/order\",\"enabled\":true}")),
                        180, 40, 20
                ));

        OpsTicket suspended = orchestrator.investigateSync(ticket.getId());
        assertThat(suspended.getStatus()).isEqualTo("PENDING_APPROVAL");
        // 待审批期间必须保留 active_fingerprint，防止告警风暴重复建单
        assertThat(suspended.getActiveFingerprint()).isEqualTo(fp);

        String viewerToken = jwtTokenService.issueToken("viewer-1", "VIEWER");
        String sreToken = jwtTokenService.issueToken("sre-alice", "ONCALL_SRE");

        // 查询固化审批单接口 GET /api/tickets/{id}/actions（VIEWER 只读可查）
        MvcResult actionsResp = mockMvc.perform(get("/api/tickets/{id}/actions", ticket.getId())
                        .header("Authorization", "Bearer " + viewerToken))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode actionsData = objectMapper.readTree(actionsResp.getResponse().getContentAsString()).path("data");
        assertThat(actionsData.isArray()).isTrue();
        assertThat(actionsData.size()).isEqualTo(1);
        // 雪花 actionId 超出 JS 安全整数范围，必须序列化为字符串；这里同时兼容数字/字符串两种表示
        long actionId = Long.parseLong(actionsData.get(0).path("id").asText());
        assertThat(actionsData.get(0).path("approvalStatus").asText()).isEqualTo("WAITING");
        assertThat(actionsData.get(0).path("toolName").asText()).isEqualTo("toggleDegradeSwitch");

        // 3. 模拟前端恶意篡改参数攻击：试图在审批请求体里把工具篡改成 deleteOrExpireKey 删除控制面键！
        String tamperedBody = objectMapper.writeValueAsString(Map.of(
                "decision", "APPROVE",
                "reason", "批准降级",
                "toolName", "deleteOrExpireKey",
                "toolParams", Map.of("key", "opspilot:alert:active:hacked")
        ));

        // 3.1 伪造 X-Operator 但不带 JWT：必须 401 拦截
        mockMvc.perform(post("/api/tickets/{id}/actions/{actionId}/decision", ticket.getId(), actionId)
                        .header("X-Operator", "sre-admin-spoof")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tamperedBody))
                .andExpect(status().isUnauthorized());

        // 3.2 已登录但角色为只读 VIEWER：必须 403 拦截
        mockMvc.perform(post("/api/tickets/{id}/actions/{actionId}/decision", ticket.getId(), actionId)
                        .header("Authorization", "Bearer " + viewerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tamperedBody))
                .andExpect(status().isForbidden());

        // 3.3 ONCALL_SRE 合法登录态发起审批：审批人身份取自 JWT（sre-alice），请求体篡改字段全部忽略
        MvcResult decisionResp = mockMvc.perform(post("/api/tickets/{id}/actions/{actionId}/decision", ticket.getId(), actionId)
                        .header("Authorization", "Bearer " + sreToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(tamperedBody))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode decisionData = objectMapper.readTree(decisionResp.getResponse().getContentAsString()).path("data");
        // 零信任校验：真正执行的仍然是服务端固化的 toggleDegradeSwitch，篡改参数被完全忽略！
        assertThat(decisionData.path("toolName").asText()).isEqualTo("toggleDegradeSwitch");
        assertThat(decisionData.path("actionStatus").asText()).isEqualTo("EXECUTED");
        assertThat(decisionData.path("ticketStatus").asText()).isEqualTo("RESOLVED");
        assertThat(decisionData.path("verification").path("passed").asBoolean()).isTrue();

        // 校验靶场订单接口已自动降级恢复、工单落终态且 active_fingerprint 已释放
        Map<String, Object> orderResp = faultSimulator.simulateOrderEndpoint("SIM-VERIFY-01");
        assertThat(orderResp.get("status")).isEqualTo("DEGRADED_OK");

        OpsTicket finalTicket = ticketService.getById(ticket.getId());
        assertThat(finalTicket.getStatus()).isEqualTo("RESOLVED");
        assertThat(finalTicket.getActiveFingerprint()).isNull();

        List<OpsTicketEvent> events = ssePublisher.replayEventsAfter(ticket.getId(), 0L);
        assertThat(events).extracting(OpsTicketEvent::getEventType)
                .contains("hitl_card", "verify_result", "done");
    }

    @Test
    void shouldAllowOnlyOneWinnerUnder20ConcurrentApproveRejectTimeoutRaces() throws Exception {
        String fp = "p3-hitl-race-" + UUID.randomUUID().toString().substring(0, 8);
        OpsTicket ticket = ticketService.createOrConvergeTicket(
                "order-service", fp, FaultDomain.APP, Severity.P0, "{\"alert\":\"race\"}"
        ).ticket();
        createdTicketIds.add(ticket.getId());

        ticketService.transition(ticket.getId(), TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("node-race"));
        OpsTicketAction action = hitlActionService.createPendingAction(
                ticket.getId(),
                "toggleDegradeSwitch",
                "{\"endpoint\":\"/api/simulator/order\",\"enabled\":true}",
                "HIGH",
                Duration.ofMinutes(15)
        );
        ticketService.transition(ticket.getId(), TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                TransitionPatch.pendingApproval(FaultDomain.APP, "等待审批", "[]", "挂起"));

        int totalThreads = 20;
        CountDownLatch ready = new CountDownLatch(totalThreads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
        AtomicInteger winCount = new AtomicInteger(0);
        AtomicReference<String> winnerType = new AtomicReference<>();

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < totalThreads; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    go.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (idx < 7) {
                    // 7 个线程并发批准
                    try {
                        hitlActionService.decide(ticket.getId(), action.getId(), "APPROVE", "sre-" + idx, "ok");
                        winCount.incrementAndGet();
                        winnerType.set("APPROVE");
                    } catch (BizException ignored) {
                        // 预期内并发冲突失败
                    }
                } else if (idx < 14) {
                    // 7 个线程并发驳回
                    try {
                        hitlActionService.decide(ticket.getId(), action.getId(), "REJECT", "sre-" + idx, "no");
                        winCount.incrementAndGet();
                        winnerType.set("REJECT");
                    } catch (BizException ignored) {
                        // 预期内并发冲突失败
                    }
                } else {
                    // 6 个线程并发触发 RocketMQ 超时关单
                    boolean closed = hitlActionService.handleApprovalTimeout(action.getId(), ticket.getId());
                    if (closed) {
                        winCount.incrementAndGet();
                        winnerType.set("TIMEOUT");
                    }
                }
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        // 严格验证：20 线程同时竞争批准/驳回/超时，绝对只有 1 个胜出！
        assertThat(winCount.get()).isEqualTo(1);

        OpsTicketAction finalAction = hitlActionService.getActionById(action.getId());
        OpsTicket finalTicket = ticketService.getById(ticket.getId());
        // 无论谁胜出，双表状态必须 100% 对齐且终态释放 active_fingerprint
        assertThat(finalTicket.getActiveFingerprint()).isNull();
        switch (winnerType.get()) {
            case "APPROVE" -> {
                assertThat(finalAction.getApprovalStatus()).isEqualTo("EXECUTED");
                assertThat(finalTicket.getStatus()).isEqualTo("RESOLVED");
            }
            case "REJECT" -> {
                assertThat(finalAction.getApprovalStatus()).isEqualTo("REJECTED");
                assertThat(finalTicket.getStatus()).isEqualTo("REJECTED");
            }
            case "TIMEOUT" -> {
                assertThat(finalAction.getApprovalStatus()).isEqualTo("EXPIRED");
                assertThat(finalTicket.getStatus()).isEqualTo("TIMEOUT_CLOSED");
            }
            default -> throw new AssertionError("Unexpected winner: " + winnerType.get());
        }
    }

    @Test
    void shouldBlockIdorExpiredActionAndDeepWhitelistViolation() {
        String runTag = UUID.randomUUID().toString().substring(0, 8);
        OpsTicket ticketA = ticketService.createOrConvergeTicket(
                "order-service", "p3-idor-a-" + runTag, FaultDomain.REDIS, Severity.P1, "{}"
        ).ticket();
        OpsTicket ticketB = ticketService.createOrConvergeTicket(
                "order-service", "p3-idor-b-" + runTag, FaultDomain.REDIS, Severity.P1, "{}"
        ).ticket();
        createdTicketIds.add(ticketA.getId());
        createdTicketIds.add(ticketB.getId());

        ticketService.transition(ticketA.getId(), TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("node-1"));
        // 故意固化一个非法删除控制面键 opspilot:* 的高危动作，验证审批放行后纵深白名单仍能二次拦死！
        OpsTicketAction actionA = hitlActionService.createPendingAction(
                ticketA.getId(),
                "deleteOrExpireKey",
                "{\"key\":\"opspilot:alert:active:protected\"}",
                "CRITICAL",
                Duration.ofMinutes(15)
        );
        ticketService.transition(ticketA.getId(), TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                TransitionPatch.pendingApproval(FaultDomain.REDIS, "待审批", "[]", "挂起"));

        // 1. IDOR 越权攻击：拿 ticketB 的 ID 去审批属于 ticketA 的 actionA -> 必须 100% 拦截！
        assertThatThrownBy(() -> hitlActionService.decide(
                ticketB.getId(), actionA.getId(), "APPROVE", "attacker", "idor"))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.HITL_ACTION_CONFLICT);
        assertThat(hitlActionService.getActionById(actionA.getId()).getApprovalStatus()).isEqualTo("WAITING");

        // 2. 纵深白名单校验：合法审批后尝试删除 opspilot:* 控制面键 -> 被白名单拒绝，工单落 EXEC_FAILED 并释放指纹
        HitlDecisionResult blocked = hitlActionService.decide(
                ticketA.getId(), actionA.getId(), "APPROVE", "sre-bob", "approve");
        assertThat(blocked.actionStatus()).isEqualTo("FAILED");
        assertThat(blocked.ticketStatus()).isEqualTo("EXEC_FAILED");
        assertThat(blocked.executeResult()).contains("安全白名单拒绝");
        assertThat(ticketService.getById(ticketA.getId()).getActiveFingerprint()).isNull();

        // 3. 过期审批单测试：expire_time < NOW(3) 时审批必须被数据库条件 CAS 拒绝
        ticketService.transition(ticketB.getId(), TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("node-1"));
        OpsTicketAction expiredAction = hitlActionService.createPendingAction(
                ticketB.getId(),
                "toggleDegradeSwitch",
                "{\"endpoint\":\"/api/simulator/order\",\"enabled\":true}",
                "HIGH",
                Duration.ofMinutes(15)
        );
        ticketService.transition(ticketB.getId(), TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                TransitionPatch.pendingApproval(FaultDomain.APP, "待审批", "[]", "挂起"));
        opspilotJdbcTemplate.update(
                "UPDATE ops_ticket_action SET expire_time = DATE_SUB(NOW(3), INTERVAL 1 MINUTE) WHERE id = ?",
                expiredAction.getId()
        );

        assertThatThrownBy(() -> hitlActionService.decide(
                ticketB.getId(), expiredAction.getId(), "APPROVE", "sre-late", "too late"))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.HITL_ACTION_CONFLICT);
    }

    @Test
    void shouldBoundVerifierReinvestigateAndRescueZombiesViaWatchdog() {
        String runTag = UUID.randomUUID().toString().substring(0, 8);

        // 1. VerifierAgent 验证失败受限重查（最多 1 次，第 2 次必须转 MANUAL_REQUIRED，严禁死循环）
        faultSimulator.triggerAppFault(true); // 保持队列满，不释放，模拟修复后仍未恢复
        OpsTicket verifyTicket = ticketService.createOrConvergeTicket(
                "order-service", "p3-verify-limit-" + runTag, FaultDomain.APP, Severity.P0, "{}"
        ).ticket();
        createdTicketIds.add(verifyTicket.getId());

        ticketService.transition(verifyTicket.getId(), TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("node-1"));
        OpsTicketAction dummyAction = hitlActionService.createPendingAction(
                verifyTicket.getId(), "toggleDegradeSwitch", "{}", "HIGH", Duration.ofMinutes(15));
        ticketService.transition(verifyTicket.getId(), TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                TransitionPatch.pendingApproval(FaultDomain.APP, "rca", "[]", "wait"));
        ticketService.transition(verifyTicket.getId(), TicketStatus.PENDING_APPROVAL, TicketStatus.EXECUTING,
                TransitionPatch.executing("exec"));
        OpsTicket verifying1 = ticketService.transition(verifyTicket.getId(), TicketStatus.EXECUTING, TicketStatus.VERIFYING,
                TransitionPatch.verifying("verify1"));

        // 第 1 次验证失败：允许回退 INVESTIGATING 且 reinvestigate_count 变为 1
        VerificationOutcome firstFail = verifierAgent.verifyAfterRemediation(
                verifying1, dummyAction, RemediationResult.ok("done", "ok"));
        assertThat(firstFail.passed()).isFalse();
        assertThat(firstFail.reinvestigateTriggered()).isTrue();
        assertThat(firstFail.finalTicketStatus()).isEqualTo("INVESTIGATING");
        assertThat(ticketService.getById(verifyTicket.getId()).getReinvestigateCount()).isEqualTo(1);

        // 模拟重查后再次走到 VERIFYING，第 2 次验证依然失败 -> 达到上限，直接转终态 MANUAL_REQUIRED！
        ticketService.transition(verifyTicket.getId(), TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                TransitionPatch.pendingApproval(FaultDomain.APP, "rca2", "[]", "wait2"));
        ticketService.transition(verifyTicket.getId(), TicketStatus.PENDING_APPROVAL, TicketStatus.EXECUTING,
                TransitionPatch.executing("exec2"));
        OpsTicket verifying2 = ticketService.transition(verifyTicket.getId(), TicketStatus.EXECUTING, TicketStatus.VERIFYING,
                TransitionPatch.verifying("verify2"));

        VerificationOutcome secondFail = verifierAgent.verifyAfterRemediation(
                verifying2, dummyAction, RemediationResult.ok("done", "ok"));
        assertThat(secondFail.passed()).isFalse();
        assertThat(secondFail.reinvestigateTriggered()).isFalse();
        assertThat(secondFail.finalTicketStatus()).isEqualTo("MANUAL_REQUIRED");
        assertThat(ticketService.getById(verifyTicket.getId()).getActiveFingerprint()).isNull();

        // 2. ZombieTicketWatchdog 巡检：救援心跳超时的僵尸工单 + 兜底清理过期审批单
        OpsTicket zombie = ticketService.createOrConvergeTicket(
                "order-service", "p3-zombie-" + runTag, FaultDomain.DB, Severity.P0, "{}"
        ).ticket();
        createdTicketIds.add(zombie.getId());
        ticketService.transition(zombie.getId(), TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("dead-node"));
        opspilotJdbcTemplate.update(
                "UPDATE ops_ticket SET heartbeat_time = DATE_SUB(NOW(3), INTERVAL 5 MINUTE) WHERE id = ?",
                zombie.getId()
        );

        OpsTicket staleApprovalTicket = ticketService.createOrConvergeTicket(
                "order-service", "p3-stale-hitl-" + runTag, FaultDomain.DB, Severity.P1, "{}"
        ).ticket();
        createdTicketIds.add(staleApprovalTicket.getId());
        ticketService.transition(staleApprovalTicket.getId(), TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("node-2"));
        OpsTicketAction staleAction = hitlActionService.createPendingAction(
                staleApprovalTicket.getId(), "killSlowQuery", "{\"processId\":1}", "CRITICAL", Duration.ofMinutes(15));
        ticketService.transition(staleApprovalTicket.getId(), TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                TransitionPatch.pendingApproval(FaultDomain.DB, "rca", "[]", "wait"));
        opspilotJdbcTemplate.update(
                "UPDATE ops_ticket_action SET expire_time = DATE_SUB(NOW(3), INTERVAL 2 MINUTE) WHERE id = ?",
                staleAction.getId()
        );

        SweepReport sweep = watchdog.sweepNow(Duration.ofMinutes(3));
        assertThat(sweep.rescuedZombieTickets()).isGreaterThanOrEqualTo(1);
        assertThat(sweep.expiredHitlActions()).isGreaterThanOrEqualTo(1);

        OpsTicket rescuedZombie = ticketService.getById(zombie.getId());
        assertThat(rescuedZombie.getStatus()).isEqualTo("MANUAL_REQUIRED");
        assertThat(rescuedZombie.getActiveFingerprint()).isNull();

        OpsTicket closedStale = ticketService.getById(staleApprovalTicket.getId());
        assertThat(closedStale.getStatus()).isEqualTo("TIMEOUT_CLOSED");
        assertThat(closedStale.getActiveFingerprint()).isNull();
        assertThat(hitlActionService.getActionById(staleAction.getId()).getApprovalStatus()).isEqualTo("EXPIRED");
    }
}
