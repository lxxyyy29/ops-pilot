package com.opspilot.common.spi;

import java.util.List;

/**
 * 六边形架构 · 只读取证端口（Ports）
 * 由 opspilot-agent 的只读 Tool 调用，由 opspilot-bootstrap 的靶场适配器实现，
 * 彻底倒置并消除 agent -> bootstrap 的逆向依赖。
 */
public interface TargetProbePort {

    /**
     * 查询靶场库中执行时长达到阈值的活跃慢 SQL（经独立只读 probeDataSource）
     */
    List<SlowSqlInfo> queryActiveSlowSql(int minDurationSec);

    /**
     * 查询靶场 HikariCP 连接池实时水位指标
     */
    PoolMetrics getHikariPoolMetrics();

    /**
     * 读取靶场应用最近错误日志（可按 traceId 过滤）
     */
    List<AppErrorLog> tailAppErrorLogs(String traceId, int limit);

    /**
     * 查询靶场业务线程池实时水位与拒绝数
     */
    ThreadPoolMetrics getJvmThreadPoolMetrics();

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
}
