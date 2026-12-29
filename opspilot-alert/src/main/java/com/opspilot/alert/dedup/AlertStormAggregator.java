package com.opspilot.alert.dedup;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * 写路径告警风暴收敛器（Redis Lua 原子脚本）：
 * - 严禁在写路径用布隆过滤器（布隆不可删且有误判，会吞真实 P0 告警）
 * - 活跃指纹键 opspilot:alert:active:{fp} 不设 TTL（防止被 volatile-lru 淘汰），工单进入终态时显式 DEL
 * - 瞬时建单互斥锁 opspilot:alert:lock:{fp} 设 10s 短 TTL，将 99% 并发风暴挡在 MySQL 之外
 */
@Component
@Profile("!standalone")
public class AlertStormAggregator {

    private static final Logger log = LoggerFactory.getLogger(AlertStormAggregator.class);

    public static final String ACTIVE_KEY_PREFIX = "opspilot:alert:active:";
    public static final String LOCK_KEY_PREFIX = "opspilot:alert:lock:";
    private static final int CREATE_LOCK_TTL_SECONDS = 10;

    /**
     * 单段原子 Lua：
     * 1. 若活跃指纹键已存在 -> 返回 {"HIT", ticketId}
     * 2. 否则尝试 SET NX EX 获取建单短锁 -> 成功返回 {"ACQUIRED", lockToken}，否则返回 {"BUSY", ""}
     */
    private static final DefaultRedisScript<List> CHECK_OR_ACQUIRE_SCRIPT;

    /**
     * 安全释放建单锁（仅当 value == lockToken 时 DEL，防误删其他线程的锁）
     */
    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT;

    static {
        CHECK_OR_ACQUIRE_SCRIPT = new DefaultRedisScript<>();
        CHECK_OR_ACQUIRE_SCRIPT.setResultType(List.class);
        CHECK_OR_ACQUIRE_SCRIPT.setScriptText("""
                local activeId = redis.call('GET', KEYS[1])
                if activeId then
                    return {'HIT', activeId}
                end
                local ok = redis.call('SET', KEYS[2], ARGV[1], 'NX', 'EX', tonumber(ARGV[2]))
                if ok then
                    return {'ACQUIRED', ARGV[1]}
                end
                return {'BUSY', ''}
                """);

        UNLOCK_SCRIPT = new DefaultRedisScript<>();
        UNLOCK_SCRIPT.setResultType(Long.class);
        UNLOCK_SCRIPT.setScriptText("""
                if redis.call('GET', KEYS[1]) == ARGV[1] then
                    return redis.call('DEL', KEYS[1])
                end
                return 0
                """);
    }

    private final StringRedisTemplate redisTemplate;

    public AlertStormAggregator(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public enum DecisionType {
        HIT_ACTIVE,
        ACQUIRED_CREATE_LOCK,
        BUSY_RETRY
    }

    public record StormDecision(DecisionType type, Long activeTicketId, String lockToken) {
    }

    public StormDecision checkOrAcquireCreateLock(String alertFingerprint) {
        String activeKey = activeKey(alertFingerprint);
        String lockKey = lockKey(alertFingerprint);
        String token = UUID.randomUUID().toString();

        @SuppressWarnings("unchecked")
        List<Object> result = redisTemplate.execute(
                CHECK_OR_ACQUIRE_SCRIPT,
                List.of(activeKey, lockKey),
                token,
                String.valueOf(CREATE_LOCK_TTL_SECONDS)
        );

        if (result == null || result.isEmpty()) {
            return new StormDecision(DecisionType.BUSY_RETRY, null, null);
        }

        String status = String.valueOf(result.get(0));
        String value = result.size() > 1 && result.get(1) != null ? String.valueOf(result.get(1)) : "";

        return switch (status) {
            case "HIT" -> {
                try {
                    yield new StormDecision(DecisionType.HIT_ACTIVE, Long.parseLong(value), null);
                } catch (NumberFormatException ex) {
                    yield new StormDecision(DecisionType.BUSY_RETRY, null, null);
                }
            }
            case "ACQUIRED" -> new StormDecision(DecisionType.ACQUIRED_CREATE_LOCK, null, token);
            default -> new StormDecision(DecisionType.BUSY_RETRY, null, null);
        };
    }

    /**
     * 建单成功后写入活跃指纹键（无 TTL，禁止 volatile-lru 淘汰；终态显式 DEL）
     */
    public void bindActiveFingerprint(String alertFingerprint, Long ticketId) {
        redisTemplate.opsForValue().set(activeKey(alertFingerprint), String.valueOf(ticketId));
    }

    /**
     * 工单进入任意终态时显式清理活跃指纹键，允许下次相同故障重建新单
     */
    public void releaseActiveFingerprint(String alertFingerprint) {
        if (alertFingerprint == null || alertFingerprint.isBlank()) {
            return;
        }
        Boolean deleted = redisTemplate.delete(activeKey(alertFingerprint));
        log.debug("清理活跃告警指纹键: fingerprint={}, deleted={}", alertFingerprint, deleted);
    }

    public void releaseCreateLock(String alertFingerprint, String lockToken) {
        if (alertFingerprint == null || lockToken == null || lockToken.isBlank()) {
            return;
        }
        redisTemplate.execute(UNLOCK_SCRIPT, List.of(lockKey(alertFingerprint)), lockToken);
    }

    public boolean hasActiveKey(String alertFingerprint) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(activeKey(alertFingerprint)));
    }

    private static String activeKey(String fingerprint) {
        return ACTIVE_KEY_PREFIX + fingerprint;
    }

    private static String lockKey(String fingerprint) {
        return LOCK_KEY_PREFIX + fingerprint;
    }
}
