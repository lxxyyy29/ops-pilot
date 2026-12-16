package com.opspilot.simulator;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.TargetProbePort.AppErrorLog;
import com.opspilot.common.trace.TraceContext;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 可控故障靶场（Phase 1：DB + APP 两域）：
 * - DB 故障：并发占满 simulatorTargetDataSource(pool=5) 执行带标记的 SLEEP 慢 SQL，一键恢复精准 KILL 白名单会话
 * - APP 故障：开启订单接口 NPE 缺陷开关 + 塞满 simulatorBizExecutor(4线程+20队列) 触发拒绝，支持降级开关与一键恢复
 * - 所有资源严格运行在数据面沙箱内，绝不拖垮控制面主库与排障线程池
 */
@Component
public class FaultSimulator {

    private static final Logger log = LoggerFactory.getLogger(FaultSimulator.class);
    public static final String SIM_SLOW_SQL_TAG = "opspilot-sim-slow-sql";
    public static final String SIM_ORDER_ENDPOINT = "/api/simulator/order";
    private static final int MAX_LOG_BUFFER_SIZE = 200;

    private final HikariDataSource simulatorTargetDataSource;
    private final JdbcTemplate simulatorJdbcTemplate;
    private final JdbcTemplate opspilotJdbcTemplate;
    private final JdbcTemplate probeJdbcTemplate;
    private final ThreadPoolTaskExecutor simulatorBizExecutor;

