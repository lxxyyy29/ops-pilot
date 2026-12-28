package com.opspilot.project;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 接入自动识别框架指纹判定器：
 * 仅依据非敏感响应头、标准接口响应结构、错误页特征与 Prometheus 指标前缀打分；
 * 证据不足或存在冲突时明确判不准（typeConfident=false, type=GENERIC），不瞎猜。
 */
final class OnboardingFrameworkFingerprint {

    static final Set<String> SAFE_HEADER_NAMES = Set.of(
            "server",
            "x-powered-by",
            "x-application-context",
            "via",
            "x-fastapi-version"
    );

    private static final Map<String, String> TYPE_LABELS = Map.of(
            "JAVA_SPRING", "Java (Spring)",
            "PYTHON", "Python",
            "NODE", "Node.js",
            "GO", "Go",
            "GENERIC", "通用项目"
    );

    record SignalSample(
            String kind,
            String path,
            int statusCode,
            String contentType,
            Map<String, String> headers,
            String body
    ) {
    }

    record TypeDecision(
            String projectType,
            boolean confident,
            String confidence,
            String reason,
            List<String> detectedSignals
    ) {
    }

    private static final class EvidenceBucket {
        final String type;
        int score;
        final Set<String> reasons = new LinkedHashSet<>();

        EvidenceBucket(String type) {
            this.type = type;
        }

        void add(int weight, String reason) {
            if (reasons.add(reason)) {
                score += weight;
            }
        }
    }

    private OnboardingFrameworkFingerprint() {
    }

    static String labelOf(String type) {
        return TYPE_LABELS.getOrDefault(type == null ? "GENERIC" : type, "通用项目");
    }

    static Map<String, String> extractSafeHeaders(java.net.http.HttpHeaders httpHeaders) {
        Map<String, String> safe = new LinkedHashMap<>();
        if (httpHeaders == null) {
            return safe;
        }
        for (String name : SAFE_HEADER_NAMES) {
            httpHeaders.firstValue(name).ifPresent(val -> {
                String trimmed = val.trim();
                if (!trimmed.isEmpty() && trimmed.length() <= 120) {
                    safe.put(name, trimmed);
                }
            });
        }
        return safe;
    }

    static TypeDecision decide(boolean reachable, List<SignalSample> samples) {
        if (!reachable) {
            return new TypeDecision(
                    "GENERIC",
                    false,
                    "UNCERTAIN",
                    "服务当前无法连通，无法判断项目类型",
                    List.of()
            );
        }

        Map<String, EvidenceBucket> buckets = new LinkedHashMap<>();
        buckets.put("JAVA_SPRING", new EvidenceBucket("JAVA_SPRING"));
        buckets.put("PYTHON", new EvidenceBucket("PYTHON"));
        buckets.put("NODE", new EvidenceBucket("NODE"));
        buckets.put("GO", new EvidenceBucket("GO"));

        Set<String> allSignals = new LinkedHashSet<>();
        for (SignalSample s : samples) {
            if (s == null || s.statusCode() <= 0) {
                continue;
            }
            inspectHeaders(s.headers(), buckets, allSignals);
            inspectPathAndBody(s, buckets, allSignals);
        }

        List<EvidenceBucket> ranked = new ArrayList<>(buckets.values());
        ranked.sort(Comparator.comparingInt((EvidenceBucket b) -> b.score).reversed());

        EvidenceBucket top = ranked.get(0);
        EvidenceBucket second = ranked.get(1);

        if (top.score < 3) {
            return new TypeDecision(
                    "GENERIC",
                    false,
                    "UNCERTAIN",
                    "未检测到明确的框架特征（仅收到通用响应），判不准项目类型，请手动选择",
                    List.copyOf(allSignals)
            );
        }

        if (second.score >= 3 && (top.score - second.score) < 2) {
            String conflict = labelOf(top.type) + " 与 " + labelOf(second.type);
            return new TypeDecision(
                    "GENERIC",
                    false,
                    "UNCERTAIN",
                    "同时检测到多种框架特征（" + conflict + "），判不准项目类型，请手动选择",
                    List.copyOf(allSignals)
            );
        }

        boolean high = top.score >= 5;
        String joinedReasons = String.join("、", top.reasons.stream().limit(3).toList());
        String reason = high
                ? "已根据 " + joinedReasons + " 自动识别为 " + labelOf(top.type)
                : "根据 " + joinedReasons + " 推测为 " + labelOf(top.type) + "（可点击调整）";
        return new TypeDecision(
                top.type,
                true,
                high ? "HIGH" : "MEDIUM",
                reason,
                List.copyOf(top.reasons)
        );
    }

