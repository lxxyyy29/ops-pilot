package com.opspilot.common.exception;

import lombok.Getter;

/**
 * 统一错误码分段：
 * 1xxxx 告警与工单 | 2xxxx RAG知识库 | 3xxxx Agent与HITL | 4xxxx 治理熔断限流 | 5xxxx 靶场与系统
 */
@Getter
public enum ErrorCode {

    SUCCESS("00000", "OK"),

    // 1xxxx Alert & Ticket
    ALERT_INVALID_PARAM("10001", "Invalid alert payload"),
    TICKET_NOT_FOUND("10002", "Ticket not found"),
    TICKET_STATE_CONFLICT("10003", "Concurrent state transition conflict"),
    TICKET_ILLEGAL_TRANSITION("10004", "Illegal ticket state transition"),

    // 2xxxx RAG
    RAG_DOC_DUPLICATED("20001", "Knowledge document already exists"),
    RAG_SEARCH_FAILED("20002", "Hybrid knowledge search failed"),

    // 3xxxx Agent & HITL
    AGENT_TOOL_FORBIDDEN("30001", "Tool is not permitted in current fault domain"),
    AGENT_EVIDENCE_MISSING("30002", "RCA rejected due to missing deterministic evidence"),
    HITL_ACTION_NOT_FOUND("30003", "Approval action not found or ticket mismatch"),
    HITL_ACTION_CONFLICT("30004", "Approval action already processed or expired"),
    HITL_SECURITY_VIOLATION("30005", "Remediation target blocked by defense-in-depth whitelist"),

    // 4xxxx Governance
    GOV_RATE_LIMITED("40001", "LLM capacity rate limited"),
    GOV_CIRCUIT_OPEN("40002", "LLM circuit breaker is open"),

    // 5xxxx System
    SYSTEM_ERROR("50000", "Internal system error");

    private final String code;
    private final String message;

    ErrorCode(String code, String message) {
        this.code = code;
        this.message = message;
    }
}
