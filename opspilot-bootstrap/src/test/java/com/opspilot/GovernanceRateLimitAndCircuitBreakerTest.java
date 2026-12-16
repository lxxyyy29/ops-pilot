package com.opspilot;

import com.opspilot.agent.llm.LlmClient;
import com.opspilot.agent.orchestrator.InvestigationOrchestrator;
import com.opspilot.alert.entity.OpsAuditLog;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.service.AuditLogService;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.gov.circuit.LlmCircuitBreaker;
import com.opspilot.gov.circuit.LlmCircuitBreaker.State;
import com.opspilot.gov.ratelimit.PriorityAgingRateLimiter;
import com.opspilot.gov.ratelimit.PriorityAgingRateLimiter.RateLimitPermit;
import com.opspilot.simulator.FaultSimulator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Phase 4 第一关真库高可用治理验收（真 Redis 7 Lua + 真 MySQL 8.0 + 真 DB 靶场）：
 * 1. PriorityAgingRateLimiter：分级水位预留（P0=100% / P1=70% / P2=40%）+ P2 等待老化动态提权 0 永久饿死 + 满载压测 P0 >= 95%
 * 2. LlmCircuitBreaker：连续 3 次 5s 首包 TTFT 超时触发 OPEN -> 编排器短路零调 LLM 自动降级 RULE_DEGRADED / DEGRADED_DONE
 * 3. 三态熔断完整周期验证：CLOSED -> OPEN -> HALF_OPEN -> OPEN(探测失败) -> HALF_OPEN -> CLOSED(探测恢复)
 */