    private static void inspectHeaders(
            Map<String, String> headers,
            Map<String, EvidenceBucket> buckets,
            Set<String> allSignals) {
        if (headers == null || headers.isEmpty()) {
            return;
        }
        String appCtx = headers.getOrDefault("x-application-context", "");
        if (!appCtx.isEmpty()) {
            add(buckets, allSignals, "JAVA_SPRING", 4, "响应头 X-Application-Context");
        }
        String powered = headers.getOrDefault("x-powered-by", "").toLowerCase(Locale.ROOT);
        if (!powered.isEmpty()) {
            if (containsAny(powered, "express", "next.js", "nuxt", "koa", "nestjs", "hono", "fastify", "adonis")) {
                add(buckets, allSignals, "NODE", 5, "响应头 X-Powered-By: " + headers.get("x-powered-by"));
            } else if (containsAny(powered, "spring", "servlet", "jsp")) {
                add(buckets, allSignals, "JAVA_SPRING", 3, "响应头 X-Powered-By: " + headers.get("x-powered-by"));
            } else if (containsAny(powered, "python", "flask", "fastapi", "django")) {
                add(buckets, allSignals, "PYTHON", 4, "响应头 X-Powered-By: " + headers.get("x-powered-by"));
            } else if (containsAny(powered, "fiber", "gin", "echo", "golang")) {
                add(buckets, allSignals, "GO", 3, "响应头 X-Powered-By: " + headers.get("x-powered-by"));
            }
        }
        String fastapiVer = headers.getOrDefault("x-fastapi-version", "");
        if (!fastapiVer.isEmpty()) {
            add(buckets, allSignals, "PYTHON", 4, "响应头 X-FastAPI-Version");
        }
        String server = headers.getOrDefault("server", "").toLowerCase(Locale.ROOT);
        if (!server.isEmpty()) {
            if (containsAny(server, "tomcat", "jetty", "undertow", "spring")) {
                add(buckets, allSignals, "JAVA_SPRING", 3, "响应头 Server: " + headers.get("server"));
            } else if (containsAny(server, "python", "basehttp", "uvicorn", "gunicorn", "werkzeug", "fastapi", "flask", "django", "hypercorn", "daphne", "waitress", "tornado", "starlette")) {
                add(buckets, allSignals, "PYTHON", 4, "响应头 Server: " + headers.get("server"));
            } else if (containsAny(server, "express", "fastify", "node", "koa", "nextjs")) {
                add(buckets, allSignals, "NODE", 3, "响应头 Server: " + headers.get("server"));
            } else if (containsAny(server, "gin", "echo", "fiber", "golang")) {
                add(buckets, allSignals, "GO", 4, "响应头 Server: " + headers.get("server"));
            }
        }
    }

