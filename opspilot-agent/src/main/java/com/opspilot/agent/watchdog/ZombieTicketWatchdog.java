package com.opspilot.agent.watchdog;

import com.opspilot.agent.hitl.HitlActionService;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketAction;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.TicketStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 僵尸工单心跳巡检与 HITL 过期兜底看门狗（对齐设计基线 §5.3）：
 * 1. 每 60s 扫描处于运行态（INVESTIGATING / EXECUTING / VERIFYING）且 heartbeat_time 超过 3 分钟未刷新的僵尸工单，
 *    通过 CAS 转 MANUAL_REQUIRED 并释放 active_fingerprint，彻底杜绝节点宕机导致的永久卡死工单。
 * 2. 顺带扫表兜底已超过 expire_time 仍为 WAITING 的 HITL 审批单，防止 MQ 异常丢延时消息导致工单长期滞留。
 */
@Component
public class ZombieTicketWatchdog {

    private static final Logger log = LoggerFactory.getLogger(ZombieTicketWatchdog.class);

    private final TicketStateMachineService ticketService;
    private final HitlActionService hitlActionService;
    private final Duration zombieTimeout;

    public ZombieTicketWatchdog(
            TicketStateMachineService ticketService,
            HitlActionService hitlActionService,
            @Value("${opspilot.watchdog.zombie-timeout-seconds:180}") long zombieTimeoutSeconds) {
        this.ticketService = ticketService;
        this.hitlActionService = hitlActionService;
        this.zombieTimeout = Duration.ofSeconds(Math.max(10L, zombieTimeoutSeconds));
    }

    public record SweepReport(int rescuedZombieTickets, int expiredHitlActions) {
    }

    @Scheduled(fixedDelayString = "${opspilot.watchdog.interval-ms:60000}", initialDelayString = "60000")
    public void scheduledSweep() {
        SweepReport report = sweepNow(zombieTimeout);
        if (report.rescuedZombieTickets() > 0 || report.expiredHitlActions() > 0) {
            log.warn("ZombieTicketWatchdog 巡检完成: rescuedZombies={}, expiredHitlActions={}",
                    report.rescuedZombieTickets(), report.expiredHitlActions());
        }
    }

    /**
     * 可直接由集成测试触发的确定性单次巡检入口
     */
    public SweepReport sweepNow(Duration customZombieTimeout) {
        Duration effectiveTimeout = customZombieTimeout != null ? customZombieTimeout : zombieTimeout;
        LocalDateTime threshold = LocalDateTime.now().minus(effectiveTimeout);

        int rescued = 0;
        List<OpsTicket> zombies = ticketService.findZombieTickets(threshold, 50);
        for (OpsTicket zombie : zombies) {
            try {
                TicketStatus currentStatus = TicketStatus.valueOf(zombie.getStatus());
                ticketService.transition(
                        zombie.getId(),
                        currentStatus,
                        TicketStatus.MANUAL_REQUIRED,
                        TransitionPatch.terminal(null, "Node crashed / heartbeat timeout (Watchdog 自动转人工)")
                );
                rescued++;
                log.warn("Watchdog 已清理僵尸工单: ticketId={}, ticketNo={}, oldStatus={}, lastHeartbeat={}",
                        zombie.getId(), zombie.getTicketNo(), zombie.getStatus(), zombie.getHeartbeatTime());
            } catch (Exception ex) {
                log.debug("Watchdog 跳过并发已变更工单: ticketId={}, msg={}", zombie.getId(), ex.getMessage());
            }
        }

        int expiredActions = 0;
        List<OpsTicketAction> expiredList = hitlActionService.findExpiredWaitingActions(50);
        for (OpsTicketAction action : expiredList) {
            if (hitlActionService.handleApprovalTimeout(action.getId(), action.getTicketId())) {
                expiredActions++;
            }
        }

        return new SweepReport(rescued, expiredActions);
    }
}
