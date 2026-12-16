package com.opspilot.common.spi;

import java.util.List;

/**
 * 六边形架构 · 四域只读取证端口（Ports：DB / APP / REDIS / MQ）
 * 由 opspilot-agent 的只读 Tool 调用，由 opspilot-bootstrap 的靶场适配器实现，
 * 彻底倒置并消除 agent -> bootstrap 的逆向依赖。
 */
public interface TargetProbePort {

    // ==================== DB 域 ====================

    /**
     * 查询靶场库中执行时长达到阈值的活跃慢 SQL（经独立只读 probeDataSource）
     */
    List<SlowSqlInfo> queryActiveSlowSql(int minDurationSec);

    /**
     * 查询靶场 HikariCP 连接池实时水位指标
     */
    PoolMetrics getHikariPoolMetrics();

    // ==================== APP 域 ====================

    /**
     * 读取靶场应用最近错误日志（可按 traceId 过滤）
     */
    List<AppErrorLog> tailAppErrorLogs(String traceId, int limit);

    /**
     * 查询靶场业务线程池实时水位与拒绝数
     */
    ThreadPoolMetrics getJvmThreadPoolMetrics();

    // ==================== REDIS 域 ====================

    /**
     * 非阻塞 SCAN 扫描靶场 Redis 大 Key（强制仅扫描 sim:biz:* 前缀，绝不用 KEYS *）
     */
    List<RedisBigKeyInfo> scanBigKeys(String prefix, int limit);

    /**
     * 读取 Redis 慢查询日志（含靶场大 Key 读取延迟观测）
     */
    List<RedisSlowLogEntry> getRedisSlowLog(int limit);

    // ==================== MQ 域 ====================

    /**
     * 查询靶场 MQ 消费组积压水位与消费暂停状态
     */
    MqConsumerLagInfo getMqConsumerLag(String topic, String consumerGroup);

    /**
     * 抽样查看靶场 MQ 死信队列（DLQ）异常消息
     */
    List<MqDeadLetterMsg> inspectDeadLetterMsg(String topic, String consumerGroup, int limit);

    record SlowSqlInfo(
            long processId,
            String user,
            String db,
            String command,
            int durationSec,
            String state,
            String sqlText
    ) {
    }

    record PoolMetrics(
            String poolName,
            int activeConnections,
            int idleConnections,
            int totalConnections,
            int threadsAwaitingConnection,
            int maxPoolSize
    ) {
    }

    record AppErrorLog(
            String timestamp,
            String traceId,
            String endpoint,
            String exceptionType,
            String message
    ) {
    }

    record ThreadPoolMetrics(
            String poolName,
            int activeCount,
            int poolSize,
            int maxPoolSize,
            int queueSize,
            int queueCapacity,
            long rejectedCount
    ) {
    }

    record RedisBigKeyInfo(
            String key,
            String dataType,
            long sizeBytes,
            long ttlSeconds
    ) {
    }

    record RedisSlowLogEntry(
            long id,
            String timestamp,
            long durationMicros,
            String command
    ) {
    }

    record MqConsumerLagInfo(
            String topic,
            String consumerGroup,
            boolean consumerPaused,
            long consumerLag,
            long producedCount,
            long consumedCount,
            int dlqCount
    ) {
    }

    record MqDeadLetterMsg(
            String msgId,
            String topic,
            String consumerGroup,
            String bizKey,
            String errorReason,
            String createdAt
    ) {
    }
}
