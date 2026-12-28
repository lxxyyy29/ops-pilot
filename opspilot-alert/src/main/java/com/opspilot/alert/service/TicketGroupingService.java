package com.opspilot.alert.service;

import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 工单告警合并解释服务（纯确定性推导，不加表、不改合并逻辑、不调用 LLM）。
 * 输出严格白名单字段，绝不返回 alertPayload / evidenceSnapshot / alertFingerprint / activeFingerprint 原文。
 */
@Service
public class TicketGroupingService {

    static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final OpsTicketMapper opsTicketMapper;
    private final TicketQueryCacheService ticketQueryCacheService;

    @Autowired
    public TicketGroupingService(
            OpsTicketMapper opsTicketMapper,
            @Autowired(required = false) TicketQueryCacheService ticketQueryCacheService) {
        this.opsTicketMapper = opsTicketMapper;
        this.ticketQueryCacheService = ticketQueryCacheService;
    }

    /**
     * 对外安全视图：严格 8 个白名单字段。
     */
    public record TicketGroupingView(
            String ticketNo,
            int alertCount,
            int mergedCount,
            LocalDateTime firstFiredAt,
            LocalDateTime lastFiredAt,
            boolean stillActive,
            String explanation,
            List<String> reasons
    ) {
    }

    public TicketGroupingView getGrouping(String ticketNo) {
        OpsTicket ticket = loadTarget(ticketNo);
        return explainGrouping(ticket);
    }

    /**
     * 纯函数：仅基于工单已有字段推导「为什么只建了这一张单」的人话解释。
     */
    public static TicketGroupingView explainGrouping(OpsTicket ticket) {
        if (ticket == null) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在");
        }

        int alertCount = normalizeAlertCount(ticket.getAlertCount());
        int mergedCount = Math.max(alertCount - 1, 0);
        LocalDateTime firstFiredAt = ticket.getCreateTime();
        LocalDateTime lastFiredAt = resolveLastFiredAt(ticket);
        boolean stillActive = !isTerminalStatus(ticket.getStatus());
        boolean hasActiveMarker = normalize(ticket.getActiveFingerprint()) != null;

        String explanation;
        List<String> reasons = new ArrayList<>(4);

        if (alertCount > 1) {
            explanation = "同一种故障前后触发了 " + alertCount + " 次，系统只保留了这一张单，避免同类告警刷屏。";
            reasons.add("共收到 " + alertCount + " 次同一种故障告警，额外合并了 " + mergedCount + " 次");
        } else {
            explanation = "这张单目前只收到 1 次告警，没有合并其他告警。";
            reasons.add("目前只收到 1 次告警，没有合并其他告警");
        }

        String timeReason = formatTimeReason(alertCount > 1, firstFiredAt, lastFiredAt);
        if (timeReason != null) {
            reasons.add(timeReason);
        }

        if (stillActive) {
            reasons.add("这张单还没结束，期间同一种故障再来会继续合并进来，不会新建");
            if (hasActiveMarker) {
                reasons.add("当前处于持续合并保护中，不会因为同一种故障再新建重复工单");
            }
        } else {
            reasons.add("这张单已结束，一般告警再来会新建一张；项目巡检/手动诊断在结束后 10 分钟内可能合并复用这张");
            if (hasActiveMarker) {
                reasons.add("当前记录仍保留活跃合并状态，如后续出现异常复用请核查工单状态");
            }
        }

        return new TicketGroupingView(
                ticket.getTicketNo(),
                alertCount,
                mergedCount,
                firstFiredAt,
                lastFiredAt,
                stillActive,
                explanation,
                List.copyOf(reasons)
        );
    }

    static int normalizeAlertCount(Integer raw) {
        if (raw == null || raw < 1) {
            return 1;
        }
        return raw;
    }

    static LocalDateTime resolveLastFiredAt(OpsTicket ticket) {
        if (ticket.getLastFiredAt() != null) {
            return ticket.getLastFiredAt();
        }
        if (ticket.getUpdateTime() != null) {
            return ticket.getUpdateTime();
        }
        return ticket.getCreateTime();
    }

    static boolean isTerminalStatus(String rawStatus) {
        String normalized = normalize(rawStatus);
        if (normalized == null) {
            return false;
        }
        try {
            return TicketStatus.valueOf(normalized).isTerminal();
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static String formatTimeReason(boolean merged, LocalDateTime firstFiredAt, LocalDateTime lastFiredAt) {
        if (firstFiredAt != null && lastFiredAt != null) {
            if (merged) {
                return "首次触发：" + TIME_FMT.format(firstFiredAt) + "；最近触发：" + TIME_FMT.format(lastFiredAt);
            }
            return "触发时间：" + TIME_FMT.format(firstFiredAt);
        }
        if (firstFiredAt != null) {
            return "首次触发：" + TIME_FMT.format(firstFiredAt);
        }
        if (lastFiredAt != null) {
            return "最近触发：" + TIME_FMT.format(lastFiredAt);
        }
        return null;
    }

    private OpsTicket loadTarget(String ticketNo) {
        if (ticketQueryCacheService != null) {
            return ticketQueryCacheService.getByTicketNoSafe(ticketNo);
        }
        String normalized = normalize(ticketNo);
        if (normalized == null) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单号不能为空");
        }
        OpsTicket ticket = opsTicketMapper.selectByTicketNo(normalized);
        if (ticket == null) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: ticketNo=" + normalized);
        }
        return ticket;
    }

    private static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
