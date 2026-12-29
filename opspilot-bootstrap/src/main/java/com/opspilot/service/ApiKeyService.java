package com.opspilot.service;

import com.opspilot.alert.entity.OpsApiAudit;
import com.opspilot.alert.entity.OpsApiKey;
import com.opspilot.alert.mapper.OpsApiAuditMapper;
import com.opspilot.alert.mapper.OpsApiKeyMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.security.ApiKeyAuthenticationFilter;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * API Key 生命周期与调用审计统计服务。
 * 数据库仅保存 SHA-256 哈希；明文仅在创建响应中返回一次。
 */
@Service
public class ApiKeyService {

    private static final Set<String> VALID_ROLES = Set.of("VIEWER", "ONCALL_SRE", "ADMIN");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final OpsApiKeyMapper keyMapper;
    private final OpsApiAuditMapper auditMapper;

    public ApiKeyService(OpsApiKeyMapper keyMapper, OpsApiAuditMapper auditMapper) {
        this.keyMapper = keyMapper;
        this.auditMapper = auditMapper;
    }

    public record ApiKeyView(
            Long id,
            String keyName,
            String keyPrefix,
            String role,
            boolean enabled,
            LocalDateTime lastUsedAt,
            LocalDateTime createTime,
            long totalCalls,
            long errorCalls,
            long avgCostMs,
            int dailyQuota,
            long todayCalls
    ) {}

    public record CreatedApiKeyView(
            Long id,
            String keyName,
            String keyPrefix,
            String role,
            boolean enabled,
            int dailyQuota,
            String plainKey,
            LocalDateTime createTime
    ) {}

    /** 纯判定：配额 <= 0 或空永不限；今日调用数达到或超过上限即超限。 */
    public static boolean isQuotaExceeded(Integer dailyQuota, long todayCalls) {
        return dailyQuota != null && dailyQuota > 0 && todayCalls >= dailyQuota;
    }

    public static int normalizeDailyQuota(Integer dailyQuota) {
        if (dailyQuota == null) {
            return 0;
        }
        if (dailyQuota < 0) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "每日调用上限不能为负数");
        }
        return dailyQuota;
    }

    public CreatedApiKeyView createKey(String keyName, String role) {
        return createKey(keyName, role, 0);
    }

    public CreatedApiKeyView createKey(String keyName, String role, Integer dailyQuota) {
        String name = keyName == null ? "" : keyName.trim();
        if (name.isEmpty() || name.length() > 64) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "凭证名称长度须为 1–64 个字符");
        }
        String normalizedRole = role == null ? "VIEWER" : role.trim().toUpperCase(Locale.ROOT);
        if (normalizedRole.startsWith("ROLE_")) {
            normalizedRole = normalizedRole.substring(5);
        }
        if (!VALID_ROLES.contains(normalizedRole)) {
            throw new BizException(
                    ErrorCode.INVALID_ALERT_PAYLOAD,
                    "不支持的角色: " + role + "，可选: VIEWER / ONCALL_SRE / ADMIN");
        }
        int normalizedQuota = normalizeDailyQuota(dailyQuota);

        String plainKey = generatePlainKey();
        String prefix = plainKey.length() > 12 ? plainKey.substring(0, 12) : plainKey;
        OpsApiKey entity = new OpsApiKey();
        entity.setKeyName(name);
        entity.setKeyHash(ApiKeyAuthenticationFilter.sha256(plainKey));
        entity.setKeyPrefix(prefix);
        entity.setRole(normalizedRole);
        entity.setEnabled(1);
        entity.setDailyQuota(normalizedQuota);
        keyMapper.insert(entity);

        return new CreatedApiKeyView(
                entity.getId(),
                entity.getKeyName(),
                entity.getKeyPrefix(),
                entity.getRole(),
                true,
                normalizedQuota,
                plainKey,
                entity.getCreateTime());
    }

    public List<ApiKeyView> listKeys() {
        List<OpsApiKey> rows = keyMapper.selectAllOrdered();
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        Map<Long, long[]> usageMap = new HashMap<>();
        List<Map<String, Object>> stats = auditMapper.selectUsageStats();
        if (stats != null) {
            for (Map<String, Object> s : stats) {
                Long keyId = toLong(getIgnoreCase(s, "apiKeyId"));
                if (keyId == null) continue;
                long total = toPrimitiveLong(getIgnoreCase(s, "totalCalls"));
                long errors = toPrimitiveLong(getIgnoreCase(s, "errorCalls"));
                long avg = toPrimitiveLong(getIgnoreCase(s, "avgCostMs"));
                long today = toPrimitiveLong(getIgnoreCase(s, "todayCalls"));
                usageMap.put(keyId, new long[]{total, errors, avg, today});
            }
        }
        return rows.stream().map(k -> {
            long[] u = usageMap.getOrDefault(k.getId(), new long[]{0L, 0L, 0L, 0L});
            int quota = k.getDailyQuota() == null || k.getDailyQuota() <= 0 ? 0 : k.getDailyQuota();
            return new ApiKeyView(
                    k.getId(),
                    k.getKeyName(),
                    k.getKeyPrefix(),
                    ApiKeyAuthenticationFilter.normalizeRole(k.getRole()),
                    k.getEnabled() != null && k.getEnabled() == 1,
                    k.getLastUsedAt(),
                    k.getCreateTime(),
                    u[0],
                    u[1],
                    u[2],
                    quota,
                    u[3]);
        }).toList();
    }

    public int updateDailyQuota(Long id, Integer dailyQuota) {
        int normalized = normalizeDailyQuota(dailyQuota);
        if (id == null || keyMapper.updateDailyQuota(id, normalized) == 0) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "API Key 不存在: " + id);
        }
        return normalized;
    }

    public void setEnabled(Long id, boolean enabled) {
        if (id == null || keyMapper.updateEnabled(id, enabled ? 1 : 0) == 0) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "API Key 不存在: " + id);
        }
    }

    public void deleteKey(Long id) {
        if (id == null || keyMapper.deleteById(id) == 0) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "API Key 不存在: " + id);
        }
    }

    public List<OpsApiAudit> recentAudit(int limit) {
        int clamped = Math.min(Math.max(limit, 1), 200);
        List<OpsApiAudit> rows = auditMapper.selectRecent(clamped);
        return rows == null ? List.of() : rows;
    }

    static String generatePlainKey() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return "opk_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static Object getIgnoreCase(Map<String, Object> map, String key) {
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(v.toString());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static long toPrimitiveLong(Object v) {
        Long n = toLong(v);
        if (n != null) return n;
        if (v == null) return 0L;
        try {
            return Math.round(Double.parseDouble(v.toString()));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }
}
