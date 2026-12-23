package com.opspilot.adapter;

import com.opspilot.common.spi.SignalAdapter;
import com.opspilot.common.spi.UniversalSignal;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Prometheus exposition 文本适配器：/metrics 标准格式，全语言 exporter 通用。
 * 解析 `{label="value"}` 标签以提取 serviceName（优先级 service > service_name > app > application > job），
 * 只白名单透传安全标签；`up{...} 0` 视为 ERROR 便于自动关联活跃工单。
 */
@Component
public class PrometheusTextSignalAdapter implements SignalAdapter {

    private static final Pattern SAMPLE_PATTERN = Pattern.compile(
            "^([a-zA-Z_:][a-zA-Z0-9_:]*)(?:\\{([^}]*)})?\\s+([^\\s]+)(?:\\s+([^\\s]+))?$");
    private static final Pattern LABEL_PATTERN = Pattern.compile(
            "([a-zA-Z_][a-zA-Z0-9_]*)\\s*=\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
    private static final Set<String> SAFE_LABELS = Set.of(
            "service", "service_name", "app", "application", "job", "exported_job",
            "instance", "env", "status", "code", "method", "handler", "uri", "le", "quantile");

    @Override
    public String source() {
        return "prometheus";
    }

    @Override
    public List<UniversalSignal> parse(String payload) {
        List<UniversalSignal> out = new ArrayList<>();
        if (payload == null || payload.isBlank()) {
            return out;
        }
        for (String rawLine : payload.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            Matcher m = SAMPLE_PATTERN.matcher(line);
            if (!m.matches()) {
                continue;
            }
            String metric = m.group(1);
            String labelBlock = m.group(2);
            String value = m.group(3);
            String timestamp = m.group(4);

            Map<String, String> labels = parseLabels(labelBlock);
            String service = firstNonBlank(
                    labels.get("service"),
                    labels.get("service_name"),
                    labels.get("app"),
                    labels.get("application"),
                    labels.get("job"));
            if (service == null) {
                service = "unknown";
            }

            Map<String, String> attrs = new LinkedHashMap<>();
            attrs.put("metric", metric);
            attrs.put("value", value);
            labels.forEach((k, v) -> {
                if (SAFE_LABELS.contains(k) && v != null && !v.isBlank()) {
                    attrs.put(k, v);
                }
            });

            String severity = resolveSeverity(metric, value);
            String message = labelBlock == null || labelBlock.isBlank()
                    ? metric + "=" + value
                    : metric + "{" + labelBlock.trim() + "}=" + value;
            out.add(new UniversalSignal(source(), service, severity, message, timestamp, attrs));
        }
        return out;
    }

    static String resolveSeverity(String metric, String value) {
        if ("up".equals(metric) && isZeroValue(value)) {
            return "ERROR";
        }
        if (metric != null && ("fault_enabled".equals(metric) || metric.endsWith("_fault_enabled")) && isPositiveValue(value)) {
            return "ERROR";
        }
        return "INFO";
    }

    private static boolean isPositiveValue(String value) {
        if (value == null) return false;
        try {
            return Double.parseDouble(value) > 0.0;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static boolean isZeroValue(String value) {
        if (value == null) return false;
        try {
            return Double.parseDouble(value) == 0.0;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static Map<String, String> parseLabels(String labelBlock) {
        Map<String, String> map = new LinkedHashMap<>();
        if (labelBlock == null || labelBlock.isBlank()) {
            return map;
        }
        Matcher lm = LABEL_PATTERN.matcher(labelBlock);
        while (lm.find()) {
            String key = lm.group(1);
            String rawVal = lm.group(2)
                    .replace("\\\"", "\"")
                    .replace("\\n", "\n")
                    .replace("\\\\", "\\");
            map.put(key, rawVal);
        }
        return map;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }
}
