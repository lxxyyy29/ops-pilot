package com.opspilot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsSignal;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsSignalMapper;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.common.spi.UniversalSignal;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * 信号落库进证据链：归一信号持久化，并保守关联工单。
 * 关联规则（防证据误挂）：仅 ERROR/FATAL 且同服务恰有一张活跃工单时回填 ticket_id；
 * 零张或多张活跃工单都不猜，ticket_id 留空，后续可人工/按指纹再关联。
 */
@Service
public class SignalIngestService {

    private final OpsSignalMapper mapper;
    private final OpsTicketMapper ticketMapper;
    private final ObjectMapper json;

    public SignalIngestService(OpsSignalMapper mapper, OpsTicketMapper ticketMapper, ObjectMapper json) {
        this.mapper = mapper;
        this.ticketMapper = ticketMapper;
        this.json = json;
    }

    public List<OpsSignal> persist(List<UniversalSignal> signals) {
        return signals.stream().map(s -> {
            OpsSignal e = new OpsSignal();
            e.setSource(s.source());
            e.setServiceName(s.serviceName());
            e.setSeverity(s.severity());
            e.setMessage(truncate(s.message(), 4000));
            e.setSignalTime(s.timestamp());
            try {
                e.setAttributesJson(json.writeValueAsString(s.attributes()));
            } catch (Exception ex) {
                e.setAttributesJson("{}");
            }
            e.setFingerprint(fingerprint(s));
            e.setTicketId(linkTicket(s));
            mapper.insert(e);
            return e;
        }).toList();
    }

    /** 返回唯一活跃工单 ID；不满足保守条件返回 null。 */
    Long linkTicket(UniversalSignal s) {
        return resolveUniqueTicket(s.serviceName(), s.severity());
    }

    private Long resolveUniqueTicket(String serviceName, String severity) {
        if (serviceName == null || serviceName.isBlank() || "unknown".equals(serviceName)) return null;
        if (!"ERROR".equals(severity) && !"FATAL".equals(severity)) return null;
        List<OpsTicket> active = ticketMapper.selectActiveByService(serviceName, 2);
        if (active == null || active.isEmpty()) {
            active = ticketMapper.selectActiveByProjectKey(serviceName, 2);
        }
        return active != null && active.size() == 1 ? active.get(0).getId() : null;
    }

    public record BackfillResult(int scanned, int linked, int skipped) {}

    /**
     * 历史信号回填：工单在信号之后才建、或当时多张活跃工单未关联的，事后按同一保守规则补挂。
     * 同一服务只查一次活跃工单；更新带 ticket_id IS NULL 条件，重复执行幂等、不覆盖已有归属。
     */
    public BackfillResult backfillUnlinked(int limit) {
        List<OpsSignal> candidates = mapper.selectUnlinkedError(Math.min(Math.max(limit, 1), 500));
        if (candidates == null || candidates.isEmpty()) return new BackfillResult(0, 0, 0);
        Map<String, Long> ticketByService = new HashMap<>();
        int linked = 0;
        for (OpsSignal e : candidates) {
            // containsKey 区分「查过且无唯一工单(null)」与「没查过」，避免同服务反复查询
            if (!ticketByService.containsKey(e.getServiceName())) {
                ticketByService.put(e.getServiceName(), resolveUniqueTicket(e.getServiceName(), e.getSeverity()));
            }
            Long ticketId = ticketByService.get(e.getServiceName());
            if (ticketId != null && mapper.updateTicketIdIfUnlinked(e.getId(), ticketId) == 1) linked++;
        }
        return new BackfillResult(candidates.size(), linked, candidates.size() - linked);
    }

    public List<OpsSignal> recent(String service, int limit) {
        return recent(service, false, limit);
    }

    public List<OpsSignal> recent(String service, boolean unlinkedOnly, int limit) {
        int clamped = Math.min(Math.max(limit, 1), 200);
        boolean hasService = service != null && !service.isBlank();
        if (unlinkedOnly) {
            return hasService
                    ? mapper.selectRecentUnlinkedByService(service.trim(), clamped)
                    : mapper.selectRecentUnlinkedAll(clamped);
        }
        return hasService
                ? mapper.selectRecentByService(service.trim(), clamped)
                : mapper.selectRecentAll(clamped);
    }

    public List<OpsSignal> byTicket(Long ticketId, int limit) {
        return mapper.selectByTicketId(ticketId, Math.min(Math.max(limit, 1), 200));
    }

    static String fingerprint(UniversalSignal s) {
        try {
            String raw = s.source() + "|" + s.serviceName() + "|" + s.severity() + "|" + normalize(s.message());
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String normalize(String m) {
        return m == null ? "" : m.replaceAll("[0-9a-fA-F-]{8,}", "#").replaceAll("\\d+", "#").trim();
    }

    static String truncate(String s, int n) {
        return s == null || s.length() <= n ? s : s.substring(0, n);
    }
}
