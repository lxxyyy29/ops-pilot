package com.opspilot.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.spi.SignalAdapter;
import com.opspilot.common.spi.UniversalSignal;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 通用 JSON 日志适配器：兼容常见字段别名（level/severity、msg/message、service/app、ts/time/@timestamp），任何语言的结构化日志可直接接入。 */
@Component
public class JsonLogSignalAdapter implements SignalAdapter {
    private final ObjectMapper mapper;
    public JsonLogSignalAdapter(ObjectMapper mapper) { this.mapper = mapper; }
    public String source() { return "jsonlog"; }

    public List<UniversalSignal> parse(String payload) {
        List<UniversalSignal> out = new ArrayList<>();
        if (payload == null) return out;
        for (String line : payload.split("\\R")) {
            if (line.isBlank()) continue;
            try {
                JsonNode n = mapper.readTree(line);
                Map<String, String> attrs = new HashMap<>();
                put(attrs, "traceId", first(n, "traceId", "trace_id"));
                put(attrs, "logger", first(n, "logger", "logger_name"));
                out.add(new UniversalSignal(source(),
                        or(first(n, "service", "service.name", "app"), "unknown"),
                        norm(first(n, "level", "severity", "severityText")),
                        or(first(n, "msg", "message", "event"), line),
                        first(n, "@timestamp", "ts", "time", "timestamp"), attrs));
            } catch (Exception ignored) { /* 非 JSON 行跳过 */ }
        }
        return out;
    }
    static String first(JsonNode n, String... keys) {
        for (String k : keys) { JsonNode v = n.get(k); if (v != null && !v.isNull()) return v.asText(); }
        return null;
    }
    static String or(String v, String d) { return v == null || v.isBlank() ? d : v; }
    static void put(Map<String, String> m, String k, String v) { if (v != null) m.put(k, v); }
    static String norm(String level) {
        if (level == null) return "UNKNOWN";
        String l = level.toUpperCase();
        return switch (l) { case "WARNING" -> "WARN"; case "ERR" -> "ERROR"; case "CRITICAL" -> "FATAL"; default -> l; };
    }
}
