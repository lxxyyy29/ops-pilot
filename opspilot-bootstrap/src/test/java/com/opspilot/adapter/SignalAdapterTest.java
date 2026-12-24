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

    @Test void k8sOomKillingFatal() {
        String payload = "{\"apiVersion\":\"v1\",\"kind\":\"Event\",\"type\":\"Warning\",\"reason\":\"OOMKilling\","
            + "\"message\":\"Memory cgroup out of memory: Killed process 123 (java)\",\"count\":3,"
            + "\"lastTimestamp\":\"2026-12-21T01:05:00Z\","
            + "\"involvedObject\":{\"kind\":\"Pod\",\"namespace\":\"prod\",\"name\":\"pay-api-7d9f8c6b5-x2k9p\","
            + "\"labels\":{\"app\":\"pay-api\",\"secret_label\":\"hide\"}},\"source\":{\"component\":\"kubelet\"}}";
        var out = new K8sSignalAdapter(mapper).parse(payload);
        assertEquals(1, out.size());
        assertEquals("k8s", out.get(0).source());
        assertEquals("FATAL", out.get(0).severity());
        assertEquals("pay-api", out.get(0).serviceName());
        assertEquals("OOMKilling", out.get(0).attributes().get("reason"));
        assertEquals("prod", out.get(0).attributes().get("namespace"));
        assertEquals("3", out.get(0).attributes().get("count"));
        assertEquals("kubelet", out.get(0).attributes().get("reportingComponent"));
        assertNull(out.get(0).attributes().get("secret_label")); // labels 不整包透传
    }

    @Test void k8sCrashLoopBackOffErrorAndServiceFromPodName() {
        // events.k8s.io/v1 形态：regarding + note + series.count，无 labels 时去 Pod 哈希后缀
        String payload = "{\"apiVersion\":\"events.k8s.io/v1\",\"kind\":\"Event\",\"type\":\"Warning\","
            + "\"reason\":\"CrashLoopBackOff\",\"note\":\"Back-off restarting failed container\","
            + "\"action\":\"Restarting\",\"eventTime\":\"2026-12-21T02:00:00Z\","
            + "\"series\":{\"count\":12},\"reportingComponent\":\"kubelet\","
            + "\"regarding\":{\"kind\":\"Pod\",\"namespace\":\"prod\",\"name\":\"order-svc-6f8d7c9b5a-q3w8e\"}}";
        var out = new K8sSignalAdapter(mapper).parse(payload);
        assertEquals(1, out.size());
        assertEquals("ERROR", out.get(0).severity());
        assertEquals("order-svc", out.get(0).serviceName());
        assertEquals("12", out.get(0).attributes().get("count"));
        assertEquals("Back-off restarting failed container", out.get(0).message());
    }

    @Test void k8sNormalInfoAndListItems() {
        String payload = "{\"apiVersion\":\"v1\",\"kind\":\"List\",\"items\":["
            + "{\"kind\":\"Event\",\"type\":\"Normal\",\"reason\":\"Started\",\"message\":\"Started container pay\","
            + "\"involvedObject\":{\"kind\":\"Pod\",\"namespace\":\"prod\",\"name\":\"pay-0\","
            + "\"labels\":{\"app.kubernetes.io/name\":\"pay\"}}},"
            + "{\"kind\":\"Event\",\"type\":\"Warning\",\"reason\":\"FailedScheduling\","
            + "\"message\":\"0/3 nodes are available\",\"involvedObject\":{\"kind\":\"Pod\",\"namespace\":\"prod\"}},"
            + "{\"kind\":\"Event\",\"type\":\"Warning\",\"reason\":\"SomeCustomReason\",\"message\":\"odd\","
            + "\"involvedObject\":{\"kind\":\"Deployment\",\"namespace\":\"prod\",\"name\":\"web\"}}]}";
        var out = new K8sSignalAdapter(mapper).parse(payload);
        assertEquals(3, out.size());
        assertEquals("INFO", out.get(0).severity());
        assertEquals("pay", out.get(0).serviceName());
        assertEquals("ERROR", out.get(1).severity());
        assertEquals("prod/Pod", out.get(1).serviceName()); // 无名无标签时 namespace/kind 兜底
        assertEquals("WARN", out.get(2).severity()); // 未知 Warning 只记 WARN
        assertEquals("web", out.get(2).serviceName());
    }

    @Test void k8sGarbageSkippedAndNdjson() {
        assertEquals(0, new K8sSignalAdapter(mapper).parse("{}").size());
        assertEquals(0, new K8sSignalAdapter(mapper).parse("not-json").size());
        assertEquals(0, new K8sSignalAdapter(mapper).parse("{\"kind\":\"Pod\",\"metadata\":{\"name\":\"pay\"}}").size());
        String ndjson = "{\"kind\":\"Event\",\"type\":\"Warning\",\"reason\":\"BackOff\",\"message\":\"backoff\","
            + "\"involvedObject\":{\"kind\":\"Pod\",\"namespace\":\"prod\",\"name\":\"backup-abc12\"}}\nnot-json\n{}";
        var out = new K8sSignalAdapter(mapper).parse(ndjson);
        assertEquals(1, out.size());
        assertEquals("ERROR", out.get(0).severity());
        assertEquals("backup", out.get(0).serviceName());
    }

    @Test void jsonLogWrappedLogsArrayFiltersInfoAndExtractsTs() {
        String payload = "{\"logs\":["
            + "\"2026-12-21T09:06:20Z GET /health 200\","
            + "\"2026-12-21T09:06:22Z fault enabled\","
            + "\"2026-12-21T09:06:23Z GET /api/orders 500\","
            + "\"2026-12-21T09:06:24Z GET /missing 404\""
            + "]}";
        var out = new JsonLogSignalAdapter(mapper).parse(payload);
        assertEquals(3, out.size());
        assertEquals("ERROR", out.get(0).severity());
        assertEquals("2026-12-21T09:06:22Z", out.get(0).timestamp());
        assertEquals("ERROR", out.get(1).severity());
        assertEquals("GET /api/orders 500", out.get(1).message());
        assertEquals("WARN", out.get(2).severity());
    }

    @Test void prometheusFaultEnabledMetricIsError() {
        String payload = "fault_enabled 1\nhttp_errors_total 5\nfault_enabled 0\n";
        var out = new PrometheusTextSignalAdapter().parse(payload);
        assertEquals(3, out.size());
        assertEquals("ERROR", out.get(0).severity());
        assertEquals("INFO", out.get(1).severity());
        assertEquals("INFO", out.get(2).severity());
    }

    @Test void changeAdapterPreservesSignalTime() {
        String payload = "{\"service\":\"cloud-py-api\",\"kind\":\"config_change\",\"summary\":\"POST /fault/on\",\"signalTime\":\"2026-12-21T09:06:22Z\"}";
        var out = new ChangeSignalAdapter(mapper).parse(payload);
        assertEquals(1, out.size());
        assertEquals("2026-12-21T09:06:22Z", out.get(0).timestamp());
    }

    @Test void jsonLogTopLevelObjectArrayFilters2xxAndParses5xx() {
        String payload = "["
            + "{\"time\":\"2026-12-23T05:13:00Z\",\"method\":\"GET\",\"path\":\"/health\",\"status\":200},"
            + "{\"time\":\"2026-12-23T05:13:01Z\",\"method\":\"GET\",\"path\":\"/missing\",\"status\":404},"
            + "{\"time\":\"2026-12-23T05:13:02Z\",\"method\":\"GET\",\"path\":\"/api/orders\",\"status\":500},"
            + "{\"time\":\"2026-12-23T05:13:03Z\",\"method\":\"GET\",\"path\":\"/health\",\"status\":503}"
            + "]";
        var out = new JsonLogSignalAdapter(mapper).parse(payload);
        assertEquals(3, out.size());
        assertEquals("WARN", out.get(0).severity());
        assertEquals("GET /missing 404", out.get(0).message());
        assertEquals("ERROR", out.get(1).severity());
        assertEquals("GET /api/orders 500", out.get(1).message());
        assertEquals("2026-12-23T05:13:02Z", out.get(1).timestamp());
        assertEquals("ERROR", out.get(2).severity());
        assertEquals("GET /health 503", out.get(2).message());
    }

    @Test void jsonLogNormalizesUnixSecondsAndMillisTimestamps() {
        String payload = "{\"level\":\"error\",\"msg\":\"lock\",\"service\":\"php\",\"ts\":1798007975}\n"
            + "{\"level\":\"warn\",\"msg\":\"slow\",\"service\":\"node\",\"ts\":1798007975123}";
        var out = new JsonLogSignalAdapter(mapper).parse(payload);
        assertEquals(2, out.size());
        assertEquals("2026-12-23T06:39:35Z", out.get(0).timestamp());
        assertEquals("2026-12-23T06:39:35.123Z", out.get(1).timestamp());
    }

    @Test void prometheusRichSubsystemSeverityAndComposeCount() {
        String payload = ""
            + "redis_up{service=\"cfm\"} 0\n"
            + "downstream_inventory_up{service=\"cfm\"} 0\n"
            + "fault_db_slow{service=\"cfm\"} 1\n"
            + "fault_memory_leak{service=\"cfm\"} 1\n"
            + "fault_cpu_spike{service=\"cfm\"} 0\n"
            + "active_faults{service=\"cfm\"} 2\n"
            + "batch_consecutive_failures{service=\"cfm\"} 2\n"
            + "batch_last_success_age_seconds{service=\"cfm\"} 180\n"
            + "db_pool_waiting{service=\"cfm\"} 23\n"
            + "dlq_depth{service=\"cfm\"} 1\n"
            + "queue_depth{service=\"cfm\"} 15\n"
            + "cert_days_remaining{service=\"cfm\"} -3\n"
            + "cert_days_remaining{service=\"warn-svc\"} 5\n"
            + "leaked_memory_bytes{service=\"cfm\"} 4194304\n"
            + "upstream_latency_ms{service=\"cfm\"} 900\n"
            + "redis_latency_ms{service=\"cfm\"} 600\n"
            + "request_rate_rps{service=\"cfm\"} 1240\n"
            + "compose_services_up{service=\"shop\"} 2\n"
            + "compose_services_total{service=\"shop\"} 3\n"
            + "redis_up{service=\"ok-svc\"} 1\n"
            + "http_errors_total{service=\"cfm\"} 5\n";
        var out = new PrometheusTextSignalAdapter().parse(payload);
        assertEquals("ERROR", out.get(0).severity()); // redis_up=0
        assertEquals("ERROR", out.get(1).severity()); // downstream_inventory_up=0
        assertEquals("ERROR", out.get(2).severity()); // fault_db_slow=1
        assertEquals("ERROR", out.get(3).severity()); // fault_memory_leak=1
        assertEquals("INFO", out.get(4).severity());  // fault_cpu_spike=0
        assertEquals("ERROR", out.get(5).severity()); // active_faults=2
        assertEquals("ERROR", out.get(6).severity()); // batch_consecutive_failures=2
        assertEquals("ERROR", out.get(7).severity()); // batch_last_success_age_seconds=180
        assertEquals("ERROR", out.get(8).severity()); // db_pool_waiting=23
        assertEquals("ERROR", out.get(9).severity()); // dlq_depth=1
        assertEquals("ERROR", out.get(10).severity()); // queue_depth=15
        assertEquals("ERROR", out.get(11).severity()); // cert_days_remaining=-3
        assertEquals("WARN", out.get(12).severity());  // cert_days_remaining=5
        assertEquals("ERROR", out.get(13).severity()); // leaked_memory_bytes>0
        assertEquals("ERROR", out.get(14).severity()); // upstream_latency_ms>=500
        assertEquals("ERROR", out.get(15).severity()); // redis_latency_ms>=500
        assertEquals("ERROR", out.get(16).severity()); // request_rate_rps>=1000
        assertEquals("ERROR", out.get(17).severity()); // compose_services_up < total
        assertEquals("INFO", out.get(18).severity());  // compose_services_total
        assertEquals("INFO", out.get(19).severity());  // redis_up=1
        assertEquals("INFO", out.get(20).severity());  // http_errors_total stays INFO
    }

    @Test void jsonLogPreservesMultilineStackTracesAndAttachesToHeader() {
        String payload = ""
            + "{\"level\":\"ERROR\",\"msg\":\"exception at 1798070000 (see traceback below)\",\"service\":\"cloud-full-matrix\",\"ts\":1798070000}\n"
            + "Traceback (most recent call last):\n"
            + "  File \"/app/app.py\", line 773, in orders\n"
            + "    rows, db_ms = db_orders()\n"
            + "  File \"/app/app.py\", line 267, in db_orders\n"
            + "    raise DbPoolExhaustedError(\"pool exhausted\")\n"
            + "DbPoolExhaustedError: HikariPool-1 connection timeout\n"
            + "not-json-noise\n"
            + "{\"level\":\"INFO\",\"msg\":\"healthy tick\",\"service\":\"cloud-full-matrix\",\"ts\":1798070001}\n"
            + "Traceback (most recent call last):\n"
            + "  File \"/app/worker.py\", line 42, in run\n"
            + "    raise RuntimeError(\"boom\")\n"
            + "RuntimeError: boom\n";
        var out = new JsonLogSignalAdapter(mapper).parse(payload);
        assertEquals(3, out.size());
        assertEquals("ERROR", out.get(0).severity());
        assertEquals("true", out.get(0).attributes().get("hasStackTrace"));
        assertEquals("DbPoolExhaustedError", out.get(0).attributes().get("exceptionType"));
        assertTrue(out.get(0).message().contains("File \"/app/app.py\", line 267"));
        assertTrue(out.get(0).message().contains("DbPoolExhaustedError: HikariPool-1"));
        assertNotNull(out.get(0).timestamp());
        assertEquals("INFO", out.get(1).severity());
        assertEquals("ERROR", out.get(2).severity());
        assertEquals("true", out.get(2).attributes().get("hasStackTrace"));
        assertEquals("RuntimeError", out.get(2).attributes().get("exceptionType"));
        assertTrue(out.get(2).message().contains("File \"/app/worker.py\", line 42"));
    }

    @Test void healthFlatComponentsAndMetadataArrays() {
        String flat = "{\"status\":\"DEGRADED\",\"service\":\"cloud-full-matrix\","
            + "\"components\":{\"api\":\"UP\",\"redis\":\"DOWN\",\"db\":\"DEGRADED\",\"ws\":true},"
            + "\"down_components\":[\"redis\"],\"degraded_components\":[\"db\"],"
            + "\"active_faults\":[\"redis-down\",\"db-slow\"]}";
        var out = new HealthSignalAdapter(mapper).parse(flat);
        assertEquals(1, out.size());
        assertEquals("ERROR", out.get(0).severity());
        assertEquals("UP", out.get(0).attributes().get("component.api"));
        assertEquals("DOWN", out.get(0).attributes().get("component.redis"));
        assertEquals("DEGRADED", out.get(0).attributes().get("component.db"));
        assertEquals("UP", out.get(0).attributes().get("component.ws"));
        assertEquals("redis", out.get(0).attributes().get("down_components"));
        assertEquals("db", out.get(0).attributes().get("degraded_components"));
        assertEquals("redis-down,db-slow", out.get(0).attributes().get("active_faults"));

        // 非对象 components 不抛异常
        var odd = new HealthSignalAdapter(mapper).parse("{\"status\":\"ok\",\"service\":\"s\",\"components\":\"none\"}");
        assertEquals("INFO", odd.get(0).severity());
    }

    @Test void prometheusWorkerHeartbeatAgeThresholds() {
        String payload = "worker_heartbeat_age_seconds{service=\"cfm\"} 2\n"
            + "worker_heartbeat_age_seconds{service=\"cfm\"} 12\n"
            + "worker_heartbeat_age_seconds{service=\"cfm\"} 18\n";
        var out = new PrometheusTextSignalAdapter().parse(payload);
        assertEquals("INFO", out.get(0).severity());
        assertEquals("WARN", out.get(1).severity());
        assertEquals("ERROR", out.get(2).severity());
    }
}
