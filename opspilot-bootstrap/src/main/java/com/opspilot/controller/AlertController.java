package com.opspilot.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.orchestrator.InvestigationOrchestrator;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.model.Result;
import com.opspilot.common.trace.TraceContext;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 告警接入入口（Phase 1 最小纵向切片）：
 * POST /api/alerts/ingest -> 条件唯一键建单/收敛 -> 异步拉起多智能体取证排障 -> 返回 SSE 订阅地址
 */
@RestController
@RequestMapping("/api/alerts")
public class AlertController {

    private final TicketStateMachineService ticketService;
    private final InvestigationOrchestrator orchestrator;
    private final ObjectMapper objectMapper;

    public AlertController(
            TicketStateMachineService ticketService,
            InvestigationOrchestrator orchestrator,
            ObjectMapper objectMapper) {
        this.ticketService = ticketService;
        this.orchestrator = orchestrator;
        this.objectMapper = objectMapper;
    }

    public record AlertIngestRequest(
            @NotBlank(message = "serviceName 不能为空") String serviceName,
            @NotBlank(message = "alertFingerprint 不能为空") String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            Map<String, Object> payload,
            Boolean autoInvestigate
    ) {
    }

    @PostMapping("/ingest")
    public Result<Map<String, Object>> ingest(@Valid @RequestBody AlertIngestRequest request) {
        TraceContext.ensureTraceId();
        try {
            String payloadJson = serializePayload(request.payload());
            CreateTicketResult created = ticketService.createOrConvergeTicket(
                    request.serviceName(),
                    request.alertFingerprint(),
                    request.faultDomain() != null ? request.faultDomain() : FaultDomain.UNKNOWN,
                    request.severity() != null ? request.severity() : Severity.P1,
                    payloadJson
            );

            OpsTicket ticket = created.ticket();
            TraceContext.bindTicket(ticket.getId(), ticket.getTicketNo());

            boolean shouldInvestigate = !created.deduplicated()
                    && !Boolean.FALSE.equals(request.autoInvestigate());
            if (shouldInvestigate) {
                orchestrator.investigateAsync(ticket.getId());
            }

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("ticketId", ticket.getId());
            data.put("ticketNo", ticket.getTicketNo());
            data.put("status", ticket.getStatus());
            data.put("deduplicated", created.deduplicated());
            data.put("alertCount", ticket.getAlertCount());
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
