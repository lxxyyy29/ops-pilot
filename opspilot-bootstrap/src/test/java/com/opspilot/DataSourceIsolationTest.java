package com.opspilot;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 1.1 物理隔离红线验证：
 * 1. 验证控制面/靶场/探针/PG 四个连接池各自连向正确数据库且池名、上限正确
 * 2. 将靶场 5 个连接全部打满(SELECT SLEEP)，实测：
 *    - 靶场第 6 个请求立即连接超时报错
 *    - 控制面主库与只读探针库毫秒级返回，且探针成功捕获靶场慢 SQL
 */
@SpringBootTest(properties = "opspilot.mq.consumers.enabled=false")
class DataSourceIsolationTest {

    @Autowired
    @Qualifier("opspilotDataSource")
    private HikariDataSource opspilotDataSource;

    @Autowired
    @Qualifier("simulatorTargetDataSource")
    private HikariDataSource simulatorTargetDataSource;

    @Autowired
    @Qualifier("probeDataSource")
    private HikariDataSource probeDataSource;

    @Autowired
    @Qualifier("pgRagDataSource")
    private HikariDataSource pgRagDataSource;

    @Autowired
    @Qualifier("opspilotJdbcTemplate")
    private JdbcTemplate opspilotJdbcTemplate;

    @Autowired
    @Qualifier("simulatorJdbcTemplate")
    private JdbcTemplate simulatorJdbcTemplate;

    @Autowired
    @Qualifier("probeJdbcTemplate")
    private JdbcTemplate probeJdbcTemplate;

    @Autowired
    @Qualifier("pgRagJdbcTemplate")
    private JdbcTemplate pgRagJdbcTemplate;

    @Test
    void shouldConnectAllFourIsolatedDataSources() {
        assertThat(opspilotDataSource.getPoolName()).isEqualTo("opspilot-control-pool");
        assertThat(simulatorTargetDataSource.getPoolName()).isEqualTo("opspilot-sim-target-pool");
        assertThat(probeDataSource.getPoolName()).isEqualTo("opspilot-probe-pool");
        assertThat(pgRagDataSource.getPoolName()).isEqualTo("opspilot-pg-rag-pool");

        assertThat(opspilotJdbcTemplate.queryForObject("SELECT DATABASE()", String.class))
                .isEqualTo("opspilot");
        assertThat(simulatorJdbcTemplate.queryForObject("SELECT DATABASE()", String.class))
                .isEqualTo("opspilot_sim");
        assertThat(probeJdbcTemplate.queryForObject("SELECT DATABASE()", String.class))
                .isEqualTo("opspilot_sim");
        assertThat(pgRagJdbcTemplate.queryForObject("SELECT current_database()", String.class))
                .isEqualTo("opspilot_rag");
    }

    @Test
    void shouldKeepControlAndProbeFastWhenSimulatorPoolIsExhausted() throws InterruptedException {
        int simPoolSize = simulatorTargetDataSource.getMaximumPoolSize();
        assertThat(simPoolSize).isEqualTo(5);

        // 先预热控制面连接池与 ops_ticket 表元数据，排除冷启动首查干扰
        opspilotJdbcTemplate.queryForObject("SELECT COUNT(*) FROM ops_ticket", Integer.class);
        probeJdbcTemplate.queryForObject("SELECT 1", Integer.class);

        ExecutorService pool = Executors.newFixedThreadPool(simPoolSize);
        CountDownLatch started = new CountDownLatch(simPoolSize);

        try {
            // 1. 并发占满靶场全部 5 个连接，每条占用 5 秒
            for (int i = 0; i < simPoolSize; i++) {
                pool.submit(() -> {
                    started.countDown();
                    simulatorJdbcTemplate.queryForObject("SELECT SLEEP(5)", Integer.class);
                });
            }
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            // 稍等 300ms 确保 5 条 SQL 已进入 MySQL 执行态
            Thread.sleep(300);

            // 2. 验证靶场池已被彻底打满：第 6 个连接在 2s 超时后直接失败
            assertThat(simulatorTargetDataSource.getHikariPoolMXBean().getActiveConnections())
                    .isEqualTo(simPoolSize);
            assertThatThrownBy(() -> simulatorJdbcTemplate.queryForObject("SELECT 1", Integer.class))
                    .isInstanceOfAny(CannotGetJdbcConnectionException.class, DataAccessResourceFailureException.class);

            // 3. 验证控制面主库丝毫不受影响（RT < 20ms 红线）
            long t0 = System.nanoTime();
            Integer ticketTableCheck = opspilotJdbcTemplate.queryForObject("SELECT COUNT(*) FROM ops_ticket", Integer.class);
            long controlRtMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

            assertThat(ticketTableCheck).isNotNull();
            assertThat(controlRtMs).as("控制面主库 RT 应小于 20ms，实际=%dms", controlRtMs).isLessThan(20);

            // 4. 验证探针面独立只读池不受靶场打满影响，且能抓到正在 SLEEP 的靶场慢 SQL
            long t1 = System.nanoTime();
            List<Map<String, Object>> processes = probeJdbcTemplate.queryForList("SHOW FULL PROCESSLIST");
            long probeRtMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t1);

            long sleepQueries = processes.stream()
                    .filter(row -> "opspilot_sim".equals(row.get("db")))
                    .filter(row -> row.get("Info") != null && row.get("Info").toString().contains("SLEEP"))
                    .count();
            assertThat(probeRtMs).as("探针面查询 RT 应小于 50ms，实际=%dms", probeRtMs).isLessThan(50);
            assertThat(sleepQueries).as("探针应从 PROCESSLIST 捕获靶场慢 SQL").isGreaterThanOrEqualTo(1);
        } finally {
            pool.shutdown();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