    private static void inspectPathAndBody(
            SignalSample s,
            Map<String, EvidenceBucket> buckets,
            Set<String> allSignals) {
        String path = s.path() == null ? "" : s.path().toLowerCase(Locale.ROOT);
        String body = s.body() == null ? "" : s.body();
        String lowerBody = body.toLowerCase(Locale.ROOT);
        String ct = s.contentType() == null ? "" : s.contentType().toLowerCase(Locale.ROOT);
        int code = s.statusCode();

        // Spring Actuator
        if (path.startsWith("/actuator")) {
            if (code == 401 || code == 403) {
                add(buckets, allSignals, "JAVA_SPRING", 3, "检测到受鉴权保护的 /actuator 端点");
            } else if (code >= 200 && code < 300 || code == 503) {
                if (path.equals("/actuator") && body.contains("\"_links\"") && body.contains("\"self\"")) {
                    add(buckets, allSignals, "JAVA_SPRING", 5, "Spring Actuator 索引结构 (/actuator)");
                } else if (path.equals("/actuator/health") && body.trim().startsWith("{")
                        && (body.contains("\"status\"") || body.contains("\"components\"") || body.contains("\"groups\""))) {
                    add(buckets, allSignals, "JAVA_SPRING", 5, "Spring Actuator 健康接口 (/actuator/health)");
                } else if (path.equals("/actuator/prometheus") && ProjectOnboardingService.isPrometheusMetrics(body)) {
                    add(buckets, allSignals, "JAVA_SPRING", 4, "Spring Actuator Prometheus 指标");
                } else if (path.equals("/actuator/info") && body.trim().startsWith("{")) {
                    add(buckets, allSignals, "JAVA_SPRING", 3, "Spring Actuator 信息接口 (/actuator/info)");
                }
            }
        }

        // FastAPI / OpenAPI
        if (path.equals("/openapi.json") && code >= 200 && code < 300 && body.trim().startsWith("{")) {
            if (body.contains("\"openapi\"") && body.contains("\"paths\"")) {
                if (body.contains("\"HTTPValidationError\"") || body.contains("\"ValidationError\"") || lowerBody.contains("fastapi")) {
                    add(buckets, allSignals, "PYTHON", 5, "FastAPI OpenAPI 描述 (/openapi.json)");
                } else {
                    allSignals.add("检测到 OpenAPI 描述 (/openapi.json)");
                }
            }
        }
        if (path.equals("/docs") && code >= 200 && code < 300 && ct.contains("text/html")) {
            if (lowerBody.contains("fastapi") || (lowerBody.contains("swagger-ui") && lowerBody.contains("/openapi.json"))) {
                add(buckets, allSignals, "PYTHON", 4, "FastAPI 接口文档页 (/docs)");
            }
        }

        // 错误页与 404 特征
        if (code == 404 || code == 405 || code == 500 || "CANARY".equals(s.kind())) {
            if (body.contains("Whitelabel Error Page")
                    || (body.trim().startsWith("{") && body.contains("\"timestamp\"") && body.contains("\"status\"")
                    && body.contains("\"error\"") && body.contains("\"path\"") && !body.contains("\"detail\""))) {
                add(buckets, allSignals, "JAVA_SPRING", 4, "Spring Boot 默认错误响应特征");
            }
            if (body.trim().startsWith("{") && body.contains("\"detail\"") && lowerBody.contains("not found")) {
                add(buckets, allSignals, "PYTHON", 4, "FastAPI/Starlette 404 响应特征");
            }
            if (ct.contains("text/html") && lowerBody.contains("the requested url was not found on the server")) {
                add(buckets, allSignals, "PYTHON", 4, "Flask/Werkzeug 404 错误页特征");
            }
            if (lowerBody.contains("using the urlconf defined in") || lowerBody.contains("django")) {
                add(buckets, allSignals, "PYTHON", 4, "Django 错误页特征");
            }
            if (body.contains("Cannot GET ") && ct.contains("text/html")) {
                add(buckets, allSignals, "NODE", 5, "Express 默认 404 响应特征");
            }
            if (body.trim().startsWith("{") && body.contains("\"statusCode\"") && body.contains("404") && body.contains("\"Route GET:")) {
                add(buckets, allSignals, "NODE", 5, "Fastify 默认 404 响应特征");
            }
            if (body.trim().startsWith("{") && body.contains("\"statusCode\"") && body.contains("404") && body.contains("\"Cannot GET ")) {
                add(buckets, allSignals, "NODE", 5, "NestJS 默认 404 响应特征");
            }
            if (ct.contains("text/plain") && body.strip().equals("404 page not found")) {
                add(buckets, allSignals, "GO", 4, "Go net/http 默认 404 响应特征");
            }
        }

        // Prometheus 指标前缀
        if ("METRICS".equals(s.kind()) && code >= 200 && code < 300 && ProjectOnboardingService.isPrometheusMetrics(body)) {
            if (containsAny(body, "jvm_memory_used_bytes", "jvm_gc_", "spring_security_", "http_server_requests_seconds")) {
                add(buckets, allSignals, "JAVA_SPRING", 4, "JVM / Spring 指标前缀");
            }
            if (containsAny(body, "python_gc_objects_collected_total", "python_info", "python_gc_collections_total")) {
                add(buckets, allSignals, "PYTHON", 4, "Python 指标前缀");
            }
            if (containsAny(body, "nodejs_eventloop_lag", "nodejs_heap_size_", "nodejs_version_info")) {
                add(buckets, allSignals, "NODE", 4, "Node.js 指标前缀");
            }
            if (containsAny(body, "go_goroutines", "go_memstats_", "go_gc_duration_seconds")) {
                add(buckets, allSignals, "GO", 4, "Go 运行时指标前缀");
            }
        }

        // 通用组件特征（弱信号，不单独决定框架）
        if ("HEALTH".equals(s.kind()) && code >= 200 && code < 400 && body.trim().startsWith("{")) {
            if (body.contains("\"components\"") && body.contains("\"diskSpace\"")) {
                add(buckets, allSignals, "JAVA_SPRING", 3, "Spring Boot diskSpace 健康组件");
            }
            if (body.contains("\"uptime\"") && body.contains("\"status\"")) {
                add(buckets, allSignals, "NODE", 1, "包含 uptime 字段");
            }
        }
    }

    private static void add(
            Map<String, EvidenceBucket> buckets,
            Set<String> allSignals,
            String type,
            int weight,
            String reason) {
        EvidenceBucket b = buckets.get(type);
        if (b != null) {
            b.add(weight, reason);
            allSignals.add(reason);
        }
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) {
                return true;
            }
        }
        return false;
    }
}
