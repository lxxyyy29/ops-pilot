package com.opspilot.common.enums;

import java.util.EnumSet;
import java.util.Set;

/**
 * 排障工单状态枚举（内聚合法状态跃迁矩阵，防止非法跨态跳转）
 */
public enum TicketStatus {

    PENDING(false),
    INVESTIGATING(false),
    PENDING_APPROVAL(false),
    EXECUTING(false),
    VERIFYING(false),

    // 终态：进入终态时必须置 ops_ticket.active_fingerprint = NULL 并清理 Redis 活跃告警键
    RESOLVED(true),
    DEGRADED_DONE(true),
    REJECTED(true),
    TIMEOUT_CLOSED(true),
    FAILED(true),
    EXEC_FAILED(true),
    MANUAL_REQUIRED(true);

    private final boolean terminal;

    TicketStatus(boolean terminal) {
        this.terminal = terminal;
    }

    public boolean isTerminal() {
        return terminal;
    }

    /**
     * 确定性状态跃迁矩阵校验
     */
    public boolean canTransitionTo(TicketStatus target) {
        if (target == null || this.terminal) {
            return false;
        }
        return allowedTargets().contains(target);
    }

    public Set<TicketStatus> allowedTargets() {
        return switch (this) {
            case PENDING -> EnumSet.of(INVESTIGATING);
            case INVESTIGATING -> EnumSet.of(RESOLVED, DEGRADED_DONE, PENDING_APPROVAL, FAILED, MANUAL_REQUIRED);
            case PENDING_APPROVAL -> EnumSet.of(EXECUTING, REJECTED, TIMEOUT_CLOSED);
            case EXECUTING -> EnumSet.of(VERIFYING, EXEC_FAILED, MANUAL_REQUIRED);
            case VERIFYING -> EnumSet.of(RESOLVED, INVESTIGATING, MANUAL_REQUIRED);
            default -> EnumSet.noneOf(TicketStatus.class);
        };
    }
}
