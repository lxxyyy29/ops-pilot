package com.opspilot.notify;

import com.opspilot.common.enums.NotifyEventType;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.NotificationChannel;
import com.opspilot.common.spi.NotificationChannel.NotificationChannelConfig;
import com.opspilot.notify.NotifyChannelModels.ChannelTypeInfo;
import com.opspilot.notify.NotifyChannelModels.ChannelUpsertRequest;
import com.opspilot.notify.NotifyChannelModels.ChannelView;
import com.opspilot.notify.NotifyChannelModels.DeliveryRecord;
import com.opspilot.notify.NotifyChannelModels.StoredChannel;
import com.opspilot.project.ProjectSecurityValidator;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 通知渠道配置 CRUD、密钥加密落库、审批人白名单与投递日志管理。
 */
@Service
public class NotifyChannelService {

    private static final List<String> DEFAULT_EVENTS = List.of(
            NotifyEventType.TICKET_CREATED.name(),
            NotifyEventType.RCA_READY.name(),
            NotifyEventType.PENDING_APPROVAL.name(),
            NotifyEventType.EXECUTION_RESULT.name(),
            NotifyEventType.MANUAL_REQUIRED.name()
    );

    private final JdbcTemplate jdbc;
    private final NotifyCrypto crypto;
    private final ProjectSecurityValidator securityValidator;
    private final Map<String, NotificationChannel> channelsByType;

    public NotifyChannelService(
            @Qualifier("opspilotJdbcTemplate") JdbcTemplate jdbc,
            NotifyCrypto crypto,
            ProjectSecurityValidator securityValidator,
            List<NotificationChannel> channelBeans) {
        this.jdbc = jdbc;
        this.crypto = crypto;
        this.securityValidator = securityValidator;
        Map<String, NotificationChannel> map = new LinkedHashMap<>();
        for (NotificationChannel ch : channelBeans) {
            map.put(ch.type().toLowerCase(Locale.ROOT), ch);
        }
        this.channelsByType = Map.copyOf(map);
    }

    public List<ChannelTypeInfo> listSupportedTypes() {
        return channelsByType.values().stream()
                .map(c -> new ChannelTypeInfo(
                        c.type(),
                        c.displayName(),
                        c.supportsInteractiveApproval(),
                        c.supportsWebhookSecret(),
                        c.capabilityHint()))
                .toList();
    }

