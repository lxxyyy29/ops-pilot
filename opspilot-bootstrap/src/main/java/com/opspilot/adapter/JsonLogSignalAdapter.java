package com.opspilot.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.spi.SignalAdapter;
import com.opspilot.common.spi.UniversalSignal;
import org.springframework.stereotype.Component;

import java.time.Instant;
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
    private static final Pattern PY_ERROR_LINE = Pattern.compile(
            "^([A-Za-z_][A-Za-z0-9_.]*(?:Error|Exception|Exit|Interrupt|Warning))(?::\\s*(.*))?$");
    private static final Pattern JAVA_ERROR_LINE = Pattern.compile(
            "^(?:Caused by:\\s*)?([a-zA-Z0-9_$.]+(?:Exception|Error))(?::.*)?$");
    private static final Pattern PHP_FATAL_LINE = Pattern.compile("^PHP Fatal error:\\s*(?:Uncaught\\s+)?([A-Za-z_\\\\][A-Za-z0-9_\\\\]*)");
    private static final int MAX_STACK_LINES = 40;
    private static final int MAX_COMBINED_MESSAGE_CHARS = 3900;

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
        int lastJsonSignalIdx = -1;
        String lastService = "unknown";
        List<String> pendingStack = new ArrayList<>();
        boolean inStack = false;
        boolean attachPendingToLast = false;

        for (String line : payload.split("\\R")) {
            if (line.isBlank()) {
                if (inStack && !pendingStack.isEmpty()) {
                    flushPendingStack(out, attachPendingToLast ? lastJsonSignalIdx : -1, lastService, pendingStack);
                    pendingStack.clear();
                    inStack = false;
                    attachPendingToLast = false;
                }
                continue;
            }
            String lineTrim = line.strip();
            if (lineTrim.startsWith("{")) {
                try {
                    JsonNode n = mapper.readTree(line);
                    if (inStack && !pendingStack.isEmpty()) {
                        flushPendingStack(out, attachPendingToLast ? lastJsonSignalIdx : -1, lastService, pendingStack);
                        pendingStack.clear();
                        inStack = false;
                        attachPendingToLast = false;
                    }
                    if (n.isObject() && n.has("logs") && n.get("logs").isArray()
                            && first(n, "msg", "message", "event") == null) {
                        String batchService = or(first(n, "service", "service.name", "app"), "unknown");
                        parseLogsArray(out, batchService, n.get("logs"));
                        lastJsonSignalIdx = -1;
                        continue;
                    }
                    Map<String, String> attrs = new HashMap<>();
                    put(attrs, "traceId", first(n, "traceId", "trace_id"));
                    put(attrs, "logger", first(n, "logger", "logger_name"));
                    String svc = or(first(n, "service", "service.name", "app"), "unknown");
                    out.add(new UniversalSignal(source(),
                            svc,
                            norm(first(n, "level", "severity", "severityText")),
                            or(first(n, "msg", "message", "event"), line),
                            normalizeTimestamp(first(n, "@timestamp", "ts", "time", "timestamp")), attrs));
                    lastJsonSignalIdx = out.size() - 1;
                    lastService = svc;
                    continue;
                } catch (Exception ignored) { /* 非法 JSON，按非 JSON 文本继续判断是否堆栈 */ }
            }

            if (inStack) {
                if (isStackContinuationLine(line) && pendingStack.size() < MAX_STACK_LINES) {
                    pendingStack.add(line);
                    if (isTerminalStackErrorLine(line)) {
                        flushPendingStack(out, attachPendingToLast ? lastJsonSignalIdx : -1, lastService, pendingStack);
                        pendingStack.clear();
                        inStack = false;
                        attachPendingToLast = false;
                    }
                } else {
                    flushPendingStack(out, attachPendingToLast ? lastJsonSignalIdx : -1, lastService, pendingStack);
                    pendingStack.clear();
                    inStack = false;
                    attachPendingToLast = false;
                    if (isStackStartLine(line)) {
                        inStack = true;
                        pendingStack.add(line);
                        attachPendingToLast = shouldAttachToPreceding(out, lastJsonSignalIdx);
                    }
                }
            } else if (isStackStartLine(line)) {
                inStack = true;
                pendingStack.add(line);
                attachPendingToLast = shouldAttachToPreceding(out, lastJsonSignalIdx);
            }
            /* 非 JSON 且非堆栈的无关行跳过 */
        }
        if (inStack && !pendingStack.isEmpty()) {
            flushPendingStack(out, attachPendingToLast ? lastJsonSignalIdx : -1, lastService, pendingStack);
        }
        return out;
    }

    private static boolean shouldAttachToPreceding(List<UniversalSignal> out, int lastJsonSignalIdx) {
        if (lastJsonSignalIdx < 0 || lastJsonSignalIdx >= out.size()) {
            return false;
        }
        UniversalSignal prev = out.get(lastJsonSignalIdx);
        if (prev.attributes() != null && "true".equals(prev.attributes().get("hasStackTrace"))) {
            return false;
        }
        String sev = prev.severity() == null ? "" : prev.severity().toUpperCase();
        String msg = prev.message() == null ? "" : prev.message().toLowerCase();
        return "ERROR".equals(sev) || "FATAL".equals(sev) || "WARN".equals(sev)
                || msg.contains("traceback") || msg.contains("exception") || msg.contains("panic") || msg.contains("stack");
    }

    private void flushPendingStack(
            List<UniversalSignal> out, int targetIdx, String fallbackService, List<String> stackLines) {
        if (stackLines.isEmpty()) return;
        String stackText = String.join("\n", stackLines);
        String exType = extractExceptionType(stackLines);
        if (targetIdx >= 0 && targetIdx < out.size()) {
            UniversalSignal header = out.get(targetIdx);
            String combined = header.message() + "\n" + stackText;
            if (combined.length() > MAX_COMBINED_MESSAGE_CHARS) {
                combined = combined.substring(0, MAX_COMBINED_MESSAGE_CHARS - 3) + "...";
            }
            String sev = ("INFO".equals(header.severity()) || "WARN".equals(header.severity()) || "UNKNOWN".equals(header.severity()))
                    ? "ERROR"
                    : header.severity();
            Map<String, String> mergedAttrs = new HashMap<>(header.attributes() != null ? header.attributes() : Map.of());
            mergedAttrs.put("hasStackTrace", "true");
            if (exType != null) {
                mergedAttrs.put("exceptionType", exType);
            }
            out.set(targetIdx, new UniversalSignal(
                    header.source(), header.serviceName(), sev, combined, header.timestamp(), mergedAttrs));
        } else {
            String msg = stackText.length() > MAX_COMBINED_MESSAGE_CHARS
                    ? stackText.substring(0, MAX_COMBINED_MESSAGE_CHARS - 3) + "..."
                    : stackText;
            Map<String, String> attrs = new HashMap<>();
            attrs.put("hasStackTrace", "true");
            if (exType != null) {
                attrs.put("exceptionType", exType);
            }
            out.add(new UniversalSignal(source(), or(fallbackService, "unknown"), "ERROR", msg, null, attrs));
        }
    }

    private static boolean isStackStartLine(String line) {
        String trimmed = line.strip();
        return trimmed.contains("Traceback (most recent call last):")
                || trimmed.startsWith("goroutine stack trace:")
                || trimmed.startsWith("PHP Fatal error:")
                || trimmed.startsWith("panic:")
                || JAVA_ERROR_LINE.matcher(trimmed).matches() && trimmed.startsWith("Caused by:");
    }

    private static boolean isStackContinuationLine(String line) {
        String trimmed = line.strip();
        return line.startsWith(" ") || line.startsWith("\t")
                || trimmed.startsWith("File \"")
                || trimmed.startsWith("at ")
                || trimmed.startsWith("Caused by:")
                || trimmed.startsWith("During handling of the above exception")
                || trimmed.startsWith("The above exception was the direct cause")
                || trimmed.startsWith("Stack trace:")
                || trimmed.startsWith("#")
                || trimmed.startsWith("goroutine ")
                || trimmed.startsWith("Traceback (most recent call last):")
                || isTerminalStackErrorLine(line);
    }

    private static boolean isTerminalStackErrorLine(String line) {
        if (line.startsWith(" ") || line.startsWith("\t")) {
            return false;
        }
        String trimmed = line.strip();
        return PY_ERROR_LINE.matcher(trimmed).matches();
    }

    private static String extractExceptionType(List<String> stackLines) {
        for (int i = stackLines.size() - 1; i >= 0; i--) {
            String trimmed = stackLines.get(i).strip();
            Matcher pm = PY_ERROR_LINE.matcher(trimmed);
            if (pm.matches()) {
                return pm.group(1);
            }
            Matcher php = PHP_FATAL_LINE.matcher(trimmed);
            if (php.find()) {
                return php.group(1);
            }
            Matcher jm = JAVA_ERROR_LINE.matcher(trimmed);
            if (jm.matches()) {
                return jm.group(1);
            }
        }
        return null;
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
        String ts = normalizeTimestamp(first(item, "@timestamp", "ts", "time", "timestamp"));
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
    static String normalizeTimestamp(String raw) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        String trimmed = raw.trim();
        if (trimmed.matches("^\\d{10}$")) {
            return Instant.ofEpochSecond(Long.parseLong(trimmed)).toString();
        }
        if (trimmed.matches("^\\d{13}$")) {
            return Instant.ofEpochMilli(Long.parseLong(trimmed)).toString();
        }
        return trimmed;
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
