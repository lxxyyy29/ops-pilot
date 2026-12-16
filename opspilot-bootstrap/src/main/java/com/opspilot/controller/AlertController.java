package com.opspilot.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.service.AlertIngestService;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.model.Result;
import com.opspilot.common.trace.TraceContext;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 告警接入入口（Phase 2 升级）：
 * POST /api/alerts/ingest -> Redis Lua 活跃收敛 -> RocketMQ 事务消息 Half Message 建单 ->
 * TicketInvestigateConsumer 带崩溃租约消费拉起排障 -> 返回工单与 SSE 订阅地址
 */
@RestController
@RequestMapping("/api/alerts")
public class AlertController {

    private final AlertIngestService alertIngestService;
    private final ObjectMapper objectMapper;
    private final TargetProjectService targetProjectService;

    public AlertController(
            AlertIngestService alertIngestService,
            ObjectMapper objectMapper,
            @Autowired(required = false) TargetProjectService targetProjectService) {
        this.alertIngestService = alertIngestService;
        this.objectMapper = objectMapper;
        this.targetProjectService = targetProjectService;
    }

    public record AlertIngestRequest(
            @NotBlank(message = "serviceName 不能为空") String serviceName,
            @NotBlank(message = "alertFingerprint 不能为空") String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            Map<String, Object> payload,
            Boolean autoInvestigate,
            String projectKey
    ) {
        public AlertIngestRequest(
                String serviceName,
                String alertFingerprint,
                FaultDomain faultDomain,
                Severity severity,
                Map<String, Object> payload,
                Boolean autoInvestigate) {
            this(serviceName, alertFingerprint, faultDomain, severity, payload, autoInvestigate, null);
        }
    }

    @PostMapping("/ingest")
    public Result<Map<String, Object>> ingest(@Valid @RequestBody AlertIngestRequest request) {
        TraceContext.ensureTraceId();
        try {
            Long targetProjectId = null;
            String resolvedProjectKey = null;
            Map<String, Object> enrichedPayload = new LinkedHashMap<>();
            if (request.payload() != null) {
                enrichedPayload.putAll(request.payload());
            }

            if (request.projectKey() != null && !request.projectKey().isBlank() && targetProjectService != null) {
                ProjectProfileDto profile = targetProjectService.getProjectByKey(request.projectKey().trim());
                targetProjectId = profile.id();
                resolvedProjectKey = profile.projectKey();
                enrichedPayload.putIfAbsent("triggerSource", "ALERT_WEBHOOK");
                enrichedPayload.putIfAbsent("targetProjectId", profile.id());
                enrichedPayload.putIfAbsent("projectKey", profile.projectKey());
                enrichedPayload.putIfAbsent("displayName", profile.displayName());
                enrichedPayload.putIfAbsent("projectType", profile.projectType());
            }

            String payloadJson = serializePayload(enrichedPayload);
            boolean triggerInvestigateMq = !Boolean.FALSE.equals(request.autoInvestigate());

            CreateTicketResult created = alertIngestService.ingestAlert(
                    request.serviceName(),
                    request.alertFingerprint(),
                    request.faultDomain() != null ? request.faultDomain() : FaultDomain.UNKNOWN,
                    request.severity() != null ? request.severity() : Severity.P1,
                    payloadJson,
                    triggerInvestigateMq,
                    targetProjectId
            );

            OpsTicket ticket = created.ticket();
            TraceContext.bindTicket(ticket.getId(), ticket.getTicketNo());

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("ticketId", ticket.getId());
            data.put("ticketNo", ticket.getTicketNo());
            data.put("status", ticket.getStatus());
            data.put("deduplicated", created.deduplicated());
            data.put("alertCount", ticket.getAlertCount());
            data.put("targetProjectId", ticket.getTargetProjectId());
            if (resolvedProjectKey != null) {
                data.put("projectKey", resolvedProjectKey);
            }
            data.put("streamUrl", "/api/tickets/" + ticket.getId() + "/stream");
            return Result.ok(data);
        } finally {
            TraceContext.clear();
        }
    }

    private String serializePayload(Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            return "{}";
        }
    }
}
