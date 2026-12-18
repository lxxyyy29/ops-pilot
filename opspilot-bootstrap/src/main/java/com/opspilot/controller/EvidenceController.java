package com.opspilot.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsSignal;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.mapper.OpsSignalMapper;
import com.opspilot.common.model.Result;
import com.opspilot.sse.SseTicketEventPublisher;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 只读证据 API：给外部 AI agent（Claude/Gemini/反重力等）供可信故障证据。
 * 只读、VIEWER 可访问；不暴露 alertPayload 原文与内部指纹，避免敏感信息外泄。
 */
@RestController
@RequestMapping("/api/evidence")
public class EvidenceController {

    private final TicketQueryCacheService ticketQueryCacheService;
    private final SseTicketEventPublisher ssePublisher;
    private final OpsSignalMapper signalMapper;
    private final ObjectMapper objectMapper;

    public EvidenceController(TicketQueryCacheService ticketQueryCacheService,
                              SseTicketEventPublisher ssePublisher,
                              OpsSignalMapper signalMapper,
                              ObjectMapper objectMapper) {
        this.ticketQueryCacheService = ticketQueryCacheService;
        this.ssePublisher = ssePublisher;
        this.signalMapper = signalMapper;
        this.objectMapper = objectMapper;
    }

    public record EvidenceBundle(String ticketNo, String serviceName, String faultDomain,
                                 String severity, String status, String rcaSummary,
                                 JsonNode rcaVerdict, String evidenceSnapshot,
                                 List<EventView> events, List<SignalView> signals,
                                 LocalDateTime updateTime) {}

    public record EventView(Long id, String eventType, String agentName,
                            JsonNode payload, LocalDateTime createTime) {}

    /** 已关联到本工单的通用接入信号（不带内部指纹）。 */
    public record SignalView(Long id, String source, String severity, String message,
                             String signalTime, JsonNode attributes, LocalDateTime createTime) {}

    @GetMapping("/tickets/{ticketNo}")
    public Result<EvidenceBundle> evidence(@PathVariable String ticketNo) {
        OpsTicket t = ticketQueryCacheService.getByTicketNoSafe(ticketNo);
        List<EventView> events = ssePublisher.replayEventsAfter(t.getId(), 0).stream()
                .map(e -> new EventView(e.getId(), e.getEventType(), e.getAgentName(),
                        parse(e.getPayloadJson()), e.getCreateTime()))
                .toList();
        List<OpsSignal> linked = signalMapper.selectByTicketId(t.getId(), 100);
        List<SignalView> signals = (linked == null ? List.<OpsSignal>of() : linked).stream()
                .map(s -> new SignalView(s.getId(), s.getSource(), s.getSeverity(), s.getMessage(),
                        s.getSignalTime(), parse(s.getAttributesJson()), s.getCreateTime()))
                .toList();
        return Result.ok(new EvidenceBundle(t.getTicketNo(), t.getServiceName(), t.getFaultDomain(),
                t.getSeverity(), t.getStatus(), t.getRcaSummary(), parse(t.getRcaVerdictJson()),
                t.getEvidenceSnapshot(), events, signals, t.getUpdateTime()));
    }

    private JsonNode parse(String json) {
        if (json == null || json.isBlank()) return null;
        try { return objectMapper.readTree(json); }
        catch (Exception ex) { return objectMapper.getNodeFactory().textNode(json); }
    }
}
