package com.opspilot;

import com.opspilot.common.spi.TargetProbePort;
import com.opspilot.common.spi.TargetProbePort.AppErrorLog;
import com.opspilot.common.spi.TargetProbePort.PoolMetrics;
import com.opspilot.common.spi.TargetProbePort.SlowSqlInfo;
import com.opspilot.common.spi.TargetProbePort.ThreadPoolMetrics;
import com.opspilot.simulator.FaultSimulator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 1.3 端到端集成测试：
 * 1. DB 故障触发 -> 探针读连接池打满 + 抓到带标签的 SLEEP 慢 SQL -> 一键恢复后归零
 * 2. APP 故障触发(NPE + 线程池打满) -> 探针抓到队列积压/拒绝数/错误日志 -> 降级开关兜底 + 一键恢复
 */
@SpringBootTest(properties = "opspilot.mq.consumers.enabled=false")
class FaultSimulatorAndProbeTest {

    @Autowired
    private FaultSimulator faultSimulator;

    @Autowired
    private TargetProbePort targetProbePort;

    @AfterEach
    void cleanup() {
        faultSimulator.recoverDbFault();
        faultSimulator.recoverAppFault();
        faultSimulator.clearErrorLogs();
    }

    @Test
    void shouldTriggerProbeAndRecoverDbPoolExhaustion() throws InterruptedException {
        // 1. 触发 DB 慢 SQL 打满靶场连接池(pool=5)
        faultSimulator.triggerDbPoolExhaustion(20);
        // 等待 1.2 秒确保 PROCESSLIST Time >= 1
        Thread.sleep(1200);

        // 2. 通过六边形 SPI 探针获取连接池指标与慢 SQL
        PoolMetrics metrics = targetProbePort.getHikariPoolMetrics();
        assertThat(metrics.poolName()).isEqualTo("opspilot-sim-target-pool");
        assertThat(metrics.activeConnections()).isEqualTo(5);
        assertThat(metrics.maxPoolSize()).isEqualTo(5);

        List<SlowSqlInfo> slowSqls = targetProbePort.queryActiveSlowSql(1);
        assertThat(slowSqls).isNotEmpty();
        assertThat(slowSqls).allSatisfy(info -> {
            assertThat(info.db()).isEqualTo("opspilot_sim");
            assertThat(info.sqlText()).contains(FaultSimulator.SIM_SLOW_SQL_TAG);
            assertThat(info.processId()).isPositive();
        });

        // 3. 一键恢复（按白名单精准 KILL QUERY）
        Map<String, Object> recover = faultSimulator.recoverDbFault();
        assertThat(recover.get("recovered")).isEqualTo(true);
        assertThat(((Number) recover.get("killedSessions")).intValue()).isGreaterThanOrEqualTo(1);

        // 稍等连接归还后复查探针
        Thread.sleep(500);
        assertThat(targetProbePort.queryActiveSlowSql(1)).isEmpty();
        assertThat(targetProbePort.getHikariPoolMetrics().activeConnections()).isLessThanOrEqualTo(1);
    }

    @Test
    void shouldTriggerProbeDegradeAndRecoverAppFault() throws InterruptedException {
        // 1. 触发 APP 故障（NPE 开关 + 塞满 simulatorBizExecutor 触发拒绝）
        faultSimulator.triggerAppFault(true);

        // 再主动调一次模拟订单接口，确认抛出真实 NPE 并写入错误日志
        assertThatThrownBy(() -> faultSimulator.simulateOrderEndpoint("ORD-9527"))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("ORD-9527");

        // 2. 探针取证：线程池指标应看到队列打满且出现拒绝计数
        ThreadPoolMetrics tpMetrics = targetProbePort.getJvmThreadPoolMetrics();
        assertThat(tpMetrics.poolName()).isEqualTo("sim-biz-");
        assertThat(tpMetrics.queueSize()).isGreaterThan(0);
        assertThat(tpMetrics.rejectedCount()).isGreaterThanOrEqualTo(1);

        // 探针取证：错误日志中同时捕获 NPE 与 TaskRejectedException
        List<AppErrorLog> logs = targetProbePort.tailAppErrorLogs(null, 10);
        assertThat(logs).extracting(AppErrorLog::exceptionType)
                .contains("NullPointerException", "TaskRejectedException");

        // 3. 开启端点降级开关：无需关 NPE 开关，接口即刻走兜底返回正常
        faultSimulator.toggleDegradeSwitch(FaultSimulator.SIM_ORDER_ENDPOINT, true);
        Map<String, Object> degradedResp = faultSimulator.simulateOrderEndpoint("ORD-9528");
        assertThat(degradedResp.get("status")).isEqualTo("DEGRADED_OK");

        // 4. 一键恢复：关闭 NPE 与降级开关，释放阻塞线程池，接口恢复正常 OK
        faultSimulator.recoverAppFault();
        Thread.sleep(300);
        Map<String, Object> normalResp = faultSimulator.simulateOrderEndpoint("ORD-9529");
        assertThat(normalResp.get("status")).isEqualTo("OK");
        assertThat(targetProbePort.getJvmThreadPoolMetrics().queueSize()).isZero();
    }
}
