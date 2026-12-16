package com.opspilot;

import com.opspilot.agent.hitl.HitlActionService;
import com.opspilot.agent.hitl.HitlActionService.HitlDecisionResult;
import com.opspilot.agent.llm.LlmClient;
import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.agent.llm.LlmClient.ToolCallRequest;
import com.opspilot.agent.orchestrator.InvestigationOrchestrator;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketAction;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.spi.TargetProbePort;
import com.opspilot.common.spi.TargetProbePort.MqConsumerLagInfo;
import com.opspilot.common.spi.TargetProbePort.MqDeadLetterMsg;
import com.opspilot.common.spi.TargetProbePort.RedisBigKeyInfo;
import com.opspilot.common.spi.TargetProbePort.RedisSlowLogEntry;
import com.opspilot.common.trace.TraceContext;
import com.opspilot.simulator.FaultSimulator;
import com.opspilot.sse.SseTicketEventPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/**
 * Phase 3 第三关（Phase 3 收官验收）：
 * 1. REDIS（真实 Redis 7 非阻塞 SCAN + 30min TTL 大 Key）与 MQ（独立 SIM_* 积压与死信）靶场、探针及 HITL 闭环验证
 * 2. 多智能体并发取证 DAG：复合 [DB + REDIS] 告警触发隔离线程池并发取证、TTL TraceContext 透传、域技能遮蔽与 RcaSynthesizerAgent 跨证据归因
 * 3. 部分失败容错（Partial Success）：[DB + MQ] 并发取证中 MQ 域异常失败时，不拖垮主链，DB 证据仍正常汇总闭环
 */
