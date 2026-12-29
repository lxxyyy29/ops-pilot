package com.opspilot.alert.cache;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import jakarta.annotation.PostConstruct;
import org.redisson.api.RBloomFilter;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 读路径工单详情缓存与防穿透服务（严格落实 Redis TTL 规范）：
 * 1. Redisson 布隆过滤器（无 TTL，禁止 volatile-lru 淘汰）：拦截 99%+ 不存在的恶意扫描工单号
 * 2. 工单详情缓存（强制 5~10min 随机抖动 TTL，防缓存雪崩）+ 空值短缓存（强制 60s TTL，防布隆 1% 误判穿透）
 * 3. Redisson 分布式互斥锁 RLock + Double-Check（防热点工单过期瞬间击穿 DB）
 */
@Service
@Profile("!standalone")
public class TicketQueryCacheService {

    private static final Logger log = LoggerFactory.getLogger(TicketQueryCacheService.class);

    public static final String BLOOM_KEY = "opspilot:bf:ticket_no";
    public static final String CACHE_KEY_PREFIX = "opspilot:cache:ticket:";
    public static final String QUERY_LOCK_PREFIX = "opspilot:lock:ticket_query:";
    private static final String NULL_SENTINEL = "__NULL__";

    private static final long BLOOM_EXPECTED_INSERTIONS = 100_000L;
    private static final double BLOOM_FALSE_PROBABILITY = 0.01D;
    private static final long CACHE_MIN_TTL_SEC = 300L; // 5 min
    private static final long CACHE_JITTER_SEC = 300L;  // +0~5 min 随机抖动 -> 5~10 min
    private static final long NULL_CACHE_TTL_SEC = 60L; // 60s 空值短缓存

    private final RedissonClient redissonClient;
    private final StringRedisTemplate redisTemplate;
    private final OpsTicketMapper opsTicketMapper;
    private final ObjectMapper objectMapper;

    private RBloomFilter<String> ticketNoBloom;

    private final AtomicLong bloomBlockedCount = new AtomicLong(0);
    private final AtomicLong nullCacheHitCount = new AtomicLong(0);
    private final AtomicLong cacheHitCount = new AtomicLong(0);
    private final AtomicLong dbFallbackCount = new AtomicLong(0);

