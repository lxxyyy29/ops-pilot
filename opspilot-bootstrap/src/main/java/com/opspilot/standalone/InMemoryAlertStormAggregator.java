package com.opspilot.standalone;

import com.opspilot.alert.dedup.AlertStormAggregator;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 免 Docker 单机版进程内告警收敛器（替代 Redis Lua 脚本）：
 * - 活跃指纹表与瞬时建单短锁均保存在单进程 ConcurrentHashMap
 * - 仅适用于单机单实例模式，集群部署仍使用 Redis Lua 版 AlertStormAggregator
 */
@Component
@Primary
@Profile("standalone")
public class InMemoryAlertStormAggregator extends AlertStormAggregator {

    private static final long CREATE_LOCK_TTL_MS = 10_000L;

    private record LockEntry(String token, long expireAtMs) {
    }

    private final ConcurrentHashMap<String, Long> activeFingerprints = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LockEntry> createLocks = new ConcurrentHashMap<>();

    public InMemoryAlertStormAggregator() {
        super(null);
    }

    @Override
    public StormDecision checkOrAcquireCreateLock(String alertFingerprint) {
        Long activeId = activeFingerprints.get(alertFingerprint);
        if (activeId != null) {
            return new StormDecision(DecisionType.HIT_ACTIVE, activeId, null);
        }
        String token = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        LockEntry acquired = createLocks.compute(alertFingerprint, (k, existing) -> {
            if (existing == null || existing.expireAtMs() <= now) {
                return new LockEntry(token, now + CREATE_LOCK_TTL_MS);
            }
            return existing;
        });
        if (acquired != null && token.equals(acquired.token())) {
            return new StormDecision(DecisionType.ACQUIRED_CREATE_LOCK, null, token);
        }
        return new StormDecision(DecisionType.BUSY_RETRY, null, null);
    }

    @Override
    public void bindActiveFingerprint(String alertFingerprint, Long ticketId) {
        if (alertFingerprint != null && !alertFingerprint.isBlank() && ticketId != null) {
            activeFingerprints.put(alertFingerprint, ticketId);
        }
    }

    @Override
    public void releaseActiveFingerprint(String alertFingerprint) {
        if (alertFingerprint != null && !alertFingerprint.isBlank()) {
            activeFingerprints.remove(alertFingerprint);
        }
    }

    @Override
    public void releaseCreateLock(String alertFingerprint, String lockToken) {
        if (alertFingerprint == null || lockToken == null) {
            return;
        }
        createLocks.computeIfPresent(alertFingerprint, (k, existing) ->
                lockToken.equals(existing.token()) ? null : existing);
    }

    @Override
    public boolean hasActiveKey(String alertFingerprint) {
        return alertFingerprint != null && activeFingerprints.containsKey(alertFingerprint);
    }
}
