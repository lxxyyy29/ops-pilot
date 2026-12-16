package com.opspilot.simulator;

import com.opspilot.common.spi.TargetProbePort;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.connection.DataType;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 六边形架构 · 四域只读取证适配器（Adapter：DB / APP / REDIS / MQ）
 * 实现 opspilot-common 的 TargetProbePort：
 * - DB 探查严格走独立的只读 probeJdbcTemplate
 * - REDIS 大 Key 探查严格使用非阻塞 SCAN + sim:biz:* 前缀白名单（绝不用 KEYS *）
 * - MQ 探查严格隔离在 SIM_ORDER_EVENT_TOPIC / SIM_ORDER_CONSUMER_GROUP 沙箱
 */
@Component
public class TargetProbeAdapter implements TargetProbePort {

    private static final int MAX_SQL_LENGTH = 512;

    private final JdbcTemplate probeJdbcTemplate;
    private final HikariDataSource simulatorTargetDataSource;
    private final ThreadPoolTaskExecutor simulatorBizExecutor;
    private final FaultSimulator faultSimulator;
    private final StringRedisTemplate stringRedisTemplate;

    public TargetProbeAdapter(
            @Qualifier("probeJdbcTemplate") JdbcTemplate probeJdbcTemplate,
            @Qualifier("simulatorTargetDataSource") HikariDataSource simulatorTargetDataSource,
            @Qualifier("simulatorBizExecutor") ThreadPoolTaskExecutor simulatorBizExecutor,
            FaultSimulator faultSimulator,
            @Autowired(required = false) StringRedisTemplate stringRedisTemplate) {
        this.probeJdbcTemplate = probeJdbcTemplate;
        this.simulatorTargetDataSource = simulatorTargetDataSource;
        this.simulatorBizExecutor = simulatorBizExecutor;
        this.faultSimulator = faultSimulator;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public List<SlowSqlInfo> queryActiveSlowSql(int minDurationSec) {
        int threshold = Math.max(0, minDurationSec);
        List<Map<String, Object>> rows = probeJdbcTemplate.queryForList("SHOW FULL PROCESSLIST");
        List<SlowSqlInfo> slowSqls = new ArrayList<>();

        for (Map<String, Object> row : rows) {
            String db = asString(row.get("db"));
            String command = asString(row.get("Command"));
            String info = asString(row.get("Info"));
            int duration = asInt(row.get("Time"));

            if (!"opspilot_sim".equals(db)) {
                continue;
            }
            if ("Sleep".equalsIgnoreCase(command) || info == null || info.isBlank()) {
                continue;
            }
            if (info.toUpperCase().contains("SHOW FULL PROCESSLIST")) {
                continue;
            }
            if (duration < threshold) {
                continue;
            }

            long processId = asLong(row.get("Id"));
            String user = asString(row.get("User"));
            String state = asString(row.get("State"));
            String truncatedSql = info.length() > MAX_SQL_LENGTH
                    ? info.substring(0, MAX_SQL_LENGTH) + "...(truncated)"
                    : info;

            slowSqls.add(new SlowSqlInfo(processId, user, db, command, duration, state, truncatedSql));
        }
        return slowSqls;
    }

    @Override
    public PoolMetrics getHikariPoolMetrics() {
        HikariPoolMXBean mxBean = simulatorTargetDataSource.getHikariPoolMXBean();
        if (mxBean == null) {
            return new PoolMetrics(
                    simulatorTargetDataSource.getPoolName(),
                    0, 0, 0, 0,
                    simulatorTargetDataSource.getMaximumPoolSize()
            );
        }
        return new PoolMetrics(
                simulatorTargetDataSource.getPoolName(),
                mxBean.getActiveConnections(),
                mxBean.getIdleConnections(),
                mxBean.getTotalConnections(),
                mxBean.getThreadsAwaitingConnection(),
                simulatorTargetDataSource.getMaximumPoolSize()
        );
    }

    @Override
    public List<AppErrorLog> tailAppErrorLogs(String traceId, int limit) {
        return faultSimulator.recentErrorLogs(traceId, limit);
    }

    @Override
    public ThreadPoolMetrics getJvmThreadPoolMetrics() {
        ThreadPoolExecutor pool = simulatorBizExecutor.getThreadPoolExecutor();
        return new ThreadPoolMetrics(
                simulatorBizExecutor.getThreadNamePrefix(),
                pool.getActiveCount(),
                pool.getPoolSize(),
                pool.getMaximumPoolSize(),
                pool.getQueue().size(),
                simulatorBizExecutor.getQueueCapacity(),
                faultSimulator.getAppRejectedCount()
        );
    }

    @Override
    public List<RedisBigKeyInfo> scanBigKeys(String prefix, int limit) {
        if (stringRedisTemplate == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 30));
        // 强制限定在 sim:biz:* 键空间内，避免触碰平台控制面 opspilot:* 键
        String effectivePrefix = (prefix != null && prefix.startsWith(FaultSimulator.SIM_REDIS_PREFIX))
                ? prefix
                : FaultSimulator.SIM_REDIS_PREFIX;
        String matchPattern = effectivePrefix.endsWith("*") ? effectivePrefix : effectivePrefix + "*";

        List<RedisBigKeyInfo> found = new ArrayList<>();
        ScanOptions options = ScanOptions.scanOptions().match(matchPattern).count(100).build();
        stringRedisTemplate.execute((org.springframework.data.redis.connection.RedisConnection conn) -> {
            try (Cursor<byte[]> cursor = conn.keyCommands().scan(options)) {
                while (cursor.hasNext() && found.size() < safeLimit * 3) {
                    byte[] rawKey = cursor.next();
                    String key = new String(rawKey, StandardCharsets.UTF_8);
                    DataType type = conn.keyCommands().type(rawKey);
                    String typeName = type != null ? type.code() : "string";
                    long sizeBytes = 0L;
                    if (type == DataType.STRING) {
                        Long len = conn.stringCommands().strLen(rawKey);
                        sizeBytes = len != null ? len : 0L;
                    }
                    Long ttl = stringRedisTemplate.getExpire(key, TimeUnit.SECONDS);
                    found.add(new RedisBigKeyInfo(key, typeName, sizeBytes, ttl != null ? ttl : -1L));
                }
            } catch (Exception ignored) {
                // SCAN 关闭容错
            }
            return null;
        });

        found.sort(Comparator.comparingLong(RedisBigKeyInfo::sizeBytes).reversed());
        return found.size() > safeLimit ? found.subList(0, safeLimit) : found;
    }

    @Override
    public List<RedisSlowLogEntry> getRedisSlowLog(int limit) {
        return faultSimulator.recentRedisSlowLogs(limit);
    }

    @Override
    public MqConsumerLagInfo getMqConsumerLag(String topic, String consumerGroup) {
        return faultSimulator.getMqConsumerLag(topic, consumerGroup);
    }

    @Override
    public List<MqDeadLetterMsg> inspectDeadLetterMsg(String topic, String consumerGroup, int limit) {
        return faultSimulator.inspectMqDeadLetters(topic, consumerGroup, limit);
    }

    private static String asString(Object obj) {
        return obj == null ? null : obj.toString();
    }

    private static int asInt(Object obj) {
        return obj instanceof Number n ? n.intValue() : 0;
    }

    private static long asLong(Object obj) {
        return obj instanceof Number n ? n.longValue() : 0L;
    }
}
