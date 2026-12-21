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
import java.util.Set;

/**
 * Kubernetes Event 适配器（source=k8s）：把集群事件归一为通用信号，
 * 让 OOMKilling / CrashLoopBackOff / 调度失败等平台级故障证据与
 * 应用日志、Docker、变更事件进同一条证据链（Datadog / Grafana 均把
 * K8s 事件作一等信号源，此前 OpsPilot 缺这一类）。
 *
 * 兼容两种形态，单条 / JSON 数组 / List.items / NDJSON 均可：
 * 1. core v1 Event：involvedObject + reason + message + type +
 *    count + firstTimestamp/lastTimestamp + source.component
 * 2. events.k8s.io/v1 Event：regarding + reason + note + type +
 *    series.count + eventTime + action + reportingComponent
 * 另兼容 watch 包装 {type: ADDED/MODIFIED, object: {...Event}}。
 *
 * 严重度：OOMKilling→FATAL；Warning 且 reason 属已知故障类→ERROR；
 * 其余 Warning→WARN；Normal→INFO（不制造告警噪音）。
 * 属性仅白名单提取（reason/namespace/kind/name/count/action/
 * reportingComponent），不透传全部 labels/annotations，避免把其中
 * 可能夹带的敏感值带进证据链。垃圾载荷跳过，不抛异常中断整批。
 */
@Component
public class K8sSignalAdapter implements SignalAdapter {

    /** Warning 时记 ERROR 的已知故障 reason（OOMKilling 单独记 FATAL）。 */
    private static final Set<String> ERROR_REASONS = Set.of(
            "BackOff", "CrashLoopBackOff", "FailedScheduling", "Unhealthy",
            "FailedMount", "ImagePullBackOff", "ErrImagePull", "Evicted",
            "Failed", "FailedCreate", "FailedCreatePodContainer",
            "FailedCreatePodSandBox", "FailedAttachVolume",
            "FailedDetachVolume", "FailedMapVolume", "FailedSync",
            "NetworkNotReady", "NodeNotReady", "OOMKilled");

    private final ObjectMapper mapper;

    public K8sSignalAdapter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String source() {
        return "k8s";
    }

    @Override
    public List<UniversalSignal> parse(String payload) {
        List<UniversalSignal> out = new ArrayList<>();
        if (payload == null || payload.isBlank()) {
            return out;
        }
        String trimmed = payload.strip();
        try {
            if (trimmed.startsWith("[")) {
                for (JsonNode item : mapper.readTree(trimmed)) {
                    parseNode(out, item);
                }
                return out;
            }
            if (trimmed.startsWith("{")) {
                JsonNode root = mapper.readTree(trimmed);
                if (root.isObject()) {
                    parseNode(out, root);
                    return out;
                }
            }
        } catch (Exception ignored) {
            // 退回 NDJSON 逐行容错解析
        }
        for (String line : trimmed.split("\\R")) {
            if (line.isBlank()) {
                continue;
            }
            try {
                parseNode(out, mapper.readTree(line));
            } catch (Exception ignored) {
                // 单行坏载荷跳过，不中断整批
            }
        }
        return out;
    }

    private void parseNode(List<UniversalSignal> out, JsonNode node) {
        if (node == null || !node.isObject()) {
            return;
        }
        // List / EventList：展开 items
        JsonNode items = node.get("items");
        if (items != null && items.isArray()) {
            for (JsonNode item : items) {
                parseNode(out, item);
            }
            return;
        }
        // watch 包装：{type: ADDED/MODIFIED/DELETED, object: {...}}
        JsonNode object = node.get("object");
        if (object != null && object.isObject() && isEventLike(object)) {
            parseEvent(out, object);
            return;
        }
        parseEvent(out, node);
    }

    private void parseEvent(List<UniversalSignal> out, JsonNode node) {
        if (!isEventLike(node)) {
            return;
        }
        JsonNode involved = firstObject(node.get("involvedObject"), node.get("regarding"));
        JsonNode metadata = node.path("metadata");
        String reason = text(node, "reason");
        String type = text(node, "type");
        String kind = involved == null ? null : text(involved, "kind");
        String name = involved == null ? null : text(involved, "name");
        String namespace = firstNonBlank(
                involved == null ? null : text(involved, "namespace"),
                text(metadata, "namespace"));
        String service = serviceName(involved, metadata, kind, name, namespace);

        Map<String, String> attributes = new LinkedHashMap<>();
        if (reason != null) attributes.put("reason", truncate(reason, 64));
        if (namespace != null) attributes.put("namespace", truncate(namespace, 64));
        if (kind != null) attributes.put("kind", truncate(kind, 64));
        if (name != null) attributes.put("name", truncate(name, 128));
        String count = count(node);
        if (count != null) attributes.put("count", count);
        String action = text(node, "action");
        if (action != null) attributes.put("action", truncate(action, 64));
        String reporting = firstNonBlank(
                text(node, "reportingComponent", "reportingController"),
                text(node.path("source"), "component"));
        if (reporting != null) attributes.put("reportingComponent", truncate(reporting, 64));

        String message = firstNonBlank(text(node, "message", "note"));
        if (message == null) {
            StringBuilder sb = new StringBuilder("k8s event");
            if (reason != null) sb.append(' ').append(reason);
            if (kind != null) sb.append(' ').append(kind);
            if (name != null) sb.append('/').append(name);
            message = sb.toString();
        }

        out.add(new UniversalSignal(
                source(),
                service,
                severity(type, reason),
                truncate(message, 500),
                timestamp(node, metadata),
                attributes));
    }

