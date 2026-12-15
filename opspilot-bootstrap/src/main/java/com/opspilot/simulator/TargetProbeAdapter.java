package com.opspilot.simulator;

import com.opspilot.common.spi.TargetProbePort;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 六边形架构 · 只读取证适配器（Adapter）
 * 实现 opspilot-common 的 TargetProbePort，所有数据库探查严格走独立的只读 probeJdbcTemplate，
 * 保证靶场连接池被打满时依然可以毫秒级取证。
 */
@Component
public class TargetProbeAdapter implements TargetProbePort {

    private static final int MAX_SQL_LENGTH = 512;

    private final JdbcTemplate probeJdbcTemplate;
    private final HikariDataSource simulatorTargetDataSource;
    private final ThreadPoolTaskExecutor simulatorBizExecutor;
    private final FaultSimulator faultSimulator;

    public TargetProbeAdapter(
            @Qualifier("probeJdbcTemplate") JdbcTemplate probeJdbcTemplate,
            @Qualifier("simulatorTargetDataSource") HikariDataSource simulatorTargetDataSource,
            @Qualifier("simulatorBizExecutor") ThreadPoolTaskExecutor simulatorBizExecutor,
            FaultSimulator faultSimulator) {
        this.probeJdbcTemplate = probeJdbcTemplate;
        this.simulatorTargetDataSource = simulatorTargetDataSource;
        this.simulatorBizExecutor = simulatorBizExecutor;
        this.faultSimulator = faultSimulator;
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
