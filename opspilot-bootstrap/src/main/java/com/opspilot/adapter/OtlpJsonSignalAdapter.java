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

/** OTLP/HTTP JSON 日志适配器（resourceLogs 结构）：OpenTelemetry 全语言 SDK 通用，接入不挑语言。 */
@Component
public class OtlpJsonSignalAdapter implements SignalAdapter {
    private final ObjectMapper mapper;
    public OtlpJsonSignalAdapter(ObjectMapper mapper) { this.mapper = mapper; }
    public String source() { return "otlp"; }

    public List<UniversalSignal> parse(String payload) {
        List<UniversalSignal> out = new ArrayList<>();
        try {
            JsonNode root = mapper.readTree(payload);
            for (JsonNode rl : root.path("resourceLogs")) {
                String svc = "unknown";
                for (JsonNode a : rl.path("resource").path("attributes"))
                    if ("service.name".equals(a.path("key").asText())) svc = a.path("value").path("stringValue").asText(svc);
                for (JsonNode sl : rl.path("scopeLogs"))
                    for (JsonNode rec : sl.path("logRecords")) {
                        Map<String, String> attrs = new HashMap<>();
                        if (rec.hasNonNull("traceId")) attrs.put("traceId", rec.get("traceId").asText());
                        out.add(new UniversalSignal(source(), svc,
                                JsonLogSignalAdapter.norm(rec.path("severityText").asText(null)),
                                rec.path("body").path("stringValue").asText(""),
                                rec.path("timeUnixNano").asText(null), attrs));
                    }
            }
        } catch (Exception ignored) {}
        return out;
    }
}