    // 独立驱动线程，专门用于向靶场连接池灌入慢 SQL，不占用任何业务或排障线程
    private final ExecutorService dbFaultDriver = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "sim-db-fault-driver");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean dbFaultActive = new AtomicBoolean(false);
    private final List<Future<?>> dbFaultTasks = new CopyOnWriteArrayList<>();

    private final AtomicBoolean appNpeEnabled = new AtomicBoolean(false);
    private final AtomicBoolean appPoolSaturated = new AtomicBoolean(false);
    private final AtomicReference<CountDownLatch> appPoolBlockLatch = new AtomicReference<>();
    private final AtomicLong appRejectedCount = new AtomicLong(0);
    private final Map<String, Boolean> degradeSwitches = new ConcurrentHashMap<>();
    private final ConcurrentLinkedDeque<AppErrorLog> errorLogBuffer = new ConcurrentLinkedDeque<>();

    public FaultSimulator(
            @Qualifier("simulatorTargetDataSource") HikariDataSource simulatorTargetDataSource,
            @Qualifier("simulatorJdbcTemplate") JdbcTemplate simulatorJdbcTemplate,
            @Qualifier("opspilotJdbcTemplate") JdbcTemplate opspilotJdbcTemplate,
            @Qualifier("probeJdbcTemplate") JdbcTemplate probeJdbcTemplate,
            @Qualifier("simulatorBizExecutor") ThreadPoolTaskExecutor simulatorBizExecutor) {
        this.simulatorTargetDataSource = simulatorTargetDataSource;
        this.simulatorJdbcTemplate = simulatorJdbcTemplate;
        this.opspilotJdbcTemplate = opspilotJdbcTemplate;
        this.probeJdbcTemplate = probeJdbcTemplate;
        this.simulatorBizExecutor = simulatorBizExecutor;
        this.degradeSwitches.put(SIM_ORDER_ENDPOINT, false);
    }

    // ==================== DB 故障注入与一键恢复 ====================

    public Map<String, Object> triggerDbPoolExhaustion(int durationSec) {
        int safeDuration = Math.max(5, Math.min(durationSec, 120));
        int poolSize = simulatorTargetDataSource.getMaximumPoolSize();
        dbFaultActive.set(true);
        dbFaultTasks.clear();

        CountDownLatch launched = new CountDownLatch(poolSize);
        for (int i = 0; i < poolSize; i++) {
            final int workerIdx = i + 1;
            Future<?> future = dbFaultDriver.submit(() -> {
                launched.countDown();
                try {
                    String sql = "SELECT SLEEP(?) /* " + SIM_SLOW_SQL_TAG + " worker-" + workerIdx + " */";
                    simulatorJdbcTemplate.queryForObject(sql, Integer.class, safeDuration);
                } catch (Exception ex) {
                    log.debug("靶场 DB 慢 SQL 会话结束或被中止: worker={}, msg={}", workerIdx, ex.getMessage());
                }
            });
            dbFaultTasks.add(future);
        }

        try {
            launched.await(3, TimeUnit.SECONDS);
            // 留出短暂窗口确保 SQL 已进入 MySQL 执行态
            Thread.sleep(250);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        log.warn("靶场 DB 连接池打满故障已触发: poolSize={}, durationSec={}", poolSize, safeDuration);
        return Map.of(
                "domain", "DB",
                "active", true,
                "injectedSessions", poolSize,
                "durationSec", safeDuration
        );
    }

    public Map<String, Object> recoverDbFault() {
        dbFaultActive.set(false);
        int killed = killTaggedSimQueries();
        for (Future<?> task : dbFaultTasks) {
            task.cancel(true);
        }
        dbFaultTasks.clear();
        log.info("靶场 DB 故障已一键恢复: killedSessions={}", killed);
        return Map.of(
                "domain", "DB",
                "recovered", true,
                "killedSessions", killed
        );
    }

    /**
     * 纵深白名单清理：仅允许 KILL opspilot_sim 库中带 SIM_SLOW_SQL_TAG 标记的查询会话
     */
    private int killTaggedSimQueries() {
        List<Map<String, Object>> rows = probeJdbcTemplate.queryForList("SHOW FULL PROCESSLIST");
        int killed = 0;
        for (Map<String, Object> row : rows) {
            Object db = row.get("db");
            Object info = row.get("Info");
            Object idObj = row.get("Id");
            if ("opspilot_sim".equals(db)
                    && info != null
                    && info.toString().contains(SIM_SLOW_SQL_TAG)
                    && idObj instanceof Number num) {
                long processId = num.longValue();
                try {
                    opspilotJdbcTemplate.execute("KILL QUERY " + processId);
                    killed++;
                } catch (Exception ex) {
                    log.debug("KILL QUERY {} 忽略（可能已自然结束）: {}", processId, ex.getMessage());
                }
            }
        }
        return killed;
    }

    // ==================== APP 故障注入、模拟订单接口与一键恢复 ====================

    public Map<String, Object> triggerAppFault(boolean saturateThreadPool) {
        appNpeEnabled.set(true);
        degradeSwitches.put(SIM_ORDER_ENDPOINT, false);

        int blockedTasks = 0;
        int rejectedDuringTrigger = 0;

        if (saturateThreadPool) {
            releasePoolBlocker();
            CountDownLatch latch = new CountDownLatch(1);
            appPoolBlockLatch.set(latch);
            appPoolSaturated.set(true);

            // 4 个最大线程 + 20 个队列容量 = 24 个阻塞任务，再额外灌入 3 个触发真实拒绝
            int totalToSubmit = simulatorBizExecutor.getMaxPoolSize() + simulatorBizExecutor.getQueueCapacity() + 3;
            for (int i = 0; i < totalToSubmit; i++) {
                try {
                    simulatorBizExecutor.execute(() -> {
                        try {
                            latch.await(60, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    });
                    blockedTasks++;
                } catch (TaskRejectedException ex) {
                    rejectedDuringTrigger++;
                    appRejectedCount.incrementAndGet();
                    recordErrorLog(SIM_ORDER_ENDPOINT, ex.getClass().getSimpleName(),
                            "simulatorBizExecutor queue full (active="
                                    + simulatorBizExecutor.getActiveCount()
                                    + ", queue=" + simulatorBizExecutor.getQueueSize() + ")");
                }
            }
        }

        // 立刻模拟一次订单调用，生成首条真实 NPE 错误日志供探针取证
        try {
            simulateOrderEndpoint("SIM-INIT-001");
        } catch (RuntimeException ignored) {
            // 预期内异常，日志已落盘至缓冲
        }

        log.warn("靶场 APP 故障已触发: npeEnabled=true, saturateThreadPool={}, blockedTasks={}, rejected={}",
                saturateThreadPool, blockedTasks, rejectedDuringTrigger);
        return Map.of(
                "domain", "APP",
                "active", true,
                "npeEnabled", true,
                "saturateThreadPool", saturateThreadPool,
                "blockedTasks", blockedTasks,
                "rejectedCount", appRejectedCount.get()
        );
    }

    public Map<String, Object> simulateOrderEndpoint(String orderNo) {
        if (Boolean.TRUE.equals(degradeSwitches.get(SIM_ORDER_ENDPOINT))) {
            return Map.of(
                    "orderNo", orderNo,
                    "status", "DEGRADED_OK",
                    "message", "降级开关已开启，返回兜底报价"
            );
        }

        if (appNpeEnabled.get()) {
            NullPointerException npe = new NullPointerException(
                    "PricingRuleEngine.calculate failed: discountContext is null for orderNo=" + orderNo);
            recordErrorLog(SIM_ORDER_ENDPOINT, npe.getClass().getSimpleName(), npe.getMessage());
            throw npe;
        }

        return Map.of(
                "orderNo", orderNo,
                "status", "OK",
                "amount", "99.00"
        );
    }

    public boolean toggleDegradeSwitch(String endpoint, boolean enabled) {
        if (!degradeSwitches.containsKey(endpoint)) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                    "端点不在靶场注册白名单内: " + endpoint);
        }
        degradeSwitches.put(endpoint, enabled);
        if (enabled) {
            // 开启降级开关后同步释放阻塞队列，模拟熔断快速返回兜底结果
            appPoolSaturated.set(false);
            releasePoolBlocker();
        }
        log.info("靶场端点降级开关已变更: endpoint={}, enabled={}", endpoint, enabled);
        return enabled;
    }

    public Map<String, Object> recoverAppFault() {
        appNpeEnabled.set(false);
        appPoolSaturated.set(false);
        degradeSwitches.put(SIM_ORDER_ENDPOINT, false);
        releasePoolBlocker();
        log.info("靶场 APP 故障已一键恢复");
        return Map.of(
                "domain", "APP",
                "recovered", true
        );
    }

    public void clearErrorLogs() {
        errorLogBuffer.clear();
        appRejectedCount.set(0);
    }

    public List<AppErrorLog> recentErrorLogs(String traceId, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 50));
        List<AppErrorLog> result = new ArrayList<>();
        for (AppErrorLog entry : errorLogBuffer) {
            if (traceId != null && !traceId.isBlank() && !traceId.equals(entry.traceId())) {
                continue;
            }
            result.add(entry);
            if (result.size() >= safeLimit) {
                break;
            }
        }
        return result;
    }

    public long getAppRejectedCount() {
        return appRejectedCount.get();
    }

    public Map<String, Object> snapshotStatus() {
        return Map.of(
                "dbFaultActive", dbFaultActive.get(),
                "appNpeEnabled", appNpeEnabled.get(),
                "appPoolSaturated", appPoolSaturated.get(),
                "degradeSwitches", Map.copyOf(degradeSwitches),
                "appRejectedCount", appRejectedCount.get(),
                "bufferedErrorLogs", errorLogBuffer.size()
        );
    }

    private void recordErrorLog(String endpoint, String exceptionType, String message) {
        String traceId = TraceContext.getTraceId();
        AppErrorLog logEntry = new AppErrorLog(
                Instant.now().toString(),
                traceId != null ? traceId : "SIM-NO-TRACE",
                endpoint,
                exceptionType,
                message
        );
        errorLogBuffer.addFirst(logEntry);
        while (errorLogBuffer.size() > MAX_LOG_BUFFER_SIZE) {
            errorLogBuffer.pollLast();
        }
    }

    private void releasePoolBlocker() {
        CountDownLatch old = appPoolBlockLatch.getAndSet(null);
        if (old != null) {
            old.countDown();
        }
    }

    @PreDestroy
    public void shutdown() {
        releasePoolBlocker();
        dbFaultDriver.shutdownNow();
    }
}
