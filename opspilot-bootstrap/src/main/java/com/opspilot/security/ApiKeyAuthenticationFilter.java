package com.opspilot.security;

import com.opspilot.alert.entity.OpsApiAudit;
import com.opspilot.alert.entity.OpsApiKey;
import com.opspilot.alert.mapper.OpsApiAuditMapper;
import com.opspilot.alert.mapper.OpsApiKeyMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * API Key 鉴权：X-OpsPilot-Api-Key 头，库中只存 SHA-256 哈希；
 * 命中后按白名单角色写 SecurityContext 并落调用审计（防脏角色越权）。
 */
@Component
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final Set<String> ALLOWED_ROLES = Set.of("VIEWER", "ONCALL_SRE", "ADMIN");

    private final OpsApiKeyMapper keyMapper;
    private final OpsApiAuditMapper auditMapper;

    public ApiKeyAuthenticationFilter(OpsApiKeyMapper keyMapper, OpsApiAuditMapper auditMapper) {
        this.keyMapper = keyMapper;
        this.auditMapper = auditMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest req,
            HttpServletResponse resp,
            FilterChain chain) throws ServletException, IOException {
        long start = System.currentTimeMillis();
        OpsApiKey key = null;
        String raw = req.getHeader("X-OpsPilot-Api-Key");
        if (raw != null && !raw.isBlank() && SecurityContextHolder.getContext().getAuthentication() == null) {
            try {
                key = keyMapper.selectEnabledByHash(sha256(raw.trim()));
            } catch (Exception ignored) {
                // 表未初始化或数据库瞬时异常时按未认证处理，不放行
            }
            if (key != null) {
                String role = normalizeRole(key.getRole());
                SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken(
                                "apikey:" + key.getKeyName(),
                                null,
                                List.of(new SimpleGrantedAuthority("ROLE_" + role))));
                try {
                    keyMapper.touch(key.getId());
                } catch (Exception ignored) {
                }
            }
        }
        try {
            chain.doFilter(req, resp);
        } finally {
            if (key != null) {
                try {
                    OpsApiAudit audit = new OpsApiAudit();
                    audit.setApiKeyId(key.getId());
                    audit.setPrincipal("apikey:" + key.getKeyName());
                    audit.setMethod(req.getMethod());
                    audit.setPath(req.getRequestURI());
                    audit.setStatusCode(resp.getStatus());
                    audit.setCostMs(System.currentTimeMillis() - start);
                    auditMapper.insert(audit);
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** 角色归一化并白名单校验，非法或空值一律收敛为最低权限 VIEWER。 */
    public static String normalizeRole(String raw) {
        if (raw == null || raw.isBlank()) {
            return "VIEWER";
        }
        String r = raw.trim().toUpperCase(Locale.ROOT);
        if (r.startsWith("ROLE_")) {
            r = r.substring(5);
        }
        return ALLOWED_ROLES.contains(r) ? r : "VIEWER";
    }

    public static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
