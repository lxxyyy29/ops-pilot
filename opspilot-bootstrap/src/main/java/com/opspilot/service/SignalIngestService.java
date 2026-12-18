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
import java.util.HexFormat;
import java.util.List;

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
        if (s.serviceName() == null || s.serviceName().isBlank() || "unknown".equals(s.serviceName())) return null;
        if (!"ERROR".equals(s.severity()) && !"FATAL".equals(s.severity())) return null;
        List<OpsTicket> active = ticketMapper.selectActiveByService(s.serviceName(), 2);
        return active != null && active.size() == 1 ? active.get(0).getId() : null;
    }

    public List<OpsSignal> recent(String service, int limit) {
        return mapper.selectRecentByService(service, Math.min(Math.max(limit, 1), 200));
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
