package com.opspilot.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsSignal;
import com.opspilot.alert.entity.OpsTargetProject;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsSignalMapper;
import com.opspilot.alert.mapper.OpsTargetProjectMapper;
import com.opspilot.common.model.Result;
import com.opspilot.sse.SseTicketEventPublisher;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    private static final int LATEST_CHANGE_SCAN_LIMIT = 50;
    /** 与 spring.datasource.url serverTimezone=Asia/Shanghai 对齐，避免容器 JVM 为 UTC 时相差 8 小时。 */
    private static final ZoneId DB_ZONE = ZoneId.of("Asia/Shanghai");

    private final TicketQueryCacheService ticketQueryCacheService;
    private final SseTicketEventPublisher ssePublisher;
    private final OpsSignalMapper signalMapper;
    private final OpsTargetProjectMapper projectMapper;
    private final ObjectMapper objectMapper;

    public EvidenceController(TicketQueryCacheService ticketQueryCacheService,
                              SseTicketEventPublisher ssePublisher,
                              OpsSignalMapper signalMapper,
                              ObjectMapper objectMapper) {
        this(ticketQueryCacheService, ssePublisher, signalMapper, null, objectMapper);
    }

    @Autowired
    public EvidenceController(TicketQueryCacheService ticketQueryCacheService,
                              SseTicketEventPublisher ssePublisher,
                              OpsSignalMapper signalMapper,
                              OpsTargetProjectMapper projectMapper,
                              ObjectMapper objectMapper) {
        this.ticketQueryCacheService = ticketQueryCacheService;
        this.ssePublisher = ssePublisher;
        this.signalMapper = signalMapper;
        this.projectMapper = projectMapper;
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
        Set<String> candidateServices = new LinkedHashSet<>();
        if (t.getServiceName() != null && !t.getServiceName().isBlank() && !"unknown".equals(t.getServiceName())) {
            candidateServices.add(t.getServiceName().trim());
        }
        if (t.getTargetProjectId() != null && projectMapper != null) {
            try {
                OpsTargetProject p = projectMapper.selectById(t.getTargetProjectId());
                if (p != null && p.getProjectKey() != null && !p.getProjectKey().isBlank()) {
                    candidateServices.add(p.getProjectKey().trim());
                }
            } catch (Exception ignored) {
                // 仅作 fallback，不影响主流程
            }
        }
        if (candidateServices.isEmpty()) {
            return List.of();
        }
        LocalDateTime anchor = t.getCreateTime() != null ? t.getCreateTime() : LocalDateTime.now();
        LocalDateTime from = anchor.minusMinutes(windowMinutes);
        // 留 1 分钟时钟偏移缓冲，避免同秒上报的发布事件漏查
        LocalDateTime to = anchor.plusMinutes(1);
        Map<Long, OpsSignal> merged = new LinkedHashMap<>();
        for (String svc : candidateServices) {
            List<OpsSignal> inWindow = signalMapper.selectRecentChangesByService(svc, from, to, MAX_CHANGES);
            if (inWindow != null) {
                for (OpsSignal s : inWindow) {
                    if (s != null && s.getId() != null) merged.putIfAbsent(s.getId(), s);
                }
            }
            // 补充扫描最近变更：兼容事后补报、但真实 signalTime 落在故障窗口内的事件
            List<OpsSignal> latest = signalMapper.selectRecentChangesByServiceLatest(svc, LATEST_CHANGE_SCAN_LIMIT);
            if (latest != null) {
                for (OpsSignal s : latest) {
                    if (s == null || s.getId() == null || merged.containsKey(s.getId())) continue;
                    LocalDateTime eff = resolveEffectiveTime(s);
                    if (eff != null && !eff.isBefore(from) && !eff.isAfter(to)) {
                        merged.put(s.getId(), s);
                    }
                }
            }
        }
        if (merged.isEmpty()) {
            return List.of();
        }
        List<OpsSignal> sorted = new ArrayList<>(merged.values());
        sorted.sort(Comparator.comparing(EvidenceController::resolveEffectiveTime,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return sorted.stream().limit(MAX_CHANGES).map(s -> toChangeView(s, anchor)).toList();
    }

    private static LocalDateTime resolveEffectiveTime(OpsSignal s) {
        String raw = s.getSignalTime();
        if (raw != null && !raw.isBlank()) {
            String trimmed = raw.trim();
            try {
                return OffsetDateTime.parse(trimmed).atZoneSameInstant(DB_ZONE).toLocalDateTime();
            } catch (Exception ignored) {
                try {
                    return Instant.parse(trimmed).atZone(DB_ZONE).toLocalDateTime();
                } catch (Exception ignored2) {
                    try {
                        return LocalDateTime.parse(trimmed.replace(' ', 'T'));
                    } catch (Exception ignored3) {
                        // 回退到入库时间
                    }
                }
            }
        }
        return s.getCreateTime();
    }

    private ChangeView toChangeView(OpsSignal s, LocalDateTime anchor) {
        JsonNode attrs = parse(s.getAttributesJson());
        String filesRaw = attrs != null ? attrs.path("changedFiles").asText("") : "";
        List<String> files = filesRaw.isBlank()
                ? List.of()
                : Arrays.stream(filesRaw.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList();
        LocalDateTime eff = resolveEffectiveTime(s);
        Long minutesBefore = eff != null
                ? Duration.between(eff, anchor).toMinutes()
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
