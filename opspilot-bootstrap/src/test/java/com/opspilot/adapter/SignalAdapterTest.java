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

    @Test void otlpTracesErrorAndException() {
        String payload = "{\"resourceSpans\":[{\"resource\":{\"attributes\":[{\"key\":\"service.name\",\"value\":{\"stringValue\":\"order\"}}]},"
            + "\"scopeSpans\":[{\"spans\":["
            + "{\"traceId\":\"tr1\",\"spanId\":\"sp1\",\"name\":\"POST /orders\",\"status\":{\"code\":2,\"message\":\"db timeout\"},\"startTimeUnixNano\":\"1734500000\"},"
            + "{\"traceId\":\"tr2\",\"spanId\":\"sp2\",\"name\":\"GET /ok\",\"status\":{\"code\":\"STATUS_CODE_OK\"}},"
            + "{\"traceId\":\"tr3\",\"spanId\":\"sp3\",\"name\":\"charge\",\"events\":[{\"name\":\"exception\",\"attributes\":[{\"key\":\"exception.type\",\"value\":{\"stringValue\":\"TimeoutError\"}},{\"key\":\"exception.message\",\"value\":{\"stringValue\":\"read timed out\"}}]}]}"
            + "]}]}]}";
        var out = new OtlpJsonSignalAdapter(mapper).parse(payload);
        assertEquals(3, out.size());
        assertEquals("order", out.get(0).serviceName());
        assertEquals("ERROR", out.get(0).severity());
        assertEquals("span", out.get(0).attributes().get("kind"));
        assertEquals("tr1", out.get(0).attributes().get("traceId"));
        assertEquals("INFO", out.get(1).severity());
        assertEquals("ERROR", out.get(2).severity());
        assertEquals("TimeoutError", out.get(2).attributes().get("exceptionType"));
        assertTrue(out.get(2).message().contains("read timed out"));
    }

    @Test void healthDown() {
        var out = new HealthSignalAdapter(mapper).parse("{\"status\":\"DOWN\",\"service\":\"demo\",\"components\":{\"db\":{\"status\":\"DOWN\"}}}");
        assertEquals("ERROR", out.get(0).severity());
        assertEquals("DOWN", out.get(0).attributes().get("component.db"));
    }

    @Test void prometheusText() {
        String payload = "# HELP x y\n"
            + "http_requests_total{job=\"api\",status=\"500\",secret_label=\"hide\"} 42 1734500000\n"
            + "up{service=\"pay\",instance=\"10.0.0.1:8080\"} 0\n";
        var out = new PrometheusTextSignalAdapter().parse(payload);
        assertEquals(2, out.size());
        assertEquals("http_requests_total", out.get(0).attributes().get("metric"));
        assertEquals("42", out.get(0).attributes().get("value"));
        assertEquals("api", out.get(0).serviceName());
        assertEquals("500", out.get(0).attributes().get("status"));
        assertNull(out.get(0).attributes().get("secret_label"));
        assertEquals("INFO", out.get(0).severity());
        assertEquals("pay", out.get(1).serviceName());
        assertEquals("ERROR", out.get(1).severity());
    }

    @Test void dockerDieNonZero() {
        String payload = "{\"Type\":\"container\",\"Action\":\"die\",\"Actor\":{\"ID\":\"abcdef1234567890\","
            + "\"Attributes\":{\"name\":\"pay-1\",\"image\":\"pay:latest\",\"exitCode\":\"137\","
            + "\"com.docker.compose.service\":\"pay\"}},\"time\":1734500000}";
        var out = new DockerSignalAdapter(mapper).parse(payload);
        assertEquals(1, out.size());
        assertEquals("ERROR", out.get(0).severity());
        assertEquals("pay", out.get(0).serviceName());
        assertEquals("137", out.get(0).attributes().get("exitCode"));
        assertEquals("abcdef123456", out.get(0).attributes().get("containerId"));
    }

    @Test void dockerOomAndStartNdjson() {
        String payload = "{\"Type\":\"container\",\"Action\":\"oom\",\"Actor\":{\"Attributes\":{\"name\":\"api\",\"image\":\"api:1\"}}}\n"
            + "{\"Type\":\"container\",\"Action\":\"start\",\"Actor\":{\"Attributes\":{\"name\":\"api\",\"image\":\"api:1\"}}}\n"
            + "{\"Type\":\"image\",\"Action\":\"pull\",\"Actor\":{\"Attributes\":{\"name\":\"api:1\"}}}";
        var out = new DockerSignalAdapter(mapper).parse(payload);
        assertEquals(2, out.size());
        assertEquals("FATAL", out.get(0).severity());
        assertEquals("INFO", out.get(1).severity());
        assertEquals("api", out.get(0).serviceName());
    }

    @Test void changeGitHubPushAndGitLabPush() {
        String gh = "{\"ref\":\"refs/heads/main\",\"repository\":{\"name\":\"order-svc\"},"
            + "\"commits\":[{\"id\":\"abcdef1234567890\",\"message\":\"feat: tighten pool\\ndetails\","
            + "\"author\":{\"name\":\"alice\"},\"url\":\"https://github.com/org/repo/commit/abc\","
            + "\"modified\":[\"OrderService.java\"],\"timestamp\":\"2026-12-20T10:00:00Z\"}]}";
        var outGh = new ChangeSignalAdapter(mapper).parse(gh);
        assertEquals(1, outGh.size());
        assertEquals("change", outGh.get(0).source());
        assertEquals("order-svc", outGh.get(0).serviceName());
        assertEquals("INFO", outGh.get(0).severity());
        assertEquals("git_commit", outGh.get(0).attributes().get("kind"));
        assertEquals("abcdef123456", outGh.get(0).attributes().get("commitSha"));
        assertEquals("main", outGh.get(0).attributes().get("branch"));
        assertEquals("OrderService.java", outGh.get(0).attributes().get("changedFiles"));

        String gl = "{\"ref\":\"refs/heads/release\",\"project\":{\"name\":\"pay-svc\"},"
            + "\"commits\":[{\"id\":\"11223344556677\",\"message\":\"hotfix npe\","
            + "\"author\":{\"name\":\"bob\"},\"added\":[\"Pay.java\"]}]}";
        var outGl = new ChangeSignalAdapter(mapper).parse(gl);
        assertEquals(1, outGl.size());
        assertEquals("pay-svc", outGl.get(0).serviceName());
        assertEquals("bob", outGl.get(0).attributes().get("author"));
    }

    @Test void changeCiDeployFailureAndGenericArray() {
        String ci = "{\"service\":\"checkout-svc\",\"buildNumber\":\"42\",\"version\":\"v2.3.1\","
            + "\"status\":\"FAILURE\",\"env\":\"prod\",\"author\":\"jenkins\",\"url\":\"javascript:alert(1)\"}";
        var outCi = new ChangeSignalAdapter(mapper).parse(ci);
        assertEquals(1, outCi.size());
        assertEquals("WARN", outCi.get(0).severity());
        assertEquals("ci_deploy", outCi.get(0).attributes().get("kind"));
        assertEquals("v2.3.1", outCi.get(0).attributes().get("version"));
        assertNull(outCi.get(0).attributes().get("url")); // 非 http(s) URL 必须丢弃

        String bad = "{}\nnot-json";
        assertEquals(0, new ChangeSignalAdapter(mapper).parse(bad).size());
    }
}