    public NotificationChannel requireAdapter(String type) {
        String key = type == null ? "" : type.trim().toLowerCase(Locale.ROOT);
        NotificationChannel ch = channelsByType.get(key);
        if (ch == null) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD,
                    "不支持的通知渠道类型: " + type + "，可选: " + channelsByType.keySet());
        }
        return ch;
    }

    public List<ChannelView> listChannels() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, channel_name, channel_type, webhook_url,
                       secret_enc, callback_secret_enc, interactive_enabled, enabled,
                       subscribed_events, project_key, approver_allowlist, create_time, update_time
                FROM ops_notify_channel
                ORDER BY id DESC
                """);
        Map<Long, long[]> stats = loadDeliveryStats();
        return rows.stream().map(r -> toChannelView(r, stats)).toList();
    }

    public ChannelView createChannel(ChannelUpsertRequest req) {
        String name = validateName(req.channelName());
        NotificationChannel adapter = requireAdapter(req.channelType());
        String url = validateWebhookUrl(req.webhookUrl());
        String events = normalizeEvents(req.subscribedEvents());
        String projectKey = normalizeProjectKey(req.projectKey());
        String allowlist = normalizeAllowlist(req.approverAllowlist());

        String secretEnc = adapter.supportsWebhookSecret() ? crypto.encrypt(blankToNull(req.webhookSecret())) : null;
        String callbackSecretEnc = adapter.supportsInteractiveApproval()
                ? crypto.encrypt(blankToNull(req.callbackSecret()))
                : null;
        boolean interactive = adapter.supportsInteractiveApproval()
                && Boolean.TRUE.equals(req.interactiveEnabled())
                && callbackSecretEnc != null;
        boolean enabled = req.enabled() == null || req.enabled();

        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO ops_notify_channel
                        (channel_name, channel_type, webhook_url, secret_enc, callback_secret_enc,
                         interactive_enabled, enabled, subscribed_events, project_key, approver_allowlist)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, name);
            ps.setString(2, adapter.type());
            ps.setString(3, url);
            ps.setString(4, secretEnc);
            ps.setString(5, callbackSecretEnc);
            ps.setInt(6, interactive ? 1 : 0);
            ps.setInt(7, enabled ? 1 : 0);
            ps.setString(8, events);
            ps.setString(9, projectKey);
            ps.setString(10, allowlist);
            return ps;
        }, kh);

        Long id = kh.getKey() != null ? kh.getKey().longValue() : null;
        return getChannelView(id);
    }

    public ChannelView updateChannel(Long id, ChannelUpsertRequest req) {
        StoredChannel existing = requireStoredChannel(id);
        NotificationChannel adapter = requireAdapter(
                req.channelType() != null && !req.channelType().isBlank() ? req.channelType() : existing.channelType());
        String name = validateName(req.channelName());
        String url = validateWebhookUrl(req.webhookUrl());
        String events = normalizeEvents(req.subscribedEvents());
        String projectKey = normalizeProjectKey(req.projectKey());
        String allowlist = normalizeAllowlist(req.approverAllowlist());

        // 留空保留原有密文，便于用户只修改订阅事件或启用状态时不用重填密钥
        String secretEnc = adapter.supportsWebhookSecret()
                ? (blankToNull(req.webhookSecret()) != null ? crypto.encrypt(req.webhookSecret()) : existing.secretEnc())
                : null;
        String callbackSecretEnc = adapter.supportsInteractiveApproval()
                ? (blankToNull(req.callbackSecret()) != null ? crypto.encrypt(req.callbackSecret()) : existing.callbackSecretEnc())
                : null;
        boolean interactive = adapter.supportsInteractiveApproval()
                && Boolean.TRUE.equals(req.interactiveEnabled())
                && callbackSecretEnc != null;
        boolean enabled = req.enabled() != null ? req.enabled() : existing.enabled();

        jdbc.update("""
                UPDATE ops_notify_channel
                SET channel_name = ?, channel_type = ?, webhook_url = ?,
                    secret_enc = ?, callback_secret_enc = ?, interactive_enabled = ?,
                    enabled = ?, subscribed_events = ?, project_key = ?, approver_allowlist = ?
                WHERE id = ?
                """, name, adapter.type(), url, secretEnc, callbackSecretEnc,
                interactive ? 1 : 0, enabled ? 1 : 0, events, projectKey, allowlist, id);

        return getChannelView(id);
    }

    public void setEnabled(Long id, boolean enabled) {
        int updated = jdbc.update("UPDATE ops_notify_channel SET enabled = ? WHERE id = ?", enabled ? 1 : 0, id);
        if (updated == 0) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "通知渠道不存在: id=" + id);
        }
    }

    public void deleteChannel(Long id) {
        jdbc.update("DELETE FROM ops_notify_delivery WHERE channel_id = ?", id);
        int deleted = jdbc.update("DELETE FROM ops_notify_channel WHERE id = ?", id);
        if (deleted == 0) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "通知渠道不存在: id=" + id);
        }
    }

    public StoredChannel requireStoredChannel(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, channel_name, channel_type, webhook_url,
                       secret_enc, callback_secret_enc, interactive_enabled, enabled,
                       subscribed_events, project_key, approver_allowlist
                FROM ops_notify_channel WHERE id = ?
                """, id);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "通知渠道不存在: id=" + id);
        }
        return toStoredChannel(rows.get(0));
    }

    public List<StoredChannel> findMatchingChannels(NotifyEventType eventType, String projectKey) {
        if (eventType == null) {
            return List.of();
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, channel_name, channel_type, webhook_url,
                       secret_enc, callback_secret_enc, interactive_enabled, enabled,
                       subscribed_events, project_key, approver_allowlist
                FROM ops_notify_channel
                WHERE enabled = 1
                """);
        String eventName = eventType.name();
        return rows.stream()
                .map(NotifyChannelService::toStoredChannel)
                .filter(ch -> ch.subscribedEvents().contains(eventName))
                .filter(ch -> ch.projectKey() == null || ch.projectKey().isBlank()
                        || (projectKey != null && ch.projectKey().equalsIgnoreCase(projectKey.trim())))
                .toList();
    }

    public NotificationChannelConfig toRuntimeConfig(StoredChannel ch) {
        return new NotificationChannelConfig(
                ch.id(),
                ch.channelName(),
                ch.channelType(),
                ch.webhookUrl(),
                crypto.decrypt(ch.secretEnc()),
                crypto.decrypt(ch.callbackSecretEnc()),
                ch.interactiveEnabled()
        );
    }

    /** 审批人白名单校验（fail-closed：白名单为空时拒绝一切卡片内审批） */
    public boolean isApproverAllowed(StoredChannel ch, String externalUserId) {
        if (externalUserId == null || externalUserId.isBlank()) {
            return false;
        }
        if (ch.approverAllowlist() == null || ch.approverAllowlist().isBlank()) {
            return false;
        }
        String candidate = externalUserId.trim();
        return Arrays.stream(ch.approverAllowlist().split("[,;\\s]+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .anyMatch(allowed -> allowed.equals(candidate));
    }

    public String resolveProjectKey(Long projectId) {
        if (projectId == null) {
            return null;
        }
        try {
            List<String> keys = jdbc.queryForList(
                    "SELECT project_key FROM ops_target_project WHERE id = ?", String.class, projectId);
            return keys.isEmpty() ? null : keys.get(0);
        } catch (Exception ignored) {
            return null;
        }
    }

    public void recordDelivery(
            Long channelId, Long ticketId, NotifyEventType eventType,
            String status, Integer httpStatus, int attempts, String errorMsg, long costMs) {
        String safeErr = errorMsg == null ? null : (errorMsg.length() > 500 ? errorMsg.substring(0, 500) : errorMsg);
        jdbc.update("""
                INSERT INTO ops_notify_delivery
                    (channel_id, ticket_id, event_type, status, http_status, attempts, error_msg, cost_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, channelId, ticketId, eventType.name(), status, httpStatus, attempts, safeErr, costMs);
    }

    public List<DeliveryRecord> listDeliveries(Long channelId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 200));
        List<Map<String, Object>> rows;
        if (channelId != null) {
            rows = jdbc.queryForList("""
                    SELECT d.id, d.channel_id, c.channel_name, c.channel_type, d.ticket_id,
                           d.event_type, d.status, d.http_status, d.attempts, d.error_msg, d.cost_ms, d.create_time
                    FROM ops_notify_delivery d
                    LEFT JOIN ops_notify_channel c ON c.id = d.channel_id
                    WHERE d.channel_id = ?
                    ORDER BY d.id DESC
                    LIMIT ?
                    """, channelId, safeLimit);
        } else {
            rows = jdbc.queryForList("""
                    SELECT d.id, d.channel_id, c.channel_name, c.channel_type, d.ticket_id,
                           d.event_type, d.status, d.http_status, d.attempts, d.error_msg, d.cost_ms, d.create_time
                    FROM ops_notify_delivery d
                    LEFT JOIN ops_notify_channel c ON c.id = d.channel_id
                    ORDER BY d.id DESC
                    LIMIT ?
                    """, safeLimit);
        }
        return rows.stream().map(r -> new DeliveryRecord(
                toLong(r.get("id")),
                toLong(r.get("channel_id")),
                str(r.get("channel_name")),
                str(r.get("channel_type")),
                toLong(r.get("ticket_id")),
                str(r.get("event_type")),
                str(r.get("status")),
                r.get("http_status") instanceof Number n ? n.intValue() : null,
                r.get("attempts") instanceof Number n ? n.intValue() : 1,
                str(r.get("error_msg")),
                r.get("cost_ms") instanceof Number n ? n.longValue() : 0L,
                str(r.get("create_time"))
        )).toList();
    }

    private ChannelView getChannelView(Long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, channel_name, channel_type, webhook_url,
                       secret_enc, callback_secret_enc, interactive_enabled, enabled,
                       subscribed_events, project_key, approver_allowlist, create_time, update_time
                FROM ops_notify_channel WHERE id = ?
                """, id);
        if (rows.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "通知渠道不存在: id=" + id);
        }
        return toChannelView(rows.get(0), loadDeliveryStats());
    }

    private Map<Long, long[]> loadDeliveryStats() {
        Map<Long, long[]> stats = new HashMap<>();
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT channel_id,
                           SUM(CASE WHEN status = 'SUCCESS' THEN 1 ELSE 0 END) AS ok_cnt,
                           SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END) AS err_cnt
                    FROM ops_notify_delivery
                    GROUP BY channel_id
                    """);
            for (Map<String, Object> r : rows) {
                Long cid = toLong(r.get("channel_id"));
                long ok = r.get("ok_cnt") instanceof Number n ? n.longValue() : 0L;
                long err = r.get("err_cnt") instanceof Number n ? n.longValue() : 0L;
                stats.put(cid, new long[]{ok, err});
            }
        } catch (Exception ignored) {
            // 统计失败不阻断渠道列表
        }
        return stats;
    }

    private ChannelView toChannelView(Map<String, Object> r, Map<Long, long[]> stats) {
        Long id = toLong(r.get("id"));
        String type = str(r.get("channel_type"));
        long[] s = stats.getOrDefault(id, new long[]{0L, 0L});
        boolean interactive = toBool(r.get("interactive_enabled"));
        String callbackPath = interactive ? "/api/notify/callbacks/" + type + "/" + id : null;
        return new ChannelView(
                id,
                str(r.get("channel_name")),
                type,
                NotifyCrypto.maskWebhookUrl(str(r.get("webhook_url"))),
                hasText(str(r.get("secret_enc"))),
                hasText(str(r.get("callback_secret_enc"))),
                interactive,
                toBool(r.get("enabled")),
                parseEvents(str(r.get("subscribed_events"))),
                str(r.get("project_key")),
                str(r.get("approver_allowlist")),
                callbackPath,
                s[0],
                s[1],
                str(r.get("create_time")),
                str(r.get("update_time"))
        );
    }

    private static StoredChannel toStoredChannel(Map<String, Object> r) {
        return new StoredChannel(
                toLong(r.get("id")),
                str(r.get("channel_name")),
                str(r.get("channel_type")),
                str(r.get("webhook_url")),
                str(r.get("secret_enc")),
                str(r.get("callback_secret_enc")),
                toBool(r.get("interactive_enabled")),
                toBool(r.get("enabled")),
                parseEvents(str(r.get("subscribed_events"))),
                str(r.get("project_key")),
                str(r.get("approver_allowlist"))
        );
    }

    private String validateName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty() || n.length() > 64) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "渠道名称长度须为 1–64 个字符");
        }
        return n;
    }

    private String validateWebhookUrl(String rawUrl) {
        return securityValidator.validateRemoteHttpUrl(rawUrl, "webhookUrl").toString();
    }

    private static String normalizeEvents(List<String> requested) {
        List<String> source = (requested == null || requested.isEmpty()) ? DEFAULT_EVENTS : requested;
        Set<String> valid = new LinkedHashSet<>();
        for (String e : source) {
            NotifyEventType type = NotifyEventType.fromCode(e);
            if (type != null && type != NotifyEventType.TEST) {
                valid.add(type.name());
            }
        }
        if (valid.isEmpty()) {
            return String.join(",", DEFAULT_EVENTS);
        }
        return String.join(",", valid);
    }

    private static List<String> parseEvents(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }

    private static String normalizeProjectKey(String raw) {
        String trimmed = blankToNull(raw);
        if (trimmed != null && trimmed.length() > 64) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "projectKey 长度不能超过 64");
        }
        return trimmed;
    }

    private static String normalizeAllowlist(String raw) {
        String trimmed = blankToNull(raw);
        if (trimmed != null && trimmed.length() > 512) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "审批人白名单长度不能超过 512");
        }
        return trimmed;
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long toLong(Object o) {
        return o instanceof Number n ? n.longValue() : null;
    }

    private static boolean toBool(Object o) {
        if (o instanceof Boolean b) {
            return b;
        }
        if (o instanceof Number n) {
            return n.intValue() != 0;
        }
        return "1".equals(String.valueOf(o)) || "true".equalsIgnoreCase(String.valueOf(o));
    }
}
