package com.opspilot.project;

import java.util.Locale;
import java.util.Optional;

/**
 * 统一解析远端日志拉取与自愈 Webhook 的自定义鉴权头环境变量语法：
 * - "ENV_VAR" → Authorization: Bearer ${ENV_VAR}（若值已以 "Bearer " 开头则原样使用）
 * - "Header-Name:ENV_VAR" → Header-Name: ${ENV_VAR}（拦截 host/cookie/content-length/transfer-encoding/connection 危险头）
 */
public final class AuthHeaderResolver {

    public record ResolvedHeader(String name, String value) {
    }

    private AuthHeaderResolver() {
    }

    public static boolean isAllowedHeaderName(String headerName) {
        if (headerName == null || !headerName.matches("[A-Za-z0-9-]+")) {
            return false;
        }
        String lower = headerName.toLowerCase(Locale.ROOT);
        return !lower.equals("host")
                && !lower.equals("content-length")
                && !lower.equals("transfer-encoding")
                && !lower.equals("connection")
                && !lower.equals("cookie");
    }

    public static Optional<ResolvedHeader> resolveFromEnv(String authHeaderEnv) {
        return resolve(authHeaderEnv, System::getenv);
    }

    public static Optional<ResolvedHeader> resolve(
            String authHeaderEnv,
            java.util.function.Function<String, String> envLookup) {
        if (authHeaderEnv == null || authHeaderEnv.isBlank() || envLookup == null) {
            return Optional.empty();
        }
        String spec = authHeaderEnv.trim();
        String headerName = "Authorization";
        String envName = spec;
        int colon = spec.indexOf(':');
        if (colon > 0) {
            headerName = spec.substring(0, colon).trim();
            envName = spec.substring(colon + 1).trim();
        }
        if (envName.isEmpty() || !isAllowedHeaderName(headerName)) {
            return Optional.empty();
        }
        String tokenVal = envLookup.apply(envName);
        if (tokenVal == null || tokenVal.isBlank()) {
            return Optional.empty();
        }
        String headerVal = "Authorization".equalsIgnoreCase(headerName)
                ? (tokenVal.startsWith("Bearer ") ? tokenVal : "Bearer " + tokenVal)
                : tokenVal;
        return Optional.of(new ResolvedHeader(headerName, headerVal));
    }
}
