package com.opspilot;

import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.cache.TicketQueryCacheService.CacheStats;
import com.opspilot.alert.dedup.AlertStormAggregator;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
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
 * Phase 2.1 量化验收集成测试（直连真实 Docker Redis 7 + Redisson + MySQL 8.0）：
 * 1. 100 并发相同告警指纹：Redis Lua + 条件唯一键仅建 1 单且 alert_count == 100，活跃键无 TTL；终态显式 DEL 后可重建新单
 * 2. 100 次恶意随机工单号扫描：Redisson 布隆过滤器零 DB 穿透拦截；20 并发冷读同一真实工单仅 1 次回源 DB（RLock 防击穿）且缓存带 5~10min TTL
 */
@SpringBootTest(properties = "opspilot.mq.consumers.enabled=false")
class AlertStormAndBloomCacheTest {

    @Autowired
    private TicketStateMachineService ticketService;

    @Autowired
    private AlertStormAggregator stormAggregator;

    @Autowired
    private TicketQueryCacheService queryCacheService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    @Qualifier("opspilotJdbcTemplate")
    private JdbcTemplate opspilotJdbcTemplate;

    private final List<Long> createdTicketIds = new ArrayList<>();
    private final List<String> touchedFingerprints = new ArrayList<>();
    private final List<String> touchedTicketNos = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String fp : touchedFingerprints) {
            stormAggregator.releaseActiveFingerprint(fp);
        }
        for (String no : touchedTicketNos) {
            queryCacheService.evictCache(no);
        }
        for (Long ticketId : createdTicketIds) {
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket_event WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket WHERE id = ?", ticketId);
        }
        createdTicketIds.clear();
        touchedFingerprints.clear();
        touchedTicketNos.clear();
    }

    @Test
    void shouldConverge100ConcurrentSameAlertsAndReleaseRedisKeyOnTerminal() throws Exception {
        String fingerprint = "storm-100-" + UUID.randomUUID().toString().substring(0, 8);
        touchedFingerprints.add(fingerprint);

        int concurrency = 100;
        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch startGate = new CountDownLatch(1);
        Set<Long> ticketIds = ConcurrentHashMap.newKeySet();
        AtomicInteger createdCount = new AtomicInteger();
        AtomicInteger convergedCount = new AtomicInteger();

        try {
            List<Future<CreateTicketResult>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    return ticketService.createOrConvergeTicket(
                            "order-service", fingerprint, FaultDomain.DB, Severity.P0, "{\"storm\":true}");
                }));
            }
            startGate.countDown();

            for (Future<CreateTicketResult> f : futures) {
                CreateTicketResult res = f.get(15, TimeUnit.SECONDS);
                ticketIds.add(res.ticket().getId());
                if (res.deduplicated()) {
                    convergedCount.incrementAndGet();
                } else {
                    createdCount.incrementAndGet();
                }
            }
        } finally {
            pool.shutdown();
            pool.awaitTermination(15, TimeUnit.SECONDS);
        }

        // 100 并发只落 1 单且 alert_count == 100
        assertThat(ticketIds).hasSize(1);
        Long firstId = ticketIds.iterator().next();
        createdTicketIds.add(firstId);
        assertThat(createdCount.get()).isEqualTo(1);
        assertThat(convergedCount.get()).isEqualTo(concurrency - 1);

        OpsTicket ticket = ticketService.getById(firstId);
        touchedTicketNos.add(ticket.getTicketNo());
        assertThat(ticket.getAlertCount()).isEqualTo(concurrency);
        assertThat(stormAggregator.hasActiveKey(fingerprint)).isTrue();
        // 校验 Redis TTL 规范：活跃指纹键禁止设 TTL（getExpire == -1），不被 volatile-lru 淘汰
        Long activeKeyTtl = redisTemplate.getExpire(AlertStormAggregator.ACTIVE_KEY_PREFIX + fingerprint);
        assertThat(activeKeyTtl).isEqualTo(-1L);

        // 推入终态 RESOLVED -> 必须同时释放 DB active_fingerprint=NULL 和显式 DEL Redis 活跃键
        ticketService.transition(firstId, TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("node-storm"));
        OpsTicket resolved = ticketService.transition(firstId, TicketStatus.INVESTIGATING, TicketStatus.RESOLVED,
                TransitionPatch.resolved(FaultDomain.DB, "收敛测试完成", "{}"));
        assertThat(resolved.getActiveFingerprint()).isNull();
        assertThat(stormAggregator.hasActiveKey(fingerprint)).isFalse();

        // 终态后再发同一指纹告警，必须能新建第 2 张工单
        CreateTicketResult recreated = ticketService.createOrConvergeTicket(
                "order-service", fingerprint, FaultDomain.DB, Severity.P0, "{\"recreated\":true}");
        createdTicketIds.add(recreated.ticket().getId());
        touchedTicketNos.add(recreated.ticket().getTicketNo());
        assertThat(recreated.deduplicated()).isFalse();
        assertThat(recreated.ticket().getId()).isNotEqualTo(firstId);
    }

    @Test
    void shouldBlockFakeScansByBloomFilterAndPreventHotKeyBreakdownWithRLock() throws Exception {
        // 1. 建一张真实工单（自动注册到 Redisson 布隆过滤器）
        String fp = "bloom-real-" + UUID.randomUUID().toString().substring(0, 8);
        touchedFingerprints.add(fp);
        OpsTicket realTicket = ticketService.createOrConvergeTicket(
                "order-service", fp, FaultDomain.APP, Severity.P1, "{}").ticket();
        createdTicketIds.add(realTicket.getId());
        String realTicketNo = realTicket.getTicketNo();
        touchedTicketNos.add(realTicketNo);

        assertThat(queryCacheService.mightContain(realTicketNo)).isTrue();

        // 2. 模拟 100 次恶意随机不存在工单号扫描，验证 Redisson 布隆过滤器高效拦截
        queryCacheService.resetStats();
        int scanCount = 100;
        for (int i = 0; i < scanCount; i++) {
            String fakeNo = "OPS-FAKE-" + UUID.randomUUID().toString().substring(0, 12);
            assertThatThrownBy(() -> queryCacheService.getByTicketNoSafe(fakeNo))
                    .isInstanceOf(BizException.class)
                    .extracting(ex -> ((BizException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.TICKET_NOT_FOUND);
        }
        CacheStats scanStats = queryCacheService.getStats();
        // 1% 误判率下 100 次扫描几乎全部由布隆拦截（允许至多极小概率假阳性回源并种下 60s 空值缓存）
        assertThat(scanStats.bloomBlockedCount()).isGreaterThanOrEqualTo(95);
        assertThat(scanStats.dbFallbackCount()).isLessThanOrEqualTo(5);

        // 3. 20 线程并发冷读同一真实工单号 -> RLock + Double-Check 保证仅回源 DB 1 次！
        queryCacheService.evictCache(realTicketNo);
        queryCacheService.resetStats();

        int readers = 20;
        ExecutorService pool = Executors.newFixedThreadPool(readers);
        CountDownLatch gate = new CountDownLatch(1);
        try {
            List<Future<OpsTicket>> futures = new ArrayList<>();
            for (int i = 0; i < readers; i++) {
                futures.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    return queryCacheService.getByTicketNoSafe(realTicketNo);
                }));
            }
            gate.countDown();
            for (Future<OpsTicket> f : futures) {
                assertThat(f.get(10, TimeUnit.SECONDS).getTicketNo()).isEqualTo(realTicketNo);
            }
        } finally {
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }

        CacheStats readStats = queryCacheService.getStats();
        assertThat(readStats.dbFallbackCount()).as("RLock + Double-Check 应保证 20 并发冷读仅回源 DB 1 次").isEqualTo(1);
        assertThat(readStats.cacheHitCount()).isEqualTo(readers - 1);

        // 校验 Redis TTL 规范：工单详情缓存必须在 5~10min (300~600s) 区间内
        Long cacheTtl = redisTemplate.getExpire(TicketQueryCacheService.CACHE_KEY_PREFIX + realTicketNo);
        assertThat(cacheTtl).isBetween(250L, 600L);

        // 4. 状态跃迁后验证 Cache-Aside 主动删缓存，再次查询立即读到最新状态 INVESTIGATING
        ticketService.transition(realTicket.getId(), TicketStatus.PENDING, TicketStatus.INVESTIGATING,
                TransitionPatch.investigating("node-cache"));
        OpsTicket refreshed = queryCacheService.getByTicketNoSafe(realTicketNo);
        assertThat(refreshed.getStatus()).isEqualTo(TicketStatus.INVESTIGATING.name());
    }
}
