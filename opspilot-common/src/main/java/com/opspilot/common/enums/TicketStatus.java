package com.opspilot.common.enums;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 工单状态枚举及合法跃迁矩阵（严格对齐设计基线 §5.2）
 */
public enum TicketStatus {

    PENDING(false),
    INVESTIGATING(false),
    PENDING_APPROVAL(false),
    EXECUTING(false),
    VERIFYING(false),

    RESOLVED(true),
    DEGRADED_DONE(true),
    REJECTED(true),
    TIMEOUT_CLOSED(true),
    FAILED(true),
    EXEC_FAILED(true),
    MANUAL_REQUIRED(true);

    private static final Map<TicketStatus, Set<TicketStatus>> ALLOWED_TRANSITIONS = new EnumMap<>(TicketStatus.class);

    static {
        ALLOWED_TRANSITIONS.put(PENDING, EnumSet.of(INVESTIGATING));
        ALLOWED_TRANSITIONS.put(INVESTIGATING, EnumSet.of(
                RESOLVED, DEGRADED_DONE, PENDING_APPROVAL, FAILED, MANUAL_REQUIRED));
        ALLOWED_TRANSITIONS.put(PENDING_APPROVAL, EnumSet.of(
                EXECUTING, REJECTED, TIMEOUT_CLOSED));
        ALLOWED_TRANSITIONS.put(EXECUTING, EnumSet.of(
                VERIFYING, EXEC_FAILED, MANUAL_REQUIRED));
        ALLOWED_TRANSITIONS.put(VERIFYING, EnumSet.of(
                RESOLVED, INVESTIGATING, MANUAL_REQUIRED));

        for (TicketStatus status : values()) {
            if (status.terminal) {
                ALLOWED_TRANSITIONS.put(status, EnumSet.noneOf(TicketStatus.class));
            }
        }
    }

    private final boolean terminal;

    TicketStatus(boolean terminal) {
        this.terminal = terminal;
    }

    public boolean isTerminal() {
        return terminal;
    }

    public boolean canTransitionTo(TicketStatus target) {
        if (target == null) {
            return false;
        }
        return ALLOWED_TRANSITIONS.getOrDefault(this, Set.of()).contains(target);
    }

    public Set<TicketStatus> allowedTargets() {
        return EnumSet.copyOf(ALLOWED_TRANSITIONS.getOrDefault(this, EnumSet.noneOf(TicketStatus.class)));
    }
}
