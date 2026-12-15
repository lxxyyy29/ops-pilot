package com.opspilot.common.enums;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class TicketStatusTransitionTest {

    @Test
    void shouldAllowValidStateTransitions() {
        assertThat(TicketStatus.PENDING.canTransitionTo(TicketStatus.INVESTIGATING)).isTrue();
        assertThat(TicketStatus.INVESTIGATING.canTransitionTo(TicketStatus.RESOLVED)).isTrue();
        assertThat(TicketStatus.INVESTIGATING.canTransitionTo(TicketStatus.DEGRADED_DONE)).isTrue();
        assertThat(TicketStatus.INVESTIGATING.canTransitionTo(TicketStatus.PENDING_APPROVAL)).isTrue();
        assertThat(TicketStatus.INVESTIGATING.canTransitionTo(TicketStatus.MANUAL_REQUIRED)).isTrue();

        assertThat(TicketStatus.PENDING_APPROVAL.canTransitionTo(TicketStatus.EXECUTING)).isTrue();
        assertThat(TicketStatus.PENDING_APPROVAL.canTransitionTo(TicketStatus.REJECTED)).isTrue();
        assertThat(TicketStatus.PENDING_APPROVAL.canTransitionTo(TicketStatus.TIMEOUT_CLOSED)).isTrue();

        // 对齐 Phase 1 纠偏项：EXECUTING 允许因 Watchdog 超时跃迁至 MANUAL_REQUIRED
        assertThat(TicketStatus.EXECUTING.canTransitionTo(TicketStatus.VERIFYING)).isTrue();
        assertThat(TicketStatus.EXECUTING.canTransitionTo(TicketStatus.EXEC_FAILED)).isTrue();
        assertThat(TicketStatus.EXECUTING.canTransitionTo(TicketStatus.MANUAL_REQUIRED)).isTrue();

        assertThat(TicketStatus.VERIFYING.canTransitionTo(TicketStatus.RESOLVED)).isTrue();
        assertThat(TicketStatus.VERIFYING.canTransitionTo(TicketStatus.INVESTIGATING)).isTrue();
        assertThat(TicketStatus.VERIFYING.canTransitionTo(TicketStatus.MANUAL_REQUIRED)).isTrue();
    }

    @Test
    void shouldRejectIllegalAndTerminalTransitions() {
        assertThat(TicketStatus.PENDING.canTransitionTo(TicketStatus.RESOLVED)).isFalse();
        assertThat(TicketStatus.PENDING.canTransitionTo(TicketStatus.EXECUTING)).isFalse();
        assertThat(TicketStatus.INVESTIGATING.canTransitionTo(TicketStatus.EXECUTING)).isFalse();
        assertThat(TicketStatus.PENDING_APPROVAL.canTransitionTo(TicketStatus.RESOLVED)).isFalse();

        // 所有终态不允许再跃迁到任何状态
        for (TicketStatus status : TicketStatus.values()) {
            if (status.isTerminal()) {
                for (TicketStatus target : TicketStatus.values()) {
                    assertThat(status.canTransitionTo(target))
                            .as("终态 %s 不应跃迁到 %s", status, target)
                            .isFalse();
                }
            }
        }
    }
}
