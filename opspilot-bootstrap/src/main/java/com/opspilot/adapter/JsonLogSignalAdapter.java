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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 通用 JSON 日志适配器：兼容常见字段别名（level/severity、msg/message、service/app、ts/time/@timestamp），以及 {"logs":[...]} 日志数组包装格式。 */
@Component
public class JsonLogSignalAdapter implements SignalAdapter {
    private static final Pattern LEADING_ISO_TS = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2}T\\S+)\\s+(.*)$");
    private static final Pattern HTTP_5XX = Pattern.compile("\\b(?:GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\s+\\S+\\s+5\\d{2}\\b");
    private static final Pattern HTTP_4XX = Pattern.compile("\\b(?:GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\s+\\S+\\s+4\\d{2}\\b");
    private static final Pattern ERR_WORD = Pattern.compile("(?i)\\b(FATAL|CRITICAL|ERROR|EXCEPTION|TRACEBACK|fault enabled)\\b");
    private static final Pattern WARN_WORD = Pattern.compile("(?i)\\b(WARN|WARNING)\\b");

    private final ObjectMapper mapper;
    public JsonLogSignalAdapter(ObjectMapper mapper) { this.mapper = mapper; }
    public String source() { return "jsonlog"; }

    public List<UniversalSignal> parse(String payload) {
        List<UniversalSignal> out = new ArrayList<>();
        if (payload == null || payload.isBlank()) return out;
        String trimmed = payload.strip();
        if (trimmed.startsWith("[")) {
            try {
                JsonNode root = mapper.readTree(trimmed);
                if (root.isArray()) {
                    parseLogsArray(out, "unknown", root);
                    return out;
                }
            } catch (Exception ignored) { /* 退回逐行解析 */ }
        }
        for (String line : payload.split("\\R")) {
            if (line.isBlank()) continue;
            try {
                JsonNode n = mapper.readTree(line);
                if (n.isObject() && n.has("logs") && n.get("logs").isArray()
                        && first(n, "msg", "message", "event") == null) {
                    String batchService = or(first(n, "service", "service.name", "app"), "unknown");
                    parseLogsArray(out, batchService, n.get("logs"));
                    continue;
                }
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

    private void parseLogsArray(List<UniversalSignal> out, String service, JsonNode logsNode) {
        for (JsonNode item : logsNode) {
            if (item == null || item.isNull()) continue;
            if (item.isObject()) {
                parseLogObjectInArray(out, service, item);
                continue;
            }
            if (!item.isTextual()) continue;
            String raw = item.asText().trim();
            if (raw.isEmpty()) continue;
            String ts = null;
            String msg = raw;
            Matcher m = LEADING_ISO_TS.matcher(raw);
            if (m.matches()) {
                ts = m.group(1);
                msg = m.group(2).trim();
            }
            String sev = classifyTextLine(msg);
            if ("INFO".equals(sev)) continue; // 避免把整包 200 OK 访问日志灌进证据链
            out.add(new UniversalSignal(source(), service, sev, msg, ts, Map.of()));
        }
    }

    private void parseLogObjectInArray(List<UniversalSignal> out, String batchService, JsonNode item) {
        String svc = or(first(item, "service", "service.name", "app"), batchService);
        String ts = first(item, "@timestamp", "ts", "time", "timestamp");
        String method = first(item, "method", "httpMethod");
        String path = first(item, "path", "uri", "url");
        String statusStr = first(item, "status", "statusCode");
        String levelRaw = first(item, "level", "severity", "severityText");
        Map<String, String> attrs = new HashMap<>();
        put(attrs, "traceId", first(item, "traceId", "trace_id"));
        put(attrs, "logger", first(item, "logger", "logger_name"));

        if (method != null && path != null && statusStr != null) {
            int statusCode = 0;
            try { statusCode = Integer.parseInt(statusStr.trim()); } catch (NumberFormatException ignored) {}
            String sev = levelRaw != null ? norm(levelRaw)
                    : (statusCode >= 500 ? "ERROR" : (statusCode >= 400 ? "WARN" : "INFO"));
            if ("INFO".equals(sev)) return; // 过滤 2xx/3xx 访问日志噪音
            put(attrs, "httpMethod", method);
            put(attrs, "httpPath", path);
            put(attrs, "httpStatus", statusStr);
            out.add(new UniversalSignal(source(), svc, sev, method + " " + path + " " + statusStr, ts, attrs));
            return;
        }
        String msg = first(item, "msg", "message", "event", "error");
        if (msg == null || msg.isBlank()) return;
        String sev = levelRaw != null ? norm(levelRaw) : classifyTextLine(msg);
        if ("INFO".equals(sev)) return;
        out.add(new UniversalSignal(source(), svc, sev, msg, ts, attrs));
    }

    static String classifyTextLine(String text) {
        if (HTTP_5XX.matcher(text).find() || ERR_WORD.matcher(text).find()) return "ERROR";
        if (HTTP_4XX.matcher(text).find() || WARN_WORD.matcher(text).find()) return "WARN";
        return "INFO";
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