    public TicketQueryCacheService(
            RedissonClient redissonClient,
            StringRedisTemplate redisTemplate,
            OpsTicketMapper opsTicketMapper,
            ObjectMapper objectMapper) {
        this.redissonClient = redissonClient;
        this.redisTemplate = redisTemplate;
        this.opsTicketMapper = opsTicketMapper;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void initBloomFilter() {
        this.ticketNoBloom = redissonClient.getBloomFilter(BLOOM_KEY);
        boolean initialized = ticketNoBloom.tryInit(BLOOM_EXPECTED_INSERTIONS, BLOOM_FALSE_PROBABILITY);
        // 预热库中已有工单号，避免重启后已存在工单被布隆误拦截
        List<OpsTicket> existing = opsTicketMapper.selectList(
                new LambdaQueryWrapper<OpsTicket>().select(OpsTicket::getTicketNo));
        for (OpsTicket ticket : existing) {
            if (ticket.getTicketNo() != null && !ticket.getTicketNo().isBlank()) {
                ticketNoBloom.add(ticket.getTicketNo());
            }
        }
        log.info("Redisson 工单号布隆过滤器就绪: key={}, freshInit={}, warmedTickets={}",
                BLOOM_KEY, initialized, existing.size());
    }

    public void registerTicketNo(String ticketNo) {
        if (ticketNo != null && !ticketNo.isBlank()) {
            ensureBloom().add(ticketNo);
        }
    }

    public boolean mightContain(String ticketNo) {
        if (ticketNo == null || ticketNo.isBlank()) {
            return false;
        }
        return ensureBloom().contains(ticketNo);
    }

    /**
     * 读路径安全查询（布隆过滤器 -> 缓存/空值缓存 -> Redisson RLock 双检回源 DB）
     */
    public OpsTicket getByTicketNoSafe(String ticketNo) {
        if (ticketNo == null || ticketNo.isBlank()) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单号不能为空");
        }

        // 第 1 层：Redisson 布隆过滤器（判定不存在则 100% 不存在，零 DB 访问）
        if (!ensureBloom().contains(ticketNo)) {
            bloomBlockedCount.incrementAndGet();
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: ticketNo=" + ticketNo);
        }

        // 第 2 层：读缓存或空值短缓存
        String cacheKey = cacheKey(ticketNo);
        OpsTicket cached = readCacheOrThrowNull(cacheKey, ticketNo);
        if (cached != null) {
            return cached;
        }

        // 第 3 层：Redisson 分布式互斥锁 + Double-Check 防止缓存击穿
        RLock lock = redissonClient.getLock(QUERY_LOCK_PREFIX + ticketNo);
        boolean locked = false;
        try {
            locked = lock.tryLock(3, 10, TimeUnit.SECONDS);
            // 拿锁后双重检查缓存，防止前序线程已回源写入
            OpsTicket doubleChecked = readCacheOrThrowNull(cacheKey, ticketNo);
            if (doubleChecked != null) {
                return doubleChecked;
            }

            dbFallbackCount.incrementAndGet();
            OpsTicket fromDb = opsTicketMapper.selectByTicketNo(ticketNo);
            if (fromDb == null) {
                // 布隆 1% 假阳性兜底：写入 60s 空值短缓存
                redisTemplate.opsForValue().set(cacheKey, NULL_SENTINEL, Duration.ofSeconds(NULL_CACHE_TTL_SEC));
                throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: ticketNo=" + ticketNo);
            }

            long ttlSeconds = CACHE_MIN_TTL_SEC + ThreadLocalRandom.current().nextLong(CACHE_JITTER_SEC + 1);
            redisTemplate.opsForValue().set(cacheKey, serialize(fromDb), Duration.ofSeconds(ttlSeconds));
            return fromDb;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCode.INTERNAL_ERROR, "查询工单等待分布式锁被中断", ex);
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * Cache-Aside：状态跃迁或告警计数变更后主动删除缓存，保证读一致性
     */
    public void evictCache(String ticketNo) {
        if (ticketNo != null && !ticketNo.isBlank()) {
            redisTemplate.delete(cacheKey(ticketNo));
        }
    }

    public CacheStats getStats() {
        return new CacheStats(
                bloomBlockedCount.get(),
                nullCacheHitCount.get(),
                cacheHitCount.get(),
                dbFallbackCount.get()
        );
    }

    public void resetStats() {
        bloomBlockedCount.set(0);
        nullCacheHitCount.set(0);
        cacheHitCount.set(0);
        dbFallbackCount.set(0);
    }

    public record CacheStats(
            long bloomBlockedCount,
            long nullCacheHitCount,
            long cacheHitCount,
            long dbFallbackCount
    ) {
    }

    private OpsTicket readCacheOrThrowNull(String cacheKey, String ticketNo) {
        String raw = redisTemplate.opsForValue().get(cacheKey);
        if (raw == null) {
            return null;
        }
        if (NULL_SENTINEL.equals(raw)) {
            nullCacheHitCount.incrementAndGet();
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: ticketNo=" + ticketNo);
        }
        cacheHitCount.incrementAndGet();
        return deserialize(raw);
    }

    private RBloomFilter<String> ensureBloom() {
        if (ticketNoBloom == null) {
            ticketNoBloom = redissonClient.getBloomFilter(BLOOM_KEY);
            ticketNoBloom.tryInit(BLOOM_EXPECTED_INSERTIONS, BLOOM_FALSE_PROBABILITY);
        }
        return ticketNoBloom;
    }

    private String serialize(OpsTicket ticket) {
        try {
            return objectMapper.writeValueAsString(ticket);
        } catch (JsonProcessingException ex) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "工单缓存序列化失败", ex);
        }
    }

    private OpsTicket deserialize(String json) {
        try {
            return objectMapper.readValue(json, OpsTicket.class);
        } catch (JsonProcessingException ex) {
            log.warn("工单缓存反序列化失败，回退 DB: {}", ex.getMessage());
            return null;
        }
    }

    private static String cacheKey(String ticketNo) {
        return CACHE_KEY_PREFIX + ticketNo;
    }
}
