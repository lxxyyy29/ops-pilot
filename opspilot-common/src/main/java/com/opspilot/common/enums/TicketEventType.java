package com.opspilot.common.enums;

/**
 * SSE 实时流与 ops_ticket_event 落盘事件类型
 */
public enum TicketEventType {
    STATE_CHANGE("state_change"),
    RAG_HIT("rag_hit"),
    TOOL_CALL("tool_call"),
    TOOL_RESULT("tool_result"),
    THOUGHT("thought"),
    RCA_REPORT("rca_report"),
    HITL_CARD("hitl_card"),
    VERIFY_RESULT("verify_result"),
    ERROR("error"),
    DONE("done");

    private final String code;

    TicketEventType(String code) {
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
