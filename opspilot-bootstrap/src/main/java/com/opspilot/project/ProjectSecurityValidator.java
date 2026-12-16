package com.opspilot.project;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 通用项目接入安全护栏（路径白名单、防软链接逃逸、容器名白名单正则、远端 URL 防 SSRF、Git URL 校验）
 */
@Component
public class ProjectSecurityValidator {

    private static final Pattern PROJECT_KEY_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_-]{1,63}$");
    private static final Pattern CONTAINER_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$");
    private static final Pattern SHELL_META_PATTERN = Pattern.compile("[;&|`$<>\\r\\n\\t]");
    private static final Set<String> BLOCKED_METADATA_HOSTS = Set.of(
            "169.254.169.254",
            "169.254.170.2",
            "metadata.google.internal",
            "metadata.goog",
            "metadata",
            "0.0.0.0",
            "fd00:ec2::254"
    );

    private final List<Path> allowedRoots;

    @Autowired
    public ProjectSecurityValidator(
            @Value("${opspilot.workspace.allowed-roots:C:\\workspace\\targets,C:\\workspace}") String allowedRootsRaw) {
        this.allowedRoots = parseAllowedRoots(allowedRootsRaw);
    }

    public ProjectSecurityValidator(List<Path> allowedRoots) {
        this.allowedRoots = allowedRoots.stream()
                .map(ProjectSecurityValidator::canonicalizeOrNormalize)
                .toList();
    }

    public void validateProjectKey(String projectKey) {
        if (projectKey == null || !PROJECT_KEY_PATTERN.matcher(projectKey.trim()).matches()) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD,
                    "projectKey 格式非法（仅允许 2-64 位字母、数字、短横线、下划线）: " + projectKey);
        }
    }

    /**
     * 校验本地路径必须落在服务端允许的白名单根目录内（防止 ../ 目录穿越与符号链接逃逸）
     */
    public Path validateLocalPath(String rawPath, boolean mustExist, boolean mustBeDirectory) {
        if (rawPath == null || rawPath.isBlank() || rawPath.indexOf('\0') >= 0) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "本地路径不能为空或包含非法字符");
        }
        Path candidate;
        try {
            candidate = Path.of(rawPath.trim()).toAbsolutePath().normalize();
        } catch (InvalidPathException ex) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "本地路径格式非法: " + rawPath);
        }

        Path resolved = candidate;
        if (Files.exists(candidate)) {
            try {
                resolved = candidate.toRealPath();
            } catch (IOException ex) {
                throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "无法解析真实路径: " + ex.getMessage());
            }
        } else if (mustExist) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "目标目录或文件不存在: " + rawPath);
        }

        if (mustExist && mustBeDirectory && !Files.isDirectory(resolved)) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "目标路径不是目录: " + rawPath);
        }

        if (allowedRoots.isEmpty()) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "服务端未配置 opspilot.workspace.allowed-roots，禁止读取本地目录");
        }

        boolean withinAllowed = false;
        for (Path root : allowedRoots) {
            if (resolved.startsWith(root)) {
                withinAllowed = true;
                break;
            }
        }
        if (!withinAllowed) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "安全沙箱拦截：路径超出服务端 allowed-roots 白名单范围: " + rawPath);
        }
        return resolved;
    }

    public void validateContainerName(String containerName) {
        if (containerName == null || containerName.isBlank()) {
            return;
        }
        if (!CONTAINER_NAME_PATTERN.matcher(containerName.trim()).matches()) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "容器名未通过白名单正则校验: " + containerName);
        }
    }

    /**
     * 校验远端 HTTP/HTTPS 地址（防 SSRF：仅允许 http/https，拦截云元数据与 link-local 地址）
     */
    public URI validateRemoteHttpUrl(String rawUrl, String fieldName) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, fieldName + " 不能为空");
        }
        String trimmed = rawUrl.trim();
        if (SHELL_META_PATTERN.matcher(trimmed).find()) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, fieldName + " 包含非法控制字符");
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, fieldName + " URL 格式非法: " + trimmed);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "SSRF 防护拦截：" + fieldName + " 仅允许 http/https 协议，拒绝: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, fieldName + " 缺少合法主机名");
        }
        validateHostAgainstSsrf(host, fieldName);
        return uri;
    }

    public void validateGitRepoUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return;
        }
        String trimmed = rawUrl.trim();
        if (trimmed.contains(" ") || SHELL_META_PATTERN.matcher(trimmed).find()) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "Git 仓库地址包含非法字符");
        }
        URI uri = validateRemoteHttpUrl(trimmed, "gitRepoUrl");
        if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "安全规范禁止在 gitRepoUrl 中内嵌明文用户名或密码");
        }
    }

    public void validateTcpEndpoint(String endpoint, String fieldName) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, fieldName + " 不能为空");
        }
        int colon = endpoint.lastIndexOf(':');
        if (colon <= 0 || colon == endpoint.length() - 1) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    fieldName + " 必须为 host:port 格式: " + endpoint);
        }
        String host = endpoint.substring(0, colon).trim();
        int port;
        try {
            port = Integer.parseInt(endpoint.substring(colon + 1).trim());
        } catch (NumberFormatException ex) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, fieldName + " 端口号非法: " + endpoint);
        }
        if (port < 1 || port > 65535) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, fieldName + " 端口超出 1-65535 范围");
        }
        validateHostAgainstSsrf(host, fieldName);
    }

    public List<Path> getAllowedRoots() {
        return allowedRoots;
    }

    private void validateHostAgainstSsrf(String rawHost, String fieldName) {
        String host = rawHost.toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (BLOCKED_METADATA_HOSTS.contains(host) || host.startsWith("169.254.")) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "SSRF 防护拦截：" + fieldName + " 禁止访问云元数据或链路本地地址: " + rawHost);
        }
        // 如果是数字 IP 字面量，拦截链路本地地址（169.254.0.0/16, fe80::/10）与 0.0.0.0
        if (host.matches("^[0-9.]+$") || host.contains(":")) {
            try {
                InetAddress addr = InetAddress.getByName(host);
                if (addr.isLinkLocalAddress() || addr.isAnyLocalAddress() || addr.isMulticastAddress()) {
                    throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                            "SSRF 防护拦截：" + fieldName + " 命中禁止访问的特殊网络地址: " + rawHost);
                }
            } catch (BizException ex) {
                throw ex;
            } catch (Exception ignored) {
                // 非法字面量交给后续校验处理
            }
        }
    }

    private static List<Path> parseAllowedRoots(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<Path> list = new ArrayList<>();
        for (String part : raw.split("[,;]")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                list.add(canonicalizeOrNormalize(Path.of(trimmed)));
            }
        }
        return List.copyOf(list);
    }

    private static Path canonicalizeOrNormalize(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        if (Files.exists(normalized)) {
            try {
                return normalized.toRealPath();
            } catch (IOException ignored) {
                return normalized;
            }
        }
        return normalized;
    }
}