    /** 是否像一条 K8s Event：有 reason，或有 involvedObject/regarding 且带 type/message/note。 */
    private static boolean isEventLike(JsonNode node) {
        if (node == null || !node.isObject()) {
            return false;
        }
        String kind = text(node, "kind");
        if (kind != null && !"Event".equals(kind) && text(node, "reason") == null) {
            return false; // Pod/Service 等非 Event 对象直接跳过
        }
        if (text(node, "reason") != null) {
            return true;
        }
        boolean hasInvolved = node.hasNonNull("involvedObject") || node.hasNonNull("regarding");
        return hasInvolved
                && (text(node, "type") != null || text(node, "message", "note") != null);
    }

    static String severity(String type, String reason) {
        if (type != null && "Normal".equalsIgnoreCase(type.strip())) {
            return "INFO";
        }
        if (reason != null && "OOMKilling".equals(reason.strip())) {
            return "FATAL";
        }
        boolean warning = type != null && "Warning".equalsIgnoreCase(type.strip());
        if (reason != null && ERROR_REASONS.contains(reason.strip()) && (warning || type == null)) {
            return "ERROR";
        }
        return warning ? "WARN" : "INFO";
    }

    /**
     * 服务名：优先 involvedObject/regarding（及 metadata）labels 的
     * app / app.kubernetes.io/name；缺失时用对象名去掉 Pod 哈希后缀的
     * 保守规则；实在没有用 namespace/kind；再没有 unknown。
     */
    private static String serviceName(JsonNode involved, JsonNode metadata,
                                      String kind, String name, String namespace) {
        String fromLabels = firstNonBlank(
                label(involved, "app"), label(involved, "app.kubernetes.io/name"),
                label(metadata, "app"), label(metadata, "app.kubernetes.io/name"));
        if (fromLabels != null) {
            return truncate(fromLabels, 128);
        }
        if (name != null) {
            return truncate(stripPodHash(kind, name), 128);
        }
        if (namespace != null && kind != null) {
            return namespace + "/" + kind;
        }
        if (namespace != null) {
            return namespace;
        }
        return kind == null ? "unknown" : kind;
    }

    private static String label(JsonNode owner, String key) {
        if (owner == null || !owner.isObject()) {
            return null;
        }
        return text(owner.path("labels"), key);
    }

    /**
     * 保守去 Pod 哈希后缀，仅对 Pod（或 kind 缺失）生效：
     * Deployment Pod {@code pay-api-7d9f8c6b5-x2k9p} → {@code pay-api}
     * （末段 5 位 + 次末段 8~10 位小写字母数字）；Job Pod
     * {@code backup-abc12} → {@code backup}（末段 5 位且字母数字混合）。
     * 不满足形态一律原样返回，宁可保留全名也不误伤真实服务名。
     */
    static String stripPodHash(String kind, String name) {
        if (kind != null && !"Pod".equalsIgnoreCase(kind)) {
            return name;
        }
        String[] parts = name.split("-");
        if (parts.length >= 3
                && isHashSegment(parts[parts.length - 1], 5, 5)
                && isHashSegment(parts[parts.length - 2], 8, 10)) {
            return String.join("-", java.util.Arrays.copyOf(parts, parts.length - 2));
        }
        if (parts.length >= 2) {
            String last = parts[parts.length - 1];
            if (isHashSegment(last, 5, 5) && hasLetterAndDigit(last)) {
                return String.join("-", java.util.Arrays.copyOf(parts, parts.length - 1));
            }
        }
        return name;
    }

    private static boolean isHashSegment(String s, int min, int max) {
        if (s.length() < min || s.length() > max) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'))) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasLetterAndDigit(String s) {
        boolean letter = false;
        boolean digit = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            letter |= c >= 'a' && c <= 'z';
            digit |= c >= '0' && c <= '9';
        }
        return letter && digit;
    }

    private static String count(JsonNode node) {
        String count = firstNonBlank(
                text(node, "count", "deprecatedCount"),
                text(node.path("series"), "count"));
        if (count == null) {
            return null;
        }
        try {
            long value = Long.parseLong(count.strip());
            return value > 0 ? Long.toString(value) : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String timestamp(JsonNode node, JsonNode metadata) {
        return firstNonBlank(
                text(node, "eventTime", "lastTimestamp", "firstTimestamp"),
                text(node.path("series"), "lastObservedTime"),
                text(metadata, "creationTimestamp"));
    }

    private static JsonNode firstObject(JsonNode... nodes) {
        for (JsonNode node : nodes) {
            if (node != null && node.isObject()) {
                return node;
            }
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.strip();
            }
        }
        return null;
    }

    private static String text(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) {
            return null;
        }
        for (String key : keys) {
            JsonNode v = node.get(key);
            if (v != null && !v.isNull() && !v.asText().isBlank()) {
                return v.asText().strip();
            }
        }
        return null;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) : s;
    }
}
