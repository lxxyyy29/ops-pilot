package com.opspilot.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.spi.SignalAdapter;
import com.opspilot.common.spi.UniversalSignal;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Docker 事件适配器：把 Docker Engine 事件（GET /events 或
 * `docker events --format '{{json .}}'`，单条 JSON / NDJSON / JSON 数组）
 * 归一为通用信号，语言无关。容器 die 非零退出、OOM、健康检查 unhealthy
 * 是最有价值的故障证据；正常 start/stop 只记 INFO，不制造告警噪音。
 * 属性只白名单提取（容器名/镜像/退出码/compose 服务），不透传全部
 * labels，避免把 label 里可能夹带的敏感值带进证据链。
 */
@Component
public class DockerSignalAdapter implements SignalAdapter {

    private final ObjectMapper mapper;

    public DockerSignalAdapter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String source() {
        return "docker";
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
                for (JsonNode node : mapper.readTree(trimmed)) {
                    addIfContainer(out, node);
                }
                return out;
            }
        } catch (Exception ignored) {
            // 数组解析失败时退回逐行解析，不中断整批
        }
        for (String line : trimmed.split("\\R")) {
            if (line.isBlank()) {
                continue;
            }
            try {
                addIfContainer(out, mapper.readTree(line));
            } catch (Exception ignored) {
                // 无法解析的行跳过，与 SignalAdapter 契约一致
            }
        }
        return out;
    }

    private void addIfContainer(List<UniversalSignal> out, JsonNode node) {
        if (node == null || !node.isObject()) {
            return;
        }
        String type = text(node, "Type", "type");
        // 只收容器事件；image/network/volume 事件与故障证据无关。
        // 简化载荷没有 Type 时放行（{container, action, exitCode}）。
        if (type != null && !"container".equalsIgnoreCase(type)) {
            return;
        }
        JsonNode actor = node.path("Actor");
        JsonNode attrs = actor.path("Attributes");
        String action = firstNonBlank(
                text(node, "Action", "action", "status"),
                text(attrs, "action"));
        if (action == null) {
            return;
        }
        action = action.strip().toLowerCase();
        String container = stripSlash(firstNonBlank(
                text(attrs, "name"),
                text(node, "container", "name")));
        String image = firstNonBlank(text(attrs, "image"), text(node, "image", "from"));
        String exitCode = firstNonBlank(
                text(attrs, "exitCode"),
                text(node, "exitCode", "exit_code"));
        String service = firstNonBlank(
                text(attrs, "com.docker.compose.service"),
                text(node, "service"),
                container,
                image);

        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("action", action);
        if (container != null) attributes.put("container", container);
        if (image != null) attributes.put("image", image);
        if (exitCode != null) attributes.put("exitCode", exitCode);
        String project = text(attrs, "com.docker.compose.project");
        if (project != null) attributes.put("composeProject", project);
        String id = firstNonBlank(text(actor, "ID", "Id", "id"), text(node, "id", "containerId"));
        if (id != null) attributes.put("containerId", id.length() > 12 ? id.substring(0, 12) : id);

        StringBuilder message = new StringBuilder("docker container ");
        message.append(container == null ? (service == null ? "unknown" : service) : container)
                .append(' ').append(action);
        if (exitCode != null) {
            message.append(" exitCode=").append(exitCode);
        }
        out.add(new UniversalSignal(
                source(),
                service == null ? "unknown" : service,
                severity(action, exitCode),
                message.toString(),
                timestamp(node),
                attributes));
    }

    /** 严重度映射：OOM 最重；die 非零退出为错误；重启/暂停/销毁为警告；其余信息。 */
    static String severity(String action, String exitCode) {
        if (action.contains("oom")) {
            return "FATAL";
        }
        if (action.startsWith("health_status")) {
            return action.contains("unhealthy") ? "ERROR" : "INFO";
        }
        switch (action) {
            case "die", "exec_die" -> {
                if (exitCode == null) return "WARN";
                return "0".equals(exitCode.strip()) ? "INFO" : "ERROR";
            }
            case "restart", "pause", "destroy", "kill" -> {
                return "WARN";
            }
            default -> {
                return "INFO";
            }
        }
    }

    private String timestamp(JsonNode node) {
        String ts = text(node, "timestamp", "timeStamp", "Time");
        if (ts != null) {
            return ts;
        }
        JsonNode time = node.get("time");
        if (time != null && time.isNumber()) {
            return Instant.ofEpochSecond(time.asLong()).toString();
        }
        return null;
    }

    private static String stripSlash(String name) {
        if (name == null) return null;
        return name.startsWith("/") ? name.substring(1) : name;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.strip();
        }
        return null;
    }

    private static String text(JsonNode node, String... keys) {
        if (node == null) return null;
        for (String key : keys) {
            JsonNode v = node.get(key);
            if (v != null && !v.isNull() && !v.asText().isBlank()) {
                return v.asText();
            }
        }
        return null;
    }
}
