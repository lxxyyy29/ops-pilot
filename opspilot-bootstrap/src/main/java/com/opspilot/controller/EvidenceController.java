package com.opspilot.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsSignal;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsSignalMapper;
import com.opspilot.common.model.Result;
import com.opspilot.sse.SseTicketEventPublisher;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/**
 * 只读证据 API：给外部 AI agent（Claude/Gemini/反重力等）供可信故障证据。
 * 只读、VIEWER 可访问；不暴露 alertPayload 原文与内部指纹，避免敏感信息外泄。
 * P1-2：自动关联同服务「故障前 30 分钟」的代码提交 / CI 发布变更（recentChanges）。
 */
@RestController
@RequestMapping("/api/evidence")
public class EvidenceController {

    static final int DEFAULT_CHANGE_WINDOW_MINUTES = 30;
    private static final int MAX_CHANGE_WINDOW_MINUTES = 1440;
    private static final int MAX_CHANGES = 20;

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
                                 List<ChangeView> recentChanges,
                                 LocalDateTime updateTime) {}

    public record EventView(Long id, String eventType, String agentName,
                            JsonNode payload, LocalDateTime createTime) {}

    /** 已关联到本工单的通用接入信号（不带内部指纹）。 */
    public record SignalView(Long id, String source, String severity, String message,
                             String signalTime, JsonNode attributes, LocalDateTime createTime) {}

    /** 故障前时间窗内同服务的代码提交 / CI 发布变更（疑似变更关联）。 */
    public record ChangeView(Long id, String kind, String commitSha, String version,
                             String author, String env, String branch, String deployStatus,
                             String summary, List<String> changedFiles, String url,
                             String signalTime, LocalDateTime createTime, Long minutesBeforeTicket) {}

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
        List<ChangeView> changes = findRecentChanges(t, DEFAULT_CHANGE_WINDOW_MINUTES);
        return Result.ok(new EvidenceBundle(t.getTicketNo(), t.getServiceName(), t.getFaultDomain(),
                t.getSeverity(), t.getStatus(), t.getRcaSummary(), parse(t.getRcaVerdictJson()),
                t.getEvidenceSnapshot(), events, signals, changes, t.getUpdateTime()));
    }

    /** 按自定义时间窗查询同服务近期变更（5–1440 分钟，默认 30 分钟）。 */
    @GetMapping("/tickets/{ticketNo}/changes")
    public Result<List<ChangeView>> ticketChanges(
            @PathVariable String ticketNo,
            @RequestParam(value = "windowMinutes", defaultValue = "30") int windowMinutes) {
        OpsTicket t = ticketQueryCacheService.getByTicketNoSafe(ticketNo);
        int clamped = Math.max(5, Math.min(windowMinutes, MAX_CHANGE_WINDOW_MINUTES));
        return Result.ok(findRecentChanges(t, clamped));
    }

    private List<ChangeView> findRecentChanges(OpsTicket t, int windowMinutes) {
        String service = t.getServiceName();
        if (service == null || service.isBlank() || "unknown".equals(service)) {
            return List.of();
        }
        LocalDateTime anchor = t.getCreateTime() != null ? t.getCreateTime() : LocalDateTime.now();
        LocalDateTime from = anchor.minusMinutes(windowMinutes);
        // 留 1 分钟时钟偏移缓冲，避免同秒上报的发布事件漏查
        LocalDateTime to = anchor.plusMinutes(1);
        List<OpsSignal> rows = signalMapper.selectRecentChangesByService(service, from, to, MAX_CHANGES);
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        return rows.stream().map(s -> toChangeView(s, anchor)).toList();
    }

    private ChangeView toChangeView(OpsSignal s, LocalDateTime anchor) {
        JsonNode attrs = parse(s.getAttributesJson());
        String filesRaw = attrs != null ? attrs.path("changedFiles").asText("") : "";
        List<String> files = filesRaw.isBlank()
                ? List.of()
                : Arrays.stream(filesRaw.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList();
        Long minutesBefore = s.getCreateTime() != null
                ? Duration.between(s.getCreateTime(), anchor).toMinutes()
                : null;
        return new ChangeView(
                s.getId(),
                attrText(attrs, "kind", "change"),
                attrText(attrs, "commitSha", null),
                attrText(attrs, "version", null),
                attrText(attrs, "author", null),
                attrText(attrs, "env", null),
                attrText(attrs, "branch", null),
                attrText(attrs, "deployStatus", null),
                s.getMessage(),
                files,
                attrText(attrs, "url", null),
                s.getSignalTime(),
                s.getCreateTime(),
                minutesBefore
        );
    }

    private static String attrText(JsonNode attrs, String key, String fallback) {
        if (attrs == null || !attrs.isObject()) {
            return fallback;
        }
        JsonNode n = attrs.get(key);
        return (n == null || n.isNull() || n.asText().isBlank()) ? fallback : n.asText();
    }

    private JsonNode parse(String json) {
        if (json == null || json.isBlank()) return null;
        try { return objectMapper.readTree(json); }
        catch (Exception ex) { return objectMapper.getNodeFactory().textNode(json); }
    }
}
