package com.opspilot.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.spi.SignalAdapter;
import com.opspilot.common.spi.UniversalSignal;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 变更事件适配器（source=change，P1-2 变更关联）：
 * 兼容 4 类常见发布/代码变更载荷：
 * 1. GitHub Push Webhook（repository.name + commits[]）
 * 2. GitLab Push Webhook（project.name / path_with_namespace + commits[]）
 * 3. Jenkins / CI 发布事件（jobName / buildNumber / version / status / env）
 * 4. 通用 JSON 单条 / 数组 / NDJSON（service, commitSha, version, author, message, env, changedFiles）
 *
 * 严重度约定：正常提交/发布记 INFO，失败/回滚/中止记 WARN，避免误挂进 ERROR/FATAL 报错证据规则；
 * 属性仅白名单提取，绝不透传 Webhook header、密钥或完整 diff。
 */
@Component
public class ChangeSignalAdapter implements SignalAdapter {

    private static final int MAX_CHANGED_FILES = 10;
    private final ObjectMapper mapper;

    public ChangeSignalAdapter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String source() {
        return "change";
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
        JsonNode commits = node.get("commits");
        if (commits != null && commits.isArray() && !commits.isEmpty()) {
            parseGitPush(out, node, commits);
            return;
        }
        parseDeployOrGeneric(out, node);
    }

    private void parseGitPush(List<UniversalSignal> out, JsonNode root, JsonNode commits) {
        String service = firstNonBlank(
                text(root, "service", "serviceName", "service_name"),
                text(root.path("repository"), "name"),
                text(root.path("project"), "name", "path_with_namespace"),
                "unknown");
        String ref = text(root, "ref");
        String branch = ref != null && ref.startsWith("refs/heads/") ? ref.substring("refs/heads/".length()) : ref;
        String env = text(root, "env", "environment");
        String pushAuthor = firstNonBlank(
                text(root.path("pusher"), "name"),
                text(root, "user_name", "author"));

        for (JsonNode c : commits) {
            if (c == null || !c.isObject()) {
                continue;
            }
            String sha = firstNonBlank(text(c, "id", "sha", "commitSha", "commit"));
            String shortSha = sha != null && sha.length() > 12 ? sha.substring(0, 12) : sha;
            String rawMsg = firstNonBlank(text(c, "message", "title", "summary"), "git commit");
            String firstLine = rawMsg.split("\\R", 2)[0].strip();
            String author = firstNonBlank(
                    text(c.path("author"), "name", "username"),
                    text(c, "author"),
                    pushAuthor);
            String url = safeUrl(text(c, "url"));
            String ts = text(c, "signalTime", "signal_time", "timestamp", "time", "@timestamp");
            List<String> files = collectFiles(c);

            Map<String, String> attrs = new LinkedHashMap<>();
            attrs.put("kind", "git_commit");
            if (shortSha != null) attrs.put("commitSha", shortSha);
            if (author != null) attrs.put("author", truncate(author, 64));
            if (branch != null) attrs.put("branch", truncate(branch, 64));
            if (env != null) attrs.put("env", truncate(env, 32));
            if (url != null) attrs.put("url", url);
            if (!files.isEmpty()) attrs.put("changedFiles", String.join(",", files));

            String msg = (shortSha != null ? shortSha + " " : "") + truncate(firstLine, 240);
            out.add(new UniversalSignal(source(), service, "INFO", msg, ts, attrs));
        }
    }

    private void parseDeployOrGeneric(List<UniversalSignal> out, JsonNode node) {
        String service = firstNonBlank(
                text(node, "service", "serviceName", "service_name", "app", "application", "jobName", "job"),
                text(node.path("repository"), "name"),
                text(node.path("project"), "name"));
        String sha = text(node, "commitSha", "commit_sha", "gitCommit", "sha", "commit", "id");
        String shortSha = sha != null && sha.length() > 12 ? sha.substring(0, 12) : sha;
        String version = text(node, "version", "tag", "release", "imageTag", "image_tag");
        String author = firstNonBlank(
                text(node, "author", "deployer", "actor", "triggeredBy", "user"),
                text(node.path("author"), "name"));
        String env = text(node, "env", "environment", "stage");
        String branch = text(node, "branch", "ref");
        String buildNumber = text(node, "buildNumber", "build_number", "buildId");
        String deployStatus = text(node, "status", "deployStatus", "result", "state");
        String kind = firstNonBlank(
                text(node, "kind", "eventType", "changeType"),
                (buildNumber != null || version != null || deployStatus != null) ? "ci_deploy" : "change");
        String url = safeUrl(text(node, "url", "buildUrl", "compareUrl"));
        String ts = text(node, "signalTime", "signal_time", "timestamp", "time", "@timestamp", "deployedAt", "createdAt");
        String summary = firstNonBlank(text(node, "message", "summary", "description", "title"));
        List<String> files = collectFiles(node);

        // 完全无识别字段的垃圾 JSON 直接跳过
        if (service == null && shortSha == null && version == null && summary == null) {
            return;
        }

        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("kind", kind);
        if (shortSha != null) attrs.put("commitSha", shortSha);
        if (version != null) attrs.put("version", truncate(version, 64));
        if (author != null) attrs.put("author", truncate(author, 64));
        if (env != null) attrs.put("env", truncate(env, 32));
        if (branch != null) attrs.put("branch", truncate(branch, 64));
        if (buildNumber != null) attrs.put("buildNumber", truncate(buildNumber, 32));
        if (deployStatus != null) attrs.put("deployStatus", truncate(deployStatus, 32));
        if (url != null) attrs.put("url", url);
        if (!files.isEmpty()) attrs.put("changedFiles", String.join(",", files));

        StringBuilder msg = new StringBuilder();
        msg.append(kind);
        if (version != null) msg.append(" v=").append(version);
        if (shortSha != null) msg.append(" sha=").append(shortSha);
        if (deployStatus != null) msg.append(" status=").append(deployStatus);
        if (summary != null) msg.append(" ").append(truncate(summary.split("\\R", 2)[0], 200));

        out.add(new UniversalSignal(
                source(),
                service == null ? "unknown" : service,
                severity(deployStatus),
                msg.toString().strip(),
                ts,
                attrs));
    }

    private static String severity(String deployStatus) {
        if (deployStatus == null) {
            return "INFO";
        }
        String s = deployStatus.toLowerCase(Locale.ROOT);
        if (s.contains("fail") || s.contains("error") || s.contains("rollback") || s.contains("abort")) {
            return "WARN";
        }
        return "INFO";
    }

    private static List<String> collectFiles(JsonNode node) {
        Set<String> files = new LinkedHashSet<>();
        for (String field : List.of("changedFiles", "changed_files", "files", "added", "modified", "removed")) {
            JsonNode arr = node.get(field);
            if (arr != null && arr.isArray()) {
                for (JsonNode f : arr) {
                    if (files.size() >= MAX_CHANGED_FILES) {
                        return List.copyOf(files);
                    }
                    String p = f.isTextual() ? f.asText() : text(f, "path", "filename");
                    if (p != null && !p.isBlank()) {
                        files.add(truncate(p.strip(), 120));
                    }
                }
            }
        }
        return List.copyOf(files);
    }

    private static String safeUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String t = raw.strip();
        if (t.startsWith("http://") || t.startsWith("https://")) {
            return truncate(t, 256);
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
