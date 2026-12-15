package com.opspilot;

import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.sse.SseTicketEventPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 1.4 端到端集成测试（直连真实 MySQL 8.0）：
 * 1. 20 并发同指纹建单仅落 1 单且 alert_count == 20；终态置 active_fingerprint=NULL 后可重建新单
 * 2. 非法跃迁拦截 + 10 并发 CAS 跃迁有且仅有 1 次成功
 * 3. SSE 事件先落 ops_ticket_event 再推送，模拟 Last-Event-ID 断线回放不重不漏且终态自动释放订阅
 */
@SpringBootTest(properties = "opspilot.mq.consumers.enabled=false")
class TicketStateMachineAndSseTest {

    @Autowired
    private TicketStateMachineService ticketService;

    @Autowired
    private SseTicketEventPublisher ssePublisher;

    @Autowired
    @Qualifier("opspilotJdbcTemplate")
    private JdbcTemplate opspilotJdbcTemplate;

    private final List<Long> createdTicketIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (Long ticketId : createdTicketIds) {
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket_event WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket WHERE id = ?", ticketId);
        }
        createdTicketIds.clear();
    }

    @Test
    void shouldConvergeConcurrentAlertsAndAllowRecreateAfterTerminal() throws Exception {
        String fingerprint = "fp-concurrent-" + UUID.randomUUID().toString().substring(0, 8);
        int concurrency = 20;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch startGate = new CountDownLatch(1);
        Set<Long> seenIds = ConcurrentHashMap.newKeySet();
        AtomicInteger createdCount = new AtomicInteger();
        AtomicInteger convergedCount = new AtomicInteger();

        try {
            List<Future<CreateTicketResult>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    return ticketService.createOrConvergeTicket(
                            "order-service", fingerprint, FaultDomain.DB, Severity.P0, "{\"metric\":\"db_pool_100\"}");
                }));
            }
            startGate.countDown();

            for (Future<CreateTicketResult> f : futures) {
                CreateTicketResult res = f.get(10, TimeUnit.SECONDS);
                seenIds.add(res.ticket().getId());
                if (res.deduplicated()) {
                    convergedCount.incrementAndGet();
                } else {
                    createdCount.incrementAndGet();
                }
            }
        } finally {
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }

        // 20 并发同指纹：必须只建 1 单、其余 19 次收敛，总 alert_count == 20
        assertThat(seenIds).hasSize(1);
        Long firstTicketId = seenIds.iterator().next();
        createdTicketIds.add(firstTicketId);
        assertThat(createdCount.get()).isEqualTo(1);
        assertThat(convergedCount.get()).isEqualTo(concurrency - 1);

        OpsTicket firstTicket = ticketService.getById(firstTicketId);
        assertThat(firstTicket.getAlertCount()).isEqualTo(concurrency);
        assertThat(firstTicket.getActiveFingerprint()).isEqualTo(fingerprint);

        // 推至终态 RESOLVED -> active_fingerprint 必须自动释放为 NULL
        ticketService.transition(firstTicketId, TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("node-test-1"));
        OpsTicket resolved = ticketService.transition(firstTicketId, TicketStatus.INVESTIGATING, TicketStatus.RESOLVED,
                TransitionPatch.resolved(FaultDomain.DB, "慢 SQL 打满靶场连接池", "{\"ev1\":\"slow_sql\"}"));
        assertThat(resolved.getStatus()).isEqualTo(TicketStatus.RESOLVED.name());
        assertThat(resolved.getActiveFingerprint()).isNull();

        // 终态后再来同一指纹告警：必须能成功建出第 2 张新单！
        CreateTicketResult second = ticketService.createOrConvergeTicket(
                "order-service", fingerprint, FaultDomain.DB, Severity.P0, "{\"metric\":\"db_pool_100_again\"}");
        createdTicketIds.add(second.ticket().getId());
        assertThat(second.deduplicated()).isFalse();
        assertThat(second.ticket().getId()).isNotEqualTo(firstTicketId);
        assertThat(second.ticket().getActiveFingerprint()).isEqualTo(fingerprint);
    }

    @Test
    void shouldRejectIllegalTransitionAndAllowOnlyOneWinnerUnderConcurrentCas() throws Exception {
        String fingerprint = "fp-cas-" + UUID.randomUUID().toString().substring(0, 8);
        CreateTicketResult created = ticketService.createOrConvergeTicket(
                "order-service", fingerprint, FaultDomain.APP, Severity.P1, "{}");
        Long ticketId = created.ticket().getId();
        createdTicketIds.add(ticketId);

        // 1. 非法越级跃迁直接被枚举矩阵拦截
        assertThatThrownBy(() -> ticketService.transition(
                ticketId, TicketStatus.PENDING, TicketStatus.RESOLVED, TransitionPatch.empty()))
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_STATE_TRANSITION);

        // 2. 10 线程并发 CAS 争抢 PENDING -> INVESTIGATING，有且仅有 1 个胜出
        int contenders = 10;
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();

        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                final String node = "node-" + i;
                Callable<Void> task = () -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    try {
                        ticketService.transition(ticketId, TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                                TransitionPatch.investigating(node));
                        winners.incrementAndGet();
                    } catch (BizException ex) {
                        if (ex.getErrorCode() == ErrorCode.STATE_CONCURRENT_CONFLICT) {
                            conflicts.incrementAndGet();
                        } else {
                            throw ex;
                        }
                    }
                    return null;
                };
                futures.add(pool.submit(task));
            }
            startGate.countDown();
            for (Future<Void> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }

        assertThat(winners.get()).isEqualTo(1);
        assertThat(conflicts.get()).isEqualTo(contenders - 1);
        assertThat(ticketService.getById(ticketId).getVersion()).isEqualTo(1);
    }

    @Test
    void shouldPersistEventsSupportLastEventIdReplayAndCleanupOnTerminal() {
        String fingerprint = "fp-sse-" + UUID.randomUUID().toString().substring(0, 8);
        Long ticketId = ticketService.createOrConvergeTicket(
                "order-service", fingerprint, FaultDomain.DB, Severity.P0, "{}").ticket().getId();
        createdTicketIds.add(ticketId);

        // 模拟客户端接入实时订阅
        ssePublisher.subscribe(ticketId, 0L);
        assertThat(ssePublisher.activeSubscriberCount(ticketId)).isEqualTo(1);

        // 依次发射 tool_call -> tool_result -> rca_report
        Long id1 = ssePublisher.publish(ticketId, TicketEventType.TOOL_CALL, "DB-Investigator",
                Map.of("tool", "queryActiveSlowSql"));
        Long id2 = ssePublisher.publish(ticketId, TicketEventType.TOOL_RESULT, "DB-Investigator",
                Map.of("slowSqlCount", 5));
        Long id3 = ssePublisher.publish(ticketId, TicketEventType.RCA_REPORT, "RcaSynthesizer",
                Map.of("summary", "慢 SQL 占满靶场连接池"));

        assertThat(id1).isLessThan(id2);
        assertThat(id2).isLessThan(id3);

        // 模拟客户端在收到 id1 后断网，携 Last-Event-ID = id1 重连，必须只补发 id2 和 id3
        List<OpsTicketEvent> replayed = ssePublisher.replayEventsAfter(ticketId, id1);
        assertThat(replayed).extracting(OpsTicketEvent::getId).containsExactly(id2, id3);
        assertThat(replayed).extracting(OpsTicketEvent::getEventType)
                .containsExactly("tool_result", "rca_report");

        // 工单进入终态时应自动发送 done 事件并清理在线注册表防内存泄漏
        ticketService.transition(ticketId, TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("node-sse"));
        ticketService.transition(ticketId, TicketStatus.INVESTIGATING, TicketStatus.RESOLVED,
                TransitionPatch.resolved(FaultDomain.DB, "已闭环", "{}"));

        assertThat(ssePublisher.activeSubscriberCount(ticketId)).isZero();
        List<OpsTicketEvent> tailEvents = ssePublisher.replayEventsAfter(ticketId, id3);
        assertThat(tailEvents).extracting(OpsTicketEvent::getEventType)
                .contains("state_change", "done");
    }
}
