package com.opspilot.project.probe;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 只读安全脱敏与敏感文件黑名单守卫：
 * 1. 严禁读取 .env / *.key / *.pem / *.p12 / *.jks / id_rsa / *secret* 等高敏文件
 * 2. 所有日志、配置、源码片段进入 EvidenceLedger 前统一执行确定性正则脱敏
 */
@Component
public class SensitiveDataRedactor {

    public static final String MASK = "***REDACTED***";

    private static final Pattern KV_SECRET_PATTERN = Pattern.compile(
            "(?i)(\\b(?:password|passwd|pwd|secret|api[_-]?key|access[_-]?key(?:[_-]?secret)?|private[_-]?key|client[_-]?secret|token|auth[_-]?token|refresh[_-]?token|bearer[_-]?token|ak|sk)\\b\\s*[:=]\\s*)([\"']?)([^\\s,\"';}{\\]\\r\\n]{2,})\\2"
    );
    private static final Pattern BEARER_HEADER_PATTERN = Pattern.compile(
            "(?i)(Authorization\\s*[:=]\\s*(?:Bearer|Basic|Token)\\s+)([^\\s,\"';\\r\\n]+)"
    );
    private static final Pattern URL_CREDENTIAL_PATTERN = Pattern.compile(
            "(?i)((?:jdbc:[a-z0-9]+:)?(?:https?|redis|rediss|mongodb|amqp|postgresql|mysql)://[^:/\\s@]*:)([^@\\s/]+)(@)"
    );
    private static final Pattern OPENAI_SK_PATTERN = Pattern.compile(
            "\\b(sk-[A-Za-z0-9_-]{12,})\\b"
    );
    private static final Pattern QUERY_PASSWORD_PATTERN = Pattern.compile(
            "(?i)([?&](?:password|passwd|pwd|token|api_key|apikey|secret)=)([^&\\s\"']+)"
    );

    /**
     * 强拦截敏感文件读取
     */
    public void assertFileReadable(Path filePath) {
        if (filePath == null || filePath.getFileName() == null) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED, "文件路径非法");
        }
        String fileName = filePath.getFileName().toString().toLowerCase(Locale.ROOT);
        String fullLower = filePath.toString().replace('\\', '/').toLowerCase(Locale.ROOT);

        if (fileName.equals(".env")
                || fileName.startsWith(".env.")
                || fileName.endsWith(".key")
                || fileName.endsWith(".pem")
                || fileName.endsWith(".p12")
                || fileName.endsWith(".pfx")
                || fileName.endsWith(".jks")
                || fileName.endsWith(".keystore")
                || fileName.startsWith("id_rsa")
                || fileName.startsWith("id_ed25519")
                || fileName.contains("secret")
                || fileName.contains("credential")
                || fullLower.contains("/.ssh/")) {
            throw new BizException(ErrorCode.PROJECT_SECURITY_BLOCKED,
                    "敏感文件黑名单拦截：禁止读取密钥或环境凭证文件 " + filePath.getFileName());
        }
    }

    public RedactionResult redactWithFlag(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new RedactionResult("", false);
        }
        String out = KV_SECRET_PATTERN.matcher(raw).replaceAll("$1$2" + MASK + "$2");
        out = BEARER_HEADER_PATTERN.matcher(out).replaceAll("$1" + MASK);
        out = URL_CREDENTIAL_PATTERN.matcher(out).replaceAll("$1" + MASK + "$3");
        out = OPENAI_SK_PATTERN.matcher(out).replaceAll(MASK);
        out = QUERY_PASSWORD_PATTERN.matcher(out).replaceAll("$1" + MASK);
        return new RedactionResult(out, !out.equals(raw));
    }

    public String redact(String raw) {
        return redactWithFlag(raw).text();
    }

    public record RedactionResult(String text, boolean redacted) {
    }
}
