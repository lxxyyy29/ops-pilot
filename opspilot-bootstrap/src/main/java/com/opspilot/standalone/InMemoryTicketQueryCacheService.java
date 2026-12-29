package com.opspilot.standalone;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 免 Docker 单机版进程内工单查询缓存（替代 Redisson 布隆过滤器 / RLock + Redis）：
 * - 维护内存已知工单号集合（零误判）+ 带抖动 TTL 缓存（5~10min）+ 60s 空值短缓存
 */
@Service
@Primary
@Profile("standalone")
public class InMemoryTicketQueryCacheService extends TicketQueryCacheService {

    private static final Logger log = LoggerFactory.getLogger(InMemoryTicketQueryCacheService.class);
    private static final long CACHE_MIN_TTL_MS = 300_000L;
    private static final long CACHE_JITTER_MS = 300_000L;
    private static final long NULL_CACHE_TTL_MS = 60_000L;

    private record CacheEntry(OpsTicket ticket, boolean nullSentinel, long expireAtMs) {
    }

    private final OpsTicketMapper opsTicketMapper;
    private final Set<String> knownTicketNos = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    private final AtomicLong bloomBlockedCount = new AtomicLong(0);
    private final AtomicLong nullCacheHitCount = new AtomicLong(0);
    private final AtomicLong cacheHitCount = new AtomicLong(0);
    private final AtomicLong dbFallbackCount = new AtomicLong(0);

    public InMemoryTicketQueryCacheService(OpsTicketMapper opsTicketMapper, ObjectMapper objectMapper) {
        super(null, null, opsTicketMapper, objectMapper);
        this.opsTicketMapper = opsTicketMapper;
    }

    @Override
    @PostConstruct
    public void initBloomFilter() {
        log.info("Standalone 进程内工单查询缓存已启用（无 Redis / Redisson 依赖）");
    }

    @Override
    public void registerTicketNo(String ticketNo) {
        if (ticketNo != null && !ticketNo.isBlank()) {
            knownTicketNos.add(ticketNo);
        }
    }

    @Override
    public boolean mightContain(String ticketNo) {
        if (ticketNo == null || ticketNo.isBlank()) {
            return false;
        }
        if (knownTicketNos.contains(ticketNo)) {
            return true;
        }
        return opsTicketMapper.selectByTicketNo(ticketNo) != null;
    }

    @Override
    public OpsTicket getByTicketNoSafe(String ticketNo) {
        if (ticketNo == null || ticketNo.isBlank()) {
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单号不能为空");
        }
        OpsTicket cached = readCache(ticketNo);
        if (cached != null) {
            return cached;
        }
        Object lock = locks.computeIfAbsent(ticketNo, k -> new Object());
        synchronized (lock) {
            OpsTicket doubleChecked = readCache(ticketNo);
            if (doubleChecked != null) {
                return doubleChecked;
            }
            dbFallbackCount.incrementAndGet();
            OpsTicket fromDb = opsTicketMapper.selectByTicketNo(ticketNo);
            long now = System.currentTimeMillis();
            if (fromDb == null) {
                cache.put(ticketNo, new CacheEntry(null, true, now + NULL_CACHE_TTL_MS));
                bloomBlockedCount.incrementAndGet();
                throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: ticketNo=" + ticketNo);
            }
            knownTicketNos.add(ticketNo);
            long ttl = CACHE_MIN_TTL_MS + ThreadLocalRandom.current().nextLong(CACHE_JITTER_MS + 1);
            cache.put(ticketNo, new CacheEntry(fromDb, false, now + ttl));
            return fromDb;
        }
    }

    @Override
    public void evictCache(String ticketNo) {
        if (ticketNo != null && !ticketNo.isBlank()) {
            cache.remove(ticketNo);
        }
    }

    @Override
    public CacheStats getStats() {
        return new CacheStats(
                bloomBlockedCount.get(),
                nullCacheHitCount.get(),
                cacheHitCount.get(),
                dbFallbackCount.get()
        );
    }

    @Override
    public void resetStats() {
        bloomBlockedCount.set(0);
        nullCacheHitCount.set(0);
        cacheHitCount.set(0);
        dbFallbackCount.set(0);
        cache.clear();
    }

    private OpsTicket readCache(String ticketNo) {
        CacheEntry entry = cache.get(ticketNo);
        if (entry == null) {
            return null;
        }
        if (entry.expireAtMs() <= System.currentTimeMillis()) {
            cache.remove(ticketNo, entry);
            return null;
        }
        if (entry.nullSentinel()) {
            nullCacheHitCount.incrementAndGet();
            throw new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: ticketNo=" + ticketNo);
        }
        cacheHitCount.incrementAndGet();
        return entry.ticket();
    }
}