@SpringBootTest(properties = "opspilot.mq.consumers.enabled=false")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class GovernanceRateLimitAndCircuitBreakerTest {

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private LlmCircuitBreaker circuitBreaker;

    @Autowired
    private TicketStateMachineService ticketService;

    @Autowired
    private InvestigationOrchestrator orchestrator;

    @Autowired
    private AuditLogService auditLogService;

    @Autowired
    private FaultSimulator faultSimulator;

    @Autowired
    @Qualifier("opspilotJdbcTemplate")
    private JdbcTemplate opspilotJdbcTemplate;

    @MockBean
    private LlmClient llmClient;

    private final List<Long> createdTicketIds = new ArrayList<>();
    private final List<PriorityAgingRateLimiter> testLimiters = new ArrayList<>();

    @AfterEach
    void cleanup() {
        circuitBreaker.reset();
        faultSimulator.recoverDbFault();
        for (PriorityAgingRateLimiter limiter : testLimiters) {
            limiter.resetAll();
        }
        testLimiters.clear();
        for (Long ticketId : createdTicketIds) {
            opspilotJdbcTemplate.update("DELETE FROM ops_audit_log WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket_event WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket WHERE id = ?", ticketId);
        }
        createdTicketIds.clear();
    }

    @Test
    void shouldEnforcePriorityWatermarksAndPreventP2StarvationViaAging() throws Exception {
        String prefix = "opspilot:rl:test:" + UUID.randomUUID().toString().substring(0, 8) + ":";
        PriorityAgingRateLimiter limiter = new PriorityAgingRateLimiter(
                stringRedisTemplate, prefix, 10, 15_000L, 150L, 200L, 30L);
        testLimiters.add(limiter);

        List<RateLimitPermit> held = new ArrayList<>();
        // 1. 先占满 4 个槽位（40% 水位线）
        for (int i = 0; i < 4; i++) {
            RateLimitPermit p = limiter.tryAcquireOnce(Severity.P2, "init-p2-" + i);
            assertThat(p.granted()).isTrue();
            held.add(p);
        }

        // 第 5 个 P2 必须被 40% 水位拦截并入队，而 P1（70%）和 P0（100%）畅通无阻！
        RateLimitPermit p2Blocked = limiter.tryAcquireOnce(Severity.P2, "p2-aging-candidate");
        assertThat(p2Blocked.granted()).isFalse();
        assertThat(p2Blocked.agedPromoted()).isFalse();

        for (int i = 0; i < 3; i++) {
            RateLimitPermit p1 = limiter.tryAcquireOnce(Severity.P1, "p1-slot-" + i);
            assertThat(p1.granted()).isTrue();
            held.add(p1);
        }
        // 此时已占 7/10（70% 水位线），第 8 个 P1 被拦下（为 P0 硬保留 30%），P0 可拿到 8/9/10 号槽！
        RateLimitPermit p1Blocked = limiter.tryAcquireOnce(Severity.P1, "p1-over-watermark");
        assertThat(p1Blocked.granted()).isFalse();
        limiter.cancelQueueEntry("p1-over-watermark");

        for (int i = 0; i < 3; i++) {
            RateLimitPermit p0 = limiter.tryAcquireOnce(Severity.P0, "p0-reserved-" + i);
            assertThat(p0.granted()).isTrue();
            held.add(p0);
        }
        assertThat(held).hasSize(10);

        // 2. 释放 5 个槽位（剩余 5/10 = 50%：高于 P2 的 40% 上限，但低于 P1 的 70% 上限）
        for (int i = 0; i < 5; i++) {
            limiter.release(held.remove(held.size() - 1));
        }

        // 等待超过 p2AgingMs(200ms)，验证原先被挡在 40% 外的 P2 动态老化提权为 P1 并成功拿到槽位！
        Thread.sleep(230);
        RateLimitPermit p2Promoted = limiter.tryAcquireOnce(Severity.P2, "p2-aging-candidate");
        assertThat(p2Promoted.granted()).isTrue();
        assertThat(p2Promoted.agedPromoted()).isTrue();
        assertThat(p2Promoted.effectiveSeverity()).isIn(Severity.P1, Severity.P0);
        limiter.release(p2Promoted);

        for (RateLimitPermit p : held) {
            limiter.release(p);
        }

        // 3. 满载并发压测：20 个 P0 + 10 个 P2 并发抢 5 个槽位 -> P0 放行率 >= 95%，且 P2 老化后 0 永久饿死！
        PriorityAgingRateLimiter loadLimiter = new PriorityAgingRateLimiter(
                stringRedisTemplate, prefix + "load:", 5, 10_000L, 100L, 150L, 20L);
        testLimiters.add(loadLimiter);

        ExecutorService pool = Executors.newFixedThreadPool(15);
        AtomicInteger p0Success = new AtomicInteger(0);
        AtomicInteger p2Success = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < 20; i++) {
            futures.add(pool.submit(() -> {
                RateLimitPermit permit = loadLimiter.acquireWithWait(Severity.P0, Duration.ofSeconds(4));
                try {
                    Thread.sleep(25);
                    p0Success.incrementAndGet();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    loadLimiter.release(permit);
                }
            }));
        }
        for (int i = 0; i < 10; i++) {
            futures.add(pool.submit(() -> {
                RateLimitPermit permit = loadLimiter.acquireWithWait(Severity.P2, Duration.ofSeconds(4));
                try {
                    Thread.sleep(25);
                    p2Success.incrementAndGet();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    loadLimiter.release(permit);
                }
            }));
        }

        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        assertThat(p0Success.get()).isGreaterThanOrEqualTo(19); // >= 95%
        assertThat(p2Success.get()).isEqualTo(10);              // 0 永久饿死
    }

    @Test
    void shouldTripCircuitOnConsecutiveTtftTimeoutsAndDegradeToRuleEngine() throws Exception {
        // 1. 点燃真实 DB 慢 SQL 故障，检验规则降级引擎也能采集到真实 EV-1/EV-2
        faultSimulator.triggerDbPoolExhaustion(20);
        Thread.sleep(1100);

        // 2. 连续注入 3 次首包 TTFT 超时（5500ms > 5000ms）-> 熔断器立即跃迁 OPEN！
        assertThat(circuitBreaker.getState()).isEqualTo(State.CLOSED);
        circuitBreaker.onSuccess(5500L);
        circuitBreaker.onSuccess(5600L);
        circuitBreaker.onSuccess(5800L);
        assertThat(circuitBreaker.getState()).isEqualTo(State.OPEN);
        assertThat(circuitBreaker.isOpen()).isTrue();

        // 3. 在 OPEN 态发起真实 DB 工单排障 -> 应直接短路零调 LLM，切换确定性规则引擎产出 DEGRADED_DONE！
        String fp = "p4-cb-degrade-" + UUID.randomUUID().toString().substring(0, 8);
        OpsTicket ticket = ticketService.createOrConvergeTicket(
                "order-service", fp, FaultDomain.DB, Severity.P0,
                "{\"alertName\":\"HikariPoolFull\",\"summary\":\"数据库连接池打满\"}"
        ).ticket();
        createdTicketIds.add(ticket.getId());

        OpsTicket degraded = orchestrator.investigateSync(ticket.getId());

        // 校验零调用 LLM（熔断器直接短路）
        verify(llmClient, never()).chat(anyList(), anyList());

        assertThat(degraded.getStatus()).isEqualTo("DEGRADED_DONE");
        assertThat(degraded.getDiagnosisMode()).isEqualTo("RULE_DEGRADED");
        assertThat(degraded.getActiveFingerprint()).isNull();
        assertThat(degraded.getRcaSummary())
                .contains("RULE_DEGRADED")
                .contains("R-DB-01")
                .contains("[EV-1]")
                .contains("[EV-2]");

        List<OpsAuditLog> auditLogs = auditLogService.listByTicketId(ticket.getId());
        assertThat(auditLogs).extracting(OpsAuditLog::getStepType).contains("CIRCUIT");
    }

    @Test
    void shouldCompleteFullThreeStateCircuitLifecycleClosedOpenHalfOpenClosed() throws Exception {
        LlmCircuitBreaker cb = new LlmCircuitBreaker(
                stringRedisTemplate, 10, 60_000L, 4, 0.5D, 3, 5000L, 150L, 2);

        // 连续 3 次失败 -> CLOSED -> OPEN
        cb.onFailure("HTTP 503", 100);
        cb.onFailure("HTTP 429", 100);
        cb.onFailure("TTFT timeout", 5200);
        assertThat(cb.getState()).isEqualTo(State.OPEN);

        // 冷却期内直接短路抛 LLM_CIRCUIT_OPEN
        assertThatThrownBy(cb::beforeCall)
                .isInstanceOf(BizException.class)
                .extracting(ex -> ((BizException) ex).getErrorCode())
                .isEqualTo(ErrorCode.LLM_CIRCUIT_OPEN);

        // 冷却期过 -> HALF_OPEN，探测失败立即打回 OPEN
        Thread.sleep(180);
        cb.beforeCall();
        assertThat(cb.getState()).isEqualTo(State.HALF_OPEN);
        cb.onFailure("probe 502", 200);
        assertThat(cb.getState()).isEqualTo(State.OPEN);

        // 再次冷却期过 -> HALF_OPEN，连续 2 次健康探测 -> 恢复 CLOSED！
        Thread.sleep(180);
        cb.beforeCall();
        cb.onSuccess(120);
        cb.beforeCall();
        cb.onSuccess(140);
        assertThat(cb.getState()).isEqualTo(State.CLOSED);
    }
}
