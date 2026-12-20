package com.opspilot.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.spi.SignalAdapter;
import com.opspilot.common.spi.UniversalSignal;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OTLP/HTTP JSON 适配器：同时支持 Logs（resourceLogs）与 Traces（resourceSpans）。
 * OpenTelemetry 全语言 SDK 通用；错误 Span（status.code=2/STATUS_CODE_ERROR 或含 exception 事件）归一为 ERROR，
 * 便于直接关联活跃工单并进证据链。
 */
@Component
public class OtlpJsonSignalAdapter implements SignalAdapter {
    private final ObjectMapper mapper;

    public OtlpJsonSignalAdapter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String source() {
        return "otlp";
    }

    @Override
    public List<UniversalSignal> parse(String payload) {
        List<UniversalSignal> out = new ArrayList<>();
        if (payload == null || payload.isBlank()) {
            return out;
        }
        try {
            JsonNode root = mapper.readTree(payload);
            parseLogs(root, out);
            parseSpans(root, out);
        } catch (Exception ignored) {
            // 无法解析时返回空列表，符合 SignalAdapter 契约
        }
        return out;
    }

    private void parseLogs(JsonNode root, List<UniversalSignal> out) {
        for (JsonNode rl : root.path("resourceLogs")) {
            String svc = extractServiceName(rl.path("resource"));
            for (JsonNode sl : rl.path("scopeLogs")) {
                for (JsonNode rec : sl.path("logRecords")) {
                    Map<String, String> attrs = new LinkedHashMap<>();
                    attrs.put("kind", "log");
                    if (rec.hasNonNull("traceId") && !rec.get("traceId").asText().isBlank()) {
                        attrs.put("traceId", rec.get("traceId").asText());
                    }
                    if (rec.hasNonNull("spanId") && !rec.get("spanId").asText().isBlank()) {
                        attrs.put("spanId", rec.get("spanId").asText());
                    }
                    out.add(new UniversalSignal(
                            source(),
                            svc,
                            JsonLogSignalAdapter.norm(rec.path("severityText").asText(null)),
                            rec.path("body").path("stringValue").asText(""),
                            rec.path("timeUnixNano").asText(null),
                            attrs));
                }
            }
        }
    }

    private void parseSpans(JsonNode root, List<UniversalSignal> out) {
        for (JsonNode rs : root.path("resourceSpans")) {
            String svc = extractServiceName(rs.path("resource"));
            for (JsonNode ss : rs.path("scopeSpans")) {
                for (JsonNode span : ss.path("spans")) {
                    String spanName = span.path("name").asText("span");
                    JsonNode status = span.path("status");
                    String statusCode = status.hasNonNull("code") ? status.get("code").asText() : "";
                    String statusMsg = status.path("message").asText("");
                    boolean isError = isErrorStatus(statusCode);

                    String exceptionType = null;
                    String exceptionMsg = null;
                    for (JsonNode ev : span.path("events")) {
                        if ("exception".equalsIgnoreCase(ev.path("name").asText())) {
                            isError = true;
                            for (JsonNode a : ev.path("attributes")) {
                                String k = a.path("key").asText();
                                String v = a.path("value").path("stringValue").asText("");
                                if ("exception.type".equals(k) && !v.isBlank()) exceptionType = v;
                                if ("exception.message".equals(k) && !v.isBlank()) exceptionMsg = v;
                            }
                        }
                    }

                    Map<String, String> attrs = new LinkedHashMap<>();
                    attrs.put("kind", "span");
                    attrs.put("spanName", spanName);
                    if (span.hasNonNull("traceId") && !span.get("traceId").asText().isBlank()) {
                        attrs.put("traceId", span.get("traceId").asText());
                    }
                    if (span.hasNonNull("spanId") && !span.get("spanId").asText().isBlank()) {
                        attrs.put("spanId", span.get("spanId").asText());
                    }
                    if (!statusCode.isBlank()) attrs.put("statusCode", statusCode);
                    if (exceptionType != null) attrs.put("exceptionType", exceptionType);

                    StringBuilder message = new StringBuilder("span ").append(spanName);
                    if (!statusMsg.isBlank()) {
                        message.append(": ").append(statusMsg);
                    } else if (exceptionMsg != null) {
                        message.append(": ").append(exceptionMsg);
                    } else if (exceptionType != null) {
                        message.append(": ").append(exceptionType);
                    }

                    String ts = span.hasNonNull("startTimeUnixNano")
                            ? span.get("startTimeUnixNano").asText()
                            : (span.hasNonNull("endTimeUnixNano") ? span.get("endTimeUnixNano").asText() : null);

                    out.add(new UniversalSignal(
                            source(),
                            svc,
                            isError ? "ERROR" : "INFO",
                            message.toString(),
                            ts,
                            attrs));
                }
            }
        }
    }

    private static boolean isErrorStatus(String statusCode) {
        if (statusCode == null || statusCode.isBlank()) return false;
        return "2".equals(statusCode.trim()) || "STATUS_CODE_ERROR".equalsIgnoreCase(statusCode.trim());
    }

    private static String extractServiceName(JsonNode resource) {
        for (JsonNode a : resource.path("attributes")) {
            if ("service.name".equals(a.path("key").asText())) {
                String v = a.path("value").path("stringValue").asText("");
                if (!v.isBlank()) return v;
            }
        }
        return "unknown";
    }
}
