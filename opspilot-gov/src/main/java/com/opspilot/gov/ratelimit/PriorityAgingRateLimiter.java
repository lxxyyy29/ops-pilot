package com.opspilot.gov.ratelimit;

import com.opspilot.common.enums.Severity;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Redis + Lua 分级水位预留 + 老化防饥饿限流器（严格对齐设计基线 §8.1）：
 * 1. 分级水位预留（默认容量 C=10）：
 *    - P0：100% 容量（used < C）
 *    - P1：70%  容量（used < floor(0.7 * C)，为 P0 硬性预留 30%）
 *    - P2：40%  容量（used < floor(0.4 * C)，为 P0+P1 硬性预留 60%）
 * 2. 公平排队与老化防饥饿（Aging ZSet）：
 *    - 未拿到配额的请求进入等待队列 opspilot:rl:queue（score = priorityRank * 10^13 + enqueueTsMs）
 *    - 当 P2 等待 >= p2AgingMs（默认 30s）自动动态提权至 P1；等待 >= p2AgingMs + p1AgingMs 提权至 P0
 *    - 当 P1 等待 >= p1AgingMs（默认 15s）自动动态提权至 P0
 *    - 并发许可带 lease TTL，即使 JVM 崩溃也能在租约到期后自动自愈释放，永不永久漏槽！
 */
