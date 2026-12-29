package com.opspilot.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsApiAudit;
import com.opspilot.alert.entity.OpsApiKey;
import com.opspilot.alert.mapper.OpsApiAuditMapper;
import com.opspilot.alert.mapper.OpsApiKeyMapper;
import com.opspilot.common.model.Result;
import com.opspilot.common.trace.TraceContext;
import com.opspilot.service.ApiKeyService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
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
 * 命中后先检查每日调用配额（超限直接 429 并落审计），未超限再按白名单角色写 SecurityContext 并落调用审计。
 */
@Component
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthenticationFilter.class);
    private static final Set<String> ALLOWED_ROLES = Set.of("VIEWER", "ONCALL_SRE", "ADMIN");
    private static final ObjectMapper JSON = new ObjectMapper();
    static final int HTTP_TOO_MANY_REQUESTS = 429;
    static final int QUOTA_EXCEEDED_CODE = 42900;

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
                Integer dailyQuota = key.getDailyQuota();
                if (dailyQuota != null && dailyQuota > 0 && isDailyQuotaExceededSafely(key.getId(), dailyQuota)) {
                    writeQuotaExceeded(resp, key.getKeyName(), dailyQuota);
                    recordAudit(key, req, HTTP_TOO_MANY_REQUESTS, System.currentTimeMillis() - start);
                    return;
                }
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
                recordAudit(key, req, resp.getStatus(), System.currentTimeMillis() - start);
            }
        }
    }

    private boolean isDailyQuotaExceededSafely(Long keyId, int dailyQuota) {
        try {
            long todayCalls = auditMapper.countTodayCalls(keyId);
            return ApiKeyService.isQuotaExceeded(dailyQuota, todayCalls);
        } catch (Exception ex) {
            // 查用量异常时按未超限放行（避免数据库瞬时抖动误伤正常调用），审计照落
            log.warn("查询 API Key 今日用量失败，暂按未超限放行: keyId={}, err={}", keyId, ex.getMessage());
            return false;
        }
    }

    private void writeQuotaExceeded(HttpServletResponse resp, String keyName, int dailyQuota) throws IOException {
        resp.setStatus(HTTP_TOO_MANY_REQUESTS);
        resp.setCharacterEncoding(StandardCharsets.UTF_8.name());
        resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
        String msg = "「" + keyName + "」今日调用配额已用完（上限 " + dailyQuota + " 次），请明天恢复后再试，或联系管理员调高上限。";
        resp.getWriter().write(JSON.writeValueAsString(
                new Result<>(QUOTA_EXCEEDED_CODE, msg, null, TraceContext.getTraceId(), System.currentTimeMillis())));
    }

    private void recordAudit(OpsApiKey key, HttpServletRequest req, int statusCode, long costMs) {
        try {
            OpsApiAudit audit = new OpsApiAudit();
            audit.setApiKeyId(key.getId());
            audit.setPrincipal("apikey:" + key.getKeyName());
            audit.setMethod(req.getMethod());
            audit.setPath(req.getRequestURI());
            audit.setStatusCode(statusCode);
            audit.setCostMs(costMs);
            auditMapper.insert(audit);
        } catch (Exception ignored) {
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
