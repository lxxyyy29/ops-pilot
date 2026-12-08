package com.opspilot.common.enums;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TicketStatusTest {

    @Test
    void shouldAllowValidStateTransitions() {
        assertTrue(TicketStatus.PENDING.canTransitionTo(TicketStatus.INVESTIGATING));
        assertTrue(TicketStatus.INVESTIGATING.canTransitionTo(TicketStatus.PENDING_APPROVAL));
        assertTrue(TicketStatus.PENDING_APPROVAL.canTransitionTo(TicketStatus.EXECUTING));
        assertTrue(TicketStatus.PENDING_APPROVAL.canTransitionTo(TicketStatus.TIMEOUT_CLOSED));
        assertTrue(TicketStatus.EXECUTING.canTransitionTo(TicketStatus.VERIFYING));
        assertTrue(TicketStatus.VERIFYING.canTransitionTo(TicketStatus.RESOLVED));
        assertTrue(TicketStatus.VERIFYING.canTransitionTo(TicketStatus.INVESTIGATING));
    }

    @Test
    void shouldBlockIllegalAndTerminalTransitions() {
        assertFalse(TicketStatus.PENDING.canTransitionTo(TicketStatus.EXECUTING));
        assertFalse(TicketStatus.PENDING.canTransitionTo(TicketStatus.RESOLVED));
        assertFalse(TicketStatus.RESOLVED.canTransitionTo(TicketStatus.INVESTIGATING));
        assertFalse(TicketStatus.TIMEOUT_CLOSED.canTransitionTo(TicketStatus.EXECUTING));
        assertFalse(TicketStatus.EXEC_FAILED.canTransitionTo(TicketStatus.RESOLVED));
    }
}