@Component
public class PriorityAgingRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(PriorityAgingRateLimiter.class);

    private static final String DEFAULT_KEY_PREFIX = "opspilot:rl:";
    private static final long PRIORITY_SCORE_BASE = 10_000_000_000_000L; // 10^13

    /**
     * 单段原子 Lua：清理过期活跃租约 -> 写入/读取首次入队时间 -> 计算老化提权后有效优先级 -> 按分级水位抢占许可或排队
     * KEYS[1] = active ZSet (token -> expireAtMs)
     * KEYS[2] = queue ZSet (reqId -> priorityRank * 10^13 + enqueueTsMs)
     * KEYS[3] = meta Hash (reqId -> enqueueTsMs)
     * ARGV[1] = nowMs
     * ARGV[2] = maxCapacity (C)
     * ARGV[3] = basePriorityRank (0=P0, 1=P1, 2=P2)
     * ARGV[4] = reqId
     * ARGV[5] = permitToken
     * ARGV[6] = permitLeaseMs
     * ARGV[7] = p1AgingMs
     * ARGV[8] = p2AgingMs
     *
     * 返回：{ granted(1|0), effectivePriorityRank(0|1|2), aged(1|0), activeCount, waitMs }
     */
    private static final String ACQUIRE_LUA = """
            local activeKey = KEYS[1]
            local queueKey = KEYS[2]
            local metaKey = KEYS[3]

            local nowMs = tonumber(ARGV[1])
            local capacity = tonumber(ARGV[2])
            local baseRank = tonumber(ARGV[3])
            local reqId = ARGV[4]
            local permitToken = ARGV[5]
            local leaseMs = tonumber(ARGV[6])
            local p1AgingMs = tonumber(ARGV[7])
            local p2AgingMs = tonumber(ARGV[8])

            -- 1. 清理已过期的并发许可租约（防节点崩溃泄漏槽位）
            redis.call('ZREMRANGEBYSCORE', activeKey, '-inf', nowMs)

            -- 2. 记录或读取首次入队时间戳
            local enqueueRaw = redis.call('HGET', metaKey, reqId)
            local enqueueTs = nowMs
            if enqueueRaw then
                enqueueTs = tonumber(enqueueRaw)
            else
                redis.call('HSET', metaKey, reqId, tostring(nowMs))
            end

            local waitMs = math.max(0, nowMs - enqueueTs)

            -- 3. 老化防饥饿动态提权
            local effRank = baseRank
            local aged = 0
            if baseRank == 2 then
                if waitMs >= (p2AgingMs + p1AgingMs) then
                    effRank = 0
                    aged = 1
                elseif waitMs >= p2AgingMs then
                    effRank = 1
                    aged = 1
                end
            elseif baseRank == 1 then
                if waitMs >= p1AgingMs then
                    effRank = 0
                    aged = 1
                end
            end

            -- 4. 分级水位计算（P0=100%, P1=70%, P2=40%）
            local limit = capacity
            if effRank == 1 then
                limit = math.max(1, math.floor(capacity * 0.7))
            elseif effRank == 2 then
                limit = math.max(1, math.floor(capacity * 0.4))
            end

            local activeCount = tonumber(redis.call('ZCARD', activeKey))

            -- 5. 公平检查：若水位有余量且队列中无更高优先级（或老化后已提权至队首）阻挡，直接授予许可
            local canGrant = false
            if activeCount < limit then
                local head = redis.call('ZRANGE', queueKey, 0, 0, 'WITHSCORES')
                if #head == 0 then
                    canGrant = true
                else
                    local headId = head[1]
                    local headScore = tonumber(head[2])
                    local headRank = math.floor(headScore / 10000000000000)
                    if headId == reqId or effRank <= headRank then
                        canGrant = true
                    end
                end
            end

            if canGrant then
                redis.call('ZADD', activeKey, nowMs + leaseMs, permitToken)
                redis.call('ZREM', queueKey, reqId)
                redis.call('HDEL', metaKey, reqId)
                return {1, effRank, aged, activeCount + 1, waitMs}
            end

            -- 6. 未拿到许可：写入/更新老化优先级排队分值
            local score = effRank * 10000000000000 + enqueueTs
            redis.call('ZADD', queueKey, score, reqId)
            return {0, effRank, aged, activeCount, waitMs}
            """;

    private static final String RELEASE_LUA = """
            local activeKey = KEYS[1]
            local permitToken = ARGV[1]
            return redis.call('ZREM', activeKey, permitToken)
            """;

    private static final String CANCEL_QUEUE_LUA = """
            local queueKey = KEYS[1]
            local metaKey = KEYS[2]
            local reqId = ARGV[1]
            redis.call('ZREM', queueKey, reqId)
            redis.call('HDEL', metaKey, reqId)
            return 1
            """;

    private final StringRedisTemplate stringRedisTemplate;
    private final DefaultRedisScript<List> acquireScript;
    private final DefaultRedisScript<Long> releaseScript;
    private final DefaultRedisScript<Long> cancelQueueScript;

    private final String keyPrefix;
    private final int maxCapacity;
    private final long permitLeaseMs;
    private final long p1AgingMs;
    private final long p2AgingMs;
    private final long pollIntervalMs;

    private final AtomicLong p0Granted = new AtomicLong(0);
    private final AtomicLong p1Granted = new AtomicLong(0);
    private final AtomicLong p2Granted = new AtomicLong(0);
    private final AtomicLong rejectedCount = new AtomicLong(0);
    private final AtomicLong agedPromotedCount = new AtomicLong(0);

    @Autowired
    public PriorityAgingRateLimiter(
            @Autowired(required = false) StringRedisTemplate stringRedisTemplate,
            @Value("${opspilot.gov.ratelimit.max-capacity:10}") int maxCapacity,
            @Value("${opspilot.gov.ratelimit.permit-lease-ms:45000}") long permitLeaseMs,
            @Value("${opspilot.gov.ratelimit.p1-aging-ms:15000}") long p1AgingMs,
            @Value("${opspilot.gov.ratelimit.p2-aging-ms:30000}") long p2AgingMs,
            @Value("${opspilot.gov.ratelimit.poll-interval-ms:50}") long pollIntervalMs) {
        this(stringRedisTemplate, DEFAULT_KEY_PREFIX, maxCapacity, permitLeaseMs, p1AgingMs, p2AgingMs, pollIntervalMs);
    }

    public PriorityAgingRateLimiter(
            StringRedisTemplate stringRedisTemplate,
            String keyPrefix,
            int maxCapacity,
            long permitLeaseMs,
            long p1AgingMs,
            long p2AgingMs,
            long pollIntervalMs) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.keyPrefix = (keyPrefix != null && !keyPrefix.isBlank()) ? keyPrefix : DEFAULT_KEY_PREFIX;
        this.maxCapacity = Math.max(1, maxCapacity);
        this.permitLeaseMs = Math.max(1_000L, permitLeaseMs);
        this.p1AgingMs = Math.max(50L, p1AgingMs);
        this.p2AgingMs = Math.max(50L, p2AgingMs);
        this.pollIntervalMs = Math.max(10L, pollIntervalMs);

        this.acquireScript = new DefaultRedisScript<>(ACQUIRE_LUA, List.class);
        this.releaseScript = new DefaultRedisScript<>(RELEASE_LUA, Long.class);
        this.cancelQueueScript = new DefaultRedisScript<>(CANCEL_QUEUE_LUA, Long.class);
    }

    public record RateLimitPermit(
            boolean granted,
            String permitToken,
            Severity baseSeverity,
            Severity effectiveSeverity,
            boolean agedPromoted,
            long activeCount,
            long waitMs
    ) {
    }

    /**
     * 阻塞等待直到拿到分级并发许可（期间支持自动老化防饥饿）或超过 maxWait 抛出 LLM_RATE_LIMITED
     */
    public RateLimitPermit acquireWithWait(Severity severity, Duration maxWait) {
        Severity base = severity != null ? severity : Severity.P1;
        if (stringRedisTemplate == null) {
            return new RateLimitPermit(true, "noop-" + UUID.randomUUID(), base, base, false, 1, 0);
        }

        String reqId = base.name() + "-" + UUID.randomUUID().toString().substring(0, 12);
        long deadlineMs = System.currentTimeMillis() + (maxWait != null ? Math.max(10L, maxWait.toMillis()) : 5_000L);

        while (true) {
            RateLimitPermit attempt = tryAcquireOnce(base, reqId);
            if (attempt.granted()) {
                recordGrantMetric(base, attempt.agedPromoted());
                if (attempt.agedPromoted()) {
                    log.info("限流老化提权放行成功: reqId={}, base={}, effective={}, waitMs={}",
                            reqId, base, attempt.effectiveSeverity(), attempt.waitMs());
                }
                return attempt;
            }

            long remaining = deadlineMs - System.currentTimeMillis();
            if (remaining <= 0) {
                cancelQueueEntry(reqId);
                rejectedCount.incrementAndGet();
                throw new BizException(ErrorCode.LLM_RATE_LIMITED,
                        "LLM 并发限流等待超时: severity=" + base + ", active=" + attempt.activeCount()
                                + "/" + maxCapacity + ", waitMs=" + attempt.waitMs());
            }

            try {
                Thread.sleep(Math.min(pollIntervalMs, remaining));
            } catch (InterruptedException ex) {
                cancelQueueEntry(reqId);
                Thread.currentThread().interrupt();
                throw new BizException(ErrorCode.LLM_RATE_LIMITED, "限流等待被中断");
            }
        }
    }

    /**
     * 单次非阻塞探测（同样写入/读取队列元数据，供单元测试与精细控制使用）
     */
    public RateLimitPermit tryAcquireOnce(Severity severity, String requestId) {
        Severity base = severity != null ? severity : Severity.P1;
        if (stringRedisTemplate == null) {
            return new RateLimitPermit(true, "noop-" + requestId, base, base, false, 1, 0);
        }

        String permitToken = requestId + ":" + UUID.randomUUID().toString().substring(0, 8);
        long nowMs = System.currentTimeMillis();
        int baseRank = toRank(base);

        List<?> raw = stringRedisTemplate.execute(
                acquireScript,
                List.of(activeKey(), queueKey(), metaKey()),
                String.valueOf(nowMs),
                String.valueOf(maxCapacity),
                String.valueOf(baseRank),
                requestId,
                permitToken,
                String.valueOf(permitLeaseMs),
                String.valueOf(p1AgingMs),
                String.valueOf(p2AgingMs)
        );

        if (raw == null || raw.size() < 5) {
            return new RateLimitPermit(false, null, base, base, false, 0, 0);
        }

        boolean granted = toLong(raw.get(0)) == 1L;
        Severity effective = fromRank((int) toLong(raw.get(1)));
        boolean aged = toLong(raw.get(2)) == 1L;
        long activeCount = toLong(raw.get(3));
        long waitMs = toLong(raw.get(4));

        return new RateLimitPermit(granted, granted ? permitToken : null, base, effective, aged, activeCount, waitMs);
    }

    public void release(RateLimitPermit permit) {
        if (permit == null || !permit.granted() || permit.permitToken() == null || stringRedisTemplate == null) {
            return;
        }
        try {
            stringRedisTemplate.execute(releaseScript, List.of(activeKey()), permit.permitToken());
        } catch (Exception ex) {
            log.debug("释放限流许可异常（将由租约 TTL 自动过期清理）: {}", ex.getMessage());
        }
    }

    public void cancelQueueEntry(String requestId) {
        if (stringRedisTemplate == null || requestId == null) {
            return;
        }
        try {
            stringRedisTemplate.execute(cancelQueueScript, List.of(queueKey(), metaKey()), requestId);
        } catch (Exception ignored) {
            // ignore
        }
    }

    public void resetAll() {
        if (stringRedisTemplate != null) {
            stringRedisTemplate.delete(List.of(activeKey(), queueKey(), metaKey()));
        }
        p0Granted.set(0);
        p1Granted.set(0);
        p2Granted.set(0);
        rejectedCount.set(0);
        agedPromotedCount.set(0);
    }

    public Map<String, Object> snapshotStats() {
        long active = 0L;
        long queued = 0L;
        if (stringRedisTemplate != null) {
            Long a = stringRedisTemplate.opsForZSet().zCard(activeKey());
            Long q = stringRedisTemplate.opsForZSet().zCard(queueKey());
            active = a != null ? a : 0L;
            queued = q != null ? q : 0L;
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("maxCapacity", maxCapacity);
        stats.put("activePermits", active);
        stats.put("queuedRequests", queued);
        stats.put("p0Granted", p0Granted.get());
        stats.put("p1Granted", p1Granted.get());
        stats.put("p2Granted", p2Granted.get());
        stats.put("agedPromotedCount", agedPromotedCount.get());
        stats.put("rejectedCount", rejectedCount.get());
        stats.put("p1AgingMs", p1AgingMs);
        stats.put("p2AgingMs", p2AgingMs);
        return stats;
    }

    private void recordGrantMetric(Severity base, boolean aged) {
        switch (base) {
            case P0 -> p0Granted.incrementAndGet();
            case P1 -> p1Granted.incrementAndGet();
            case P2 -> p2Granted.incrementAndGet();
        }
        if (aged) {
            agedPromotedCount.incrementAndGet();
        }
    }

    private String activeKey() {
        return keyPrefix + "active";
    }

    private String queueKey() {
        return keyPrefix + "queue";
    }

    private String metaKey() {
        return keyPrefix + "meta";
    }

    private static int toRank(Severity s) {
        return switch (s) {
            case P0 -> 0;
            case P1 -> 1;
            case P2 -> 2;
        };
    }

    private static Severity fromRank(int rank) {
        return switch (rank) {
            case 0 -> Severity.P0;
            case 1 -> Severity.P1;
            default -> Severity.P2;
        };
    }

    private static long toLong(Object obj) {
        return obj instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(obj));
    }
}
