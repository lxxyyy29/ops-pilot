package com.opspilot.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SignalAdapterTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test void jsonLogAnyLanguage() {
        var out = new JsonLogSignalAdapter(mapper).parse(
            "{\"level\":\"error\",\"msg\":\"db timeout\",\"service\":\"pay\",\"trace_id\":\"abc\"}\nnot-json");
        assertEquals(1, out.size());
        assertEquals("ERROR", out.get(0).severity());
        assertEquals("pay", out.get(0).serviceName());
        assertEquals("abc", out.get(0).attributes().get("traceId"));
    }

    @Test void otlpJson() {
        String payload = "{\"resourceLogs\":[{\"resource\":{\"attributes\":[{\"key\":\"service.name\",\"value\":{\"stringValue\":\"api\"}}]},"
            + "\"scopeLogs\":[{\"logRecords\":[{\"severityText\":\"WARN\",\"body\":{\"stringValue\":\"slow query\"},\"traceId\":\"t1\"}]}]}]}";
        var out = new OtlpJsonSignalAdapter(mapper).parse(payload);
        assertEquals(1, out.size());
        assertEquals("api", out.get(0).serviceName());
        assertEquals("WARN", out.get(0).severity());
    }

    @Test void healthDown() {
        var out = new HealthSignalAdapter(mapper).parse("{\"status\":\"DOWN\",\"service\":\"demo\",\"components\":{\"db\":{\"status\":\"DOWN\"}}}");
        assertEquals("ERROR", out.get(0).severity());
        assertEquals("DOWN", out.get(0).attributes().get("component.db"));
    }

    @Test void prometheusText() {
        var out = new PrometheusTextSignalAdapter().parse("# HELP x y\nhttp_requests_total{job=\"api\"} 42\n");
        assertEquals(1, out.size());
        assertEquals("http_requests_total", out.get(0).attributes().get("metric"));
        assertEquals("42", out.get(0).attributes().get("value"));
    }
}
