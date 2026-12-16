package com.opspilot.alert.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsAuditLog;
import com.opspilot.alert.mapper.OpsAuditLogMapper;
import com.opspilot.common.enums.StepType;
import com.opspilot.common.trace.TraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 全链路轨迹与 Token 成本审计落盘服务（ops_audit_log）：
 * 供双切面洋葱拦截链与 RAG 编排统一记录 LLM / TOOL / RAG / HITL / CIRCUIT 步骤审计。
 */
@Service
public class AuditLogService {

    private static final Logger log = LoggerFactory.getLogger(AuditLogService.class);

    private final OpsAuditLogMapper auditLogMapper;
    private final ObjectMapper objectMapper;

    public AuditLogService(OpsAuditLogMapper auditLogMapper, ObjectMapper objectMapper) {
        this.auditLogMapper = auditLogMapper;
        this.objectMapper = objectMapper;
    }

    public void record(
            Long ticketId,
            String traceId,
            String agentName,
            int stepNo,
            StepType stepType,
            int promptTokens,
            int completionTokens,
            Object detail,
            long costMs) {
        if (ticketId == null) {
            return;
        }
        try {
            OpsAuditLog entry = new OpsAuditLog();
            entry.setTicketId(ticketId);
            String resolvedTrace = (traceId != null && !traceId.isBlank())
                    ? traceId
                    : TraceContext.getTraceId();
            entry.setTraceId(resolvedTrace != null && !resolvedTrace.isBlank() ? resolvedTrace : "NO_TRACE");
            entry.setAgentName(truncate(agentName != null ? agentName : "Agent", 32));
            entry.setStepNo(Math.max(0, stepNo));
            entry.setStepType(stepType != null ? stepType.name() : StepType.STATE.name());
            entry.setPromptTokens(Math.max(0, promptTokens));
            entry.setCompletionTokens(Math.max(0, completionTokens));
            entry.setDetailJson(toSafeJson(detail));
            entry.setCostMs(Math.max(0L, costMs));
            entry.setCreateTime(LocalDateTime.now());
            auditLogMapper.insert(entry);
        } catch (Exception ex) {
            log.warn("写入 ops_audit_log 失败（不阻塞排障主链路）: ticketId={}, stepType={}, err={}",
                    ticketId, stepType, ex.getMessage());
        }
    }

    public List<OpsAuditLog> listByTicketId(Long ticketId) {
        return auditLogMapper.selectByTicketId(ticketId);
    }

    private String toSafeJson(Object detail) {
        if (detail == null) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(detail);
        } catch (JsonProcessingException ex) {
            return "{\"raw\":\"serialize_failed\"}";
        }
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen);
    }
}
