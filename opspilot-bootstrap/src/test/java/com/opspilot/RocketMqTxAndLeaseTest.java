package com.opspilot;

import com.opspilot.agent.llm.LlmClient;
import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.agent.llm.LlmClient.ToolCallRequest;
import com.opspilot.agent.mq.TicketInvestigateConsumer;
import com.opspilot.alert.dedup.AlertStormAggregator;
import com.opspilot.alert.entity.OpsMqIdempotent;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mq.AlertTransactionListener;
import com.opspilot.alert.mq.MqIdempotentLeaseService;
import com.opspilot.alert.mq.MqIdempotentLeaseService.LeaseAcquireResult;
import com.opspilot.alert.mq.MqIdempotentLeaseService.LeaseDecision;
import com.opspilot.alert.service.AlertIngestService;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.mq.AlertInvestigateMessage;
import org.apache.rocketmq.spring.core.RocketMQLocalTransactionState;
import org.apache.rocketmq.spring.support.RocketMQHeaders;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.annotation.DirtiesContext;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/**
 * Phase 2.2 真实 RocketMQ 5.x + MySQL 8.0 集成测试：
 * 1. ops_mq_idempotent 崩溃租约：未过期防重、宕机过期后 10 并发仅 1 接管、防旧节点假死 ABA 误标完成、已完成幂等 ACK
 * 2. AlertTransactionListener 事务回查（存在 COMMIT / 不存在 ROLLBACK）
 * 3. 真实 RocketMQ Half Message 事务建单 -> Broker 投递 -> TicketInvestigateConsumer 带租约消费 -> 排障落 RESOLVED + 幂等表 status=1
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RocketMqTxAndLeaseTest {

    @Autowired
    private MqIdempotentLeaseService leaseService;

    @Autowired
    private AlertTransactionListener transactionListener;

    @Autowired
    private AlertIngestService alertIngestService;

    @Autowired
    private TicketStateMachineService ticketService;

    @Autowired
    private TicketInvestigateConsumer investigateConsumer;

    @Autowired
    private AlertStormAggregator stormAggregator;

    @Autowired
    @Qualifier("opspilotJdbcTemplate")
    private JdbcTemplate opspilotJdbcTemplate;

    @MockBean
    private LlmClient llmClient;

    private final List<Long> createdTicketIds = new ArrayList<>();
    private final List<String> createdBizKeys = new ArrayList<>();
    private final List<String> touchedFingerprints = new ArrayList<>();

    @AfterEach
    void cleanup() {
        for (String fp : touchedFingerprints) {
            stormAggregator.releaseActiveFingerprint(fp);
        }
        for (String bizKey : createdBizKeys) {
            opspilotJdbcTemplate.update("DELETE FROM ops_mq_idempotent WHERE biz_key = ?", bizKey);
        }
        for (Long ticketId : createdTicketIds) {
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket_event WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket WHERE id = ?", ticketId);
        }
        createdTicketIds.clear();
        createdBizKeys.clear();
        touchedFingerprints.clear();
    }

    @Test
    void shouldTakeOverExpiredCrashLeaseConcurrentlyAndPreventAba() throws Exception {
        String bizKey = "ALERT_INVESTIGATE:OPS-CRASH-" + UUID.randomUUID().toString().substring(0, 8);
        createdBizKeys.add(bizKey);

        // 1. 节点 A 首次抢占租约成功（lock_owner 格式为 instanceId:attemptUuid）
        LeaseAcquireResult first = leaseService.tryAcquireLease(bizKey, Duration.ofSeconds(60));
        assertThat(first.decision()).isEqualTo(LeaseDecision.ACQUIRED);
        assertThat(first.takenOverExpiredLease()).isFalse();
        assertThat(first.lockOwner()).contains(":");

        // 2. 租约未过期时，节点 B 来抢必须返回 IN_PROGRESS_BY_OTHER
        LeaseAcquireResult blocked = leaseService.tryAcquireLease(bizKey, Duration.ofSeconds(60));
        assertThat(blocked.decision()).isEqualTo(LeaseDecision.IN_PROGRESS_BY_OTHER);

        // 3. 模拟节点 A 突然崩溃宕机：将数据库中该行租约时间拨回 10 秒前（已过期）
        opspilotJdbcTemplate.update(
                "UPDATE ops_mq_idempotent SET lease_expire_time = DATE_SUB(NOW(3), INTERVAL 10 SECOND) WHERE biz_key = ?",
                bizKey
        );

        // 4. 10 个恢复节点同时抢占过期租约 -> 单行 CAS 保证有且仅有 1 个节点接管成功！
        int contenders = 10;
        ExecutorService pool = Executors.newFixedThreadPool(contenders);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger(0);
        AtomicInteger rejected = new AtomicInteger(0);
        AtomicReference<String> winnerOwner = new AtomicReference<>();

        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < contenders; i++) {
                futures.add(pool.submit(() -> {
                    gate.await(5, TimeUnit.SECONDS);
                    LeaseAcquireResult res = leaseService.tryAcquireLease(bizKey, Duration.ofSeconds(60));
                    if (res.decision() == LeaseDecision.ACQUIRED && res.takenOverExpiredLease()) {
                        winners.incrementAndGet();
                        winnerOwner.set(res.lockOwner());
                    } else if (res.decision() == LeaseDecision.IN_PROGRESS_BY_OTHER) {
                        rejected.incrementAndGet();
                    }
                    return null;
                }));
            }
            gate.countDown();
            for (Future<Void> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }

        assertThat(winners.get()).isEqualTo(1);
        assertThat(rejected.get()).isEqualTo(contenders - 1);
        assertThat(winnerOwner.get()).isNotEqualTo(first.lockOwner());

        // 5. 防 ABA：假死的旧节点 A 突然醒来试图 markCompleted 必须失败！
        assertThat(leaseService.markCompleted(bizKey, first.lockOwner())).isFalse();

        // 6. 真正的新接管者 markCompleted 成功 -> 后续所有重投消息均命中 ALREADY_COMPLETED
        assertThat(leaseService.markCompleted(bizKey, winnerOwner.get())).isTrue();
        LeaseAcquireResult duplicate = leaseService.tryAcquireLease(bizKey, Duration.ofSeconds(60));
        assertThat(duplicate.decision()).isEqualTo(LeaseDecision.ALREADY_COMPLETED);
    }

    @Test
    void shouldResolveTransactionCheckFromMysqlTicketExistence() {
        String fp = "tx-check-" + UUID.randomUUID().toString().substring(0, 8);
        touchedFingerprints.add(fp);
        CreateTicketResult created = alertIngestService.ingestAlert(
                "order-service", fp, FaultDomain.DB, Severity.P1, "{}", false);
        createdTicketIds.add(created.ticket().getId());

        Message<String> existingMsg = MessageBuilder.withPayload("{\"ticketNo\":\"" + created.ticket().getTicketNo() + "\"}")
                .setHeader(RocketMQHeaders.KEYS, created.ticket().getTicketNo())
                .build();
        assertThat(transactionListener.checkLocalTransaction(existingMsg))
                .isEqualTo(RocketMQLocalTransactionState.COMMIT);

        Message<String> ghostMsg = MessageBuilder.withPayload("{\"ticketNo\":\"OPS-GHOST-999999\"}")
                .setHeader(RocketMQHeaders.KEYS, "OPS-GHOST-999999")
                .build();
        assertThat(transactionListener.checkLocalTransaction(ghostMsg))
                .isEqualTo(RocketMQLocalTransactionState.ROLLBACK);
    }

    @Test
    void shouldDeliverTransactionMessageViaRealRocketMqAndCompleteIdempotently() throws Exception {
        when(llmClient.chat(anyList(), anyList()))
                .thenReturn(new LlmResponse(
                        "先拉取连接池状态。",
                        List.of(new ToolCallRequest("tc_rmq_1", "getHikariPoolMetrics", "{}")),
                        100, 30, 20
                ))
                .thenReturn(new LlmResponse(
                        "【核心根因】依据 [EV-1] 连接池当前指标正常，本次由 RocketMQ 事务消息驱动排障闭环验证通过。",
                        List.of(),
                        180, 50, 25
                ));

        String fp = "rmq-tx-e2e-" + UUID.randomUUID().toString().substring(0, 8);
        touchedFingerprints.add(fp);

        // 真实发送 RocketMQ Half Message -> 本地事务落 ops_ticket -> COMMIT -> Broker 投递 -> Consumer 消费排障
        CreateTicketResult created = alertIngestService.ingestAlert(
                "order-service", fp, FaultDomain.DB, Severity.P0, "{\"source\":\"rocketmq-e2e\"}", true);
        OpsTicket ticket = created.ticket();
        createdTicketIds.add(ticket.getId());
        String bizKey = "ALERT_INVESTIGATE:" + ticket.getTicketNo();
        createdBizKeys.add(bizKey);

        assertThat(created.deduplicated()).isFalse();

        // 等待真实 RocketMQ Consumer 消费完成并推进工单至 RESOLVED（最长 20 秒）
        OpsTicket finalTicket = awaitResolved(ticket.getId(), 20_000);
        assertThat(finalTicket.getStatus()).isEqualTo("RESOLVED");
        assertThat(finalTicket.getActiveFingerprint()).isNull();
        assertThat(finalTicket.getRcaSummary()).contains("[EV-1]");

        // 校验 ops_mq_idempotent 已落盘且 status == 1（已完成）
        OpsMqIdempotent leaseRecord = awaitLeaseCompleted(bizKey, 5_000);
        assertThat(leaseRecord).isNotNull();
        assertThat(leaseRecord.getStatus()).isEqualTo(OpsMqIdempotent.STATUS_COMPLETED);
        assertThat(leaseRecord.getLockOwner()).contains(":");

        // 模拟 RocketMQ 重复投递同一消息 -> 幂等拦截直接 ACK，版本号绝不再涨
        int versionBeforeReplay = finalTicket.getVersion();
        investigateConsumer.onMessage(new AlertInvestigateMessage(
                ticket.getTicketNo(), "order-service", fp, "DB", "P0", "replay-trace"));
        assertThat(ticketService.getById(ticket.getId()).getVersion()).isEqualTo(versionBeforeReplay);
    }

    private OpsTicket awaitResolved(Long ticketId, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        OpsTicket latest = ticketService.getById(ticketId);
        while (System.currentTimeMillis() < deadline) {
            latest = ticketService.getById(ticketId);
            if ("RESOLVED".equals(latest.getStatus()) || "FAILED".equals(latest.getStatus())) {
                return latest;
            }
            Thread.sleep(300);
        }
        return latest;
    }

    private OpsMqIdempotent awaitLeaseCompleted(String bizKey, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        OpsMqIdempotent record = leaseService.findByBizKey(bizKey);
        while (System.currentTimeMillis() < deadline) {
            record = leaseService.findByBizKey(bizKey);
            if (record != null && Integer.valueOf(OpsMqIdempotent.STATUS_COMPLETED).equals(record.getStatus())) {
                return record;
            }
            Thread.sleep(200);
        }
        return record;
    }
}