@SpringBootTest(properties = {
        "opspilot.mq.consumers.enabled=false",
        "opspilot.verifier.settle-ms=100"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MultiDomainDagAndFourSimIntegrationTest {

    @Autowired
    private FaultSimulator faultSimulator;

    @Autowired
    private TargetProbePort targetProbePort;

    @Autowired
    private TicketStateMachineService ticketService;

    @Autowired
    private HitlActionService hitlActionService;

    @Autowired
    private InvestigationOrchestrator orchestrator;

    @Autowired
    private SseTicketEventPublisher ssePublisher;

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
        faultSimulator.recoverRedisFault();
        faultSimulator.recoverMqFault();
        faultSimulator.clearErrorLogs();
        for (Long ticketId : createdTicketIds) {
            opspilotJdbcTemplate.update("DELETE FROM ops_audit_log WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket_action WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket_event WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket WHERE id = ?", ticketId);
        }
        createdTicketIds.clear();
        TraceContext.clear();
    }

    @Test
    void shouldProbeAndRemediateRealRedisBigKeyAndMqLagWithVerifier() {
        String runTag = UUID.randomUUID().toString().substring(0, 8);

        // ==================== 1. REDIS 域大 Key 靶场 -> 非阻塞 SCAN 探针 -> HITL 审批清理 -> Verifier 验收 ====================
        Map<String, Object> redisTriggered = faultSimulator.triggerRedisBigKeyFault(256, 3);
        String bigKey = String.valueOf(redisTriggered.get("key"));
        assertThat(bigKey).startsWith(FaultSimulator.SIM_REDIS_BIGKEY_PREFIX);

        List<RedisBigKeyInfo> scanned = targetProbePort.scanBigKeys(FaultSimulator.SIM_REDIS_PREFIX, 10);
        assertThat(scanned).anySatisfy(item -> {
            assertThat(item.key()).isEqualTo(bigKey);
            assertThat(item.sizeBytes()).isGreaterThanOrEqualTo(256 * 1024L);
            assertThat(item.ttlSeconds()).isPositive();
        });
        List<RedisSlowLogEntry> slowLogs = targetProbePort.getRedisSlowLog(5);
        assertThat(slowLogs).isNotEmpty();

        OpsTicket redisTicket = ticketService.createOrConvergeTicket(
                "catalog-service", "p3-redis-" + runTag, FaultDomain.REDIS, Severity.P0, "{}"
        ).ticket();
        createdTicketIds.add(redisTicket.getId());
        ticketService.transition(redisTicket.getId(), TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("node-redis"));
        OpsTicketAction redisAction = hitlActionService.createPendingAction(
                redisTicket.getId(),
                "deleteOrExpireKey",
                "{\"key\":\"" + bigKey + "\"}",
                "HIGH",
                Duration.ofMinutes(15)
        );
        ticketService.transition(redisTicket.getId(), TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                TransitionPatch.pendingApproval(FaultDomain.REDIS, "发现大 Key " + bigKey, "[]", "待审批清理"));

        HitlDecisionResult redisDecision = hitlActionService.decide(
                redisTicket.getId(), redisAction.getId(), "APPROVE", "sre-redis", "批准清理大 Key");
        assertThat(redisDecision.actionStatus()).isEqualTo("EXECUTED");
        assertThat(redisDecision.ticketStatus()).isEqualTo("RESOLVED");
        assertThat(redisDecision.verification().passed()).isTrue();
        assertThat(targetProbePort.scanBigKeys(FaultSimulator.SIM_REDIS_BIGKEY_PREFIX, 10)).isEmpty();

        // ==================== 2. MQ 域积压与死信靶场 -> 探针 -> HITL 恢复消费组 -> Verifier 验收 ====================
        faultSimulator.triggerMqLagFault(5000);
        MqConsumerLagInfo lagInfo = targetProbePort.getMqConsumerLag(
                FaultSimulator.SIM_MQ_TOPIC, FaultSimulator.SIM_MQ_CONSUMER_GROUP);
        assertThat(lagInfo.consumerPaused()).isTrue();
        assertThat(lagInfo.consumerLag()).isGreaterThanOrEqualTo(5000L);
        assertThat(lagInfo.dlqCount()).isGreaterThanOrEqualTo(3);

        List<MqDeadLetterMsg> dlqs = targetProbePort.inspectDeadLetterMsg(
                FaultSimulator.SIM_MQ_TOPIC, FaultSimulator.SIM_MQ_CONSUMER_GROUP, 5);
        assertThat(dlqs).hasSizeGreaterThanOrEqualTo(3);

        OpsTicket mqTicket = ticketService.createOrConvergeTicket(
                "order-consumer", "p3-mq-" + runTag, FaultDomain.MQ, Severity.P0, "{}"
        ).ticket();
        createdTicketIds.add(mqTicket.getId());
        ticketService.transition(mqTicket.getId(), TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("node-mq"));
        OpsTicketAction mqAction = hitlActionService.createPendingAction(
                mqTicket.getId(),
                "resumeOrResetConsumer",
                "{\"group\":\"SIM_ORDER_CONSUMER_GROUP\",\"topic\":\"SIM_ORDER_EVENT_TOPIC\"}",
                "HIGH",
                Duration.ofMinutes(15)
        );
        ticketService.transition(mqTicket.getId(), TicketStatus.INVESTIGATING, TicketStatus.PENDING_APPROVAL,
                TransitionPatch.pendingApproval(FaultDomain.MQ, "消费组暂停导致积压 5000", "[]", "待审批恢复"));

        HitlDecisionResult mqDecision = hitlActionService.decide(
                mqTicket.getId(), mqAction.getId(), "APPROVE", "sre-mq", "批准恢复消费组");
        assertThat(mqDecision.actionStatus()).isEqualTo("EXECUTED");
        assertThat(mqDecision.ticketStatus()).isEqualTo("RESOLVED");
        assertThat(mqDecision.verification().passed()).isTrue();
        assertThat(targetProbePort.getMqConsumerLag(
                FaultSimulator.SIM_MQ_TOPIC, FaultSimulator.SIM_MQ_CONSUMER_GROUP).consumerLag()).isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldExecuteConcurrentMultiDomainDagWithTracePropagationAndSynthesizer() throws Exception {
        String runTag = UUID.randomUUID().toString().substring(0, 8);
        String rootTraceId = "trace-dag-" + runTag;
        TraceContext.set(rootTraceId, null, null);

        // 同时点燃 DB + REDIS 复合故障
        faultSimulator.triggerDbPoolExhaustion(20);
        faultSimulator.triggerRedisBigKeyFault(128, 2);
        Thread.sleep(500);

        OpsTicket ticket = ticketService.createOrConvergeTicket(
                "checkout-service",
                "p3-compound-db-redis-" + runTag,
                FaultDomain.UNKNOWN,
                Severity.P0,
                "{\"alertName\":\"CompoundTimeout\",\"summary\":\"HikariCP 连接池打满同时 Redis 大Key 引发慢查询\"}"
        ).ticket();
        createdTicketIds.add(ticket.getId());

        Set<String> workerThreads = ConcurrentHashMap.newKeySet();
        Set<String> observedTraceIds = ConcurrentHashMap.newKeySet();
        Map<String, List<String>> exposedToolsByAgent = new ConcurrentHashMap<>();
        AtomicInteger dbRound = new AtomicInteger(0);
        AtomicInteger redisRound = new AtomicInteger(0);

        when(llmClient.chat(anyList(), anyList())).thenAnswer(invocation -> {
            List<Map<String, Object>> messages = invocation.getArgument(0);
            List<ToolDefinition> tools = invocation.getArgument(1);
            String sysPrompt = String.valueOf(messages.get(0).get("content"));
            List<String> toolNames = tools.stream().map(ToolDefinition::name).toList();

            if (sysPrompt.contains("【DB 领域取证专家】")) {
                workerThreads.add(Thread.currentThread().getName());
                if (TraceContext.getTraceId() != null) {
                    observedTraceIds.add(TraceContext.getTraceId());
                }
                exposedToolsByAgent.put("DB", toolNames);
                if (dbRound.incrementAndGet() == 1) {
                    return new LlmResponse("检查 DB 连接池",
                            List.of(new ToolCallRequest("tc_db", "getHikariPoolMetrics", "{}")), 90, 20, 15);
                }
                String toolMsg = String.valueOf(messages.get(messages.size() - 1).get("content"));
                String evId = extractFirstEvId(toolMsg);
                return new LlmResponse("DB 取证完毕：连接池已满 [" + evId + "]", List.of(), 110, 25, 15);
            }

            if (sysPrompt.contains("【REDIS 领域取证专家】")) {
                workerThreads.add(Thread.currentThread().getName());
                if (TraceContext.getTraceId() != null) {
                    observedTraceIds.add(TraceContext.getTraceId());
                }
                exposedToolsByAgent.put("REDIS", toolNames);
                if (redisRound.incrementAndGet() == 1) {
                    return new LlmResponse("扫描 Redis 大 Key",
                            List.of(new ToolCallRequest("tc_redis", "scanBigKeys", "{\"prefix\":\"sim:biz:\"}")), 90, 20, 15);
                }
                String toolMsg = String.valueOf(messages.get(messages.size() - 1).get("content"));
                String evId = extractFirstEvId(toolMsg);
                return new LlmResponse("REDIS 取证完毕：发现大 Key [" + evId + "]", List.of(), 110, 25, 15);
            }

            // Stage 3: RcaSynthesizerAgent 跨证据综合归因
            assertThat(sysPrompt).contains("RcaSynthesizerAgent");
            String synthUserPrompt = String.valueOf(messages.get(1).get("content"));
            assertThat(synthUserPrompt).contains("DB-Investigator").contains("REDIS-Investigator");
            return new LlmResponse(
                    "【多域联合根因分析报告】依据共享证据台账 [EV-1] 与 [EV-2]，系统同时存在 DB 连接池耗尽与 Redis 大 Key 慢读复合故障。",
                    List.of(), 200, 60, 25
            );
        });

        OpsTicket finalTicket = orchestrator.investigateSync(ticket.getId());

        assertThat(finalTicket.getStatus()).isEqualTo("RESOLVED");
        assertThat(finalTicket.getActiveFingerprint()).isNull();
        assertThat(finalTicket.getRcaSummary()).contains("[EV-1]").contains("[EV-2]");
        assertThat(finalTicket.getEvidenceSnapshot()).contains("getHikariPoolMetrics").contains("scanBigKeys");

        // 校验隔离线程池 + TraceContext TTL 异步透传
        assertThat(workerThreads).allSatisfy(name -> assertThat(name).startsWith("ops-inv-"));
        assertThat(observedTraceIds).containsExactly(rootTraceId);

        // 校验多智能体域权限动态遮蔽（DB 专家看不到 scanBigKeys，REDIS 专家看不到 getHikariPoolMetrics）
        assertThat(exposedToolsByAgent.get("DB")).contains("getHikariPoolMetrics").doesNotContain("scanBigKeys");
        assertThat(exposedToolsByAgent.get("REDIS")).contains("scanBigKeys").doesNotContain("getHikariPoolMetrics");
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldToleratePartialDomainFailureInMultiDomainDag() {
        String runTag = UUID.randomUUID().toString().substring(0, 8);
        OpsTicket ticket = ticketService.createOrConvergeTicket(
                "order-service",
                "p3-partial-fail-" + runTag,
                FaultDomain.UNKNOWN,
                Severity.P1,
                "{\"alertName\":\"DbAndMqAlert\",\"summary\":\"MySQL 连接池报警同时伴随 RocketMQ 消费积压\"}"
        ).ticket();
        createdTicketIds.add(ticket.getId());

        AtomicInteger dbRound = new AtomicInteger(0);

        when(llmClient.chat(anyList(), anyList())).thenAnswer(invocation -> {
            List<Map<String, Object>> messages = invocation.getArgument(0);
            String sysPrompt = String.valueOf(messages.get(0).get("content"));

            if (sysPrompt.contains("【MQ 领域取证专家】")) {
                // 模拟 MQ 域取证分支异常超时/崩掉
                throw new RuntimeException("Simulated MQ probe network failure");
            }
            if (sysPrompt.contains("【DB 领域取证专家】")) {
                if (dbRound.incrementAndGet() == 1) {
                    return new LlmResponse("采集连接池",
                            List.of(new ToolCallRequest("tc_db", "getHikariPoolMetrics", "{}")), 80, 20, 10);
                }
                return new LlmResponse("DB 取证成功 [EV-1]", List.of(), 90, 20, 10);
            }
            // RcaSynthesizerAgent 应看到 MQ 部分失败告警，并基于存活的 DB 证据 [EV-1] 闭环
            String userPrompt = String.valueOf(messages.get(1).get("content"));
            assertThat(userPrompt).contains("部分失败/降级").contains("Simulated MQ probe network failure");
            return new LlmResponse(
                    "【联合归因（含部分降级）】MQ 域取证异常已降级标注；依据存活 DB 证据 [EV-1] 完成初判。",
                    List.of(), 150, 40, 15
            );
        });

        OpsTicket finalTicket = orchestrator.investigateSync(ticket.getId());

        assertThat(finalTicket.getStatus()).isEqualTo("RESOLVED");
        assertThat(finalTicket.getRcaSummary()).contains("[EV-1]").contains("部分降级");

        List<OpsTicketEvent> events = ssePublisher.replayEventsAfter(ticket.getId(), 0L);
        assertThat(events).anySatisfy(evt -> {
            assertThat(evt.getEventType()).isEqualTo("error");
            assertThat(evt.getPayloadJson()).contains("partialFailure").contains("MQ");
        });
    }

    private static String extractFirstEvId(String toolJson) {
        int idx = toolJson.indexOf("EV-");
        if (idx < 0) {
            return "EV-1";
        }
        int end = idx + 3;
        while (end < toolJson.length() && Character.isDigit(toolJson.charAt(end))) {
            end++;
        }
        return toolJson.substring(idx, end);
    }
}
