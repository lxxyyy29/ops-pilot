package com.opspilot.controller;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.model.Result;
import com.opspilot.common.spi.TargetProbePort;
import com.opspilot.simulator.FaultSimulator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 四域可控故障靶场 REST 接口（Phase 1 加固：高危触发/恢复限定 ADMIN 且受 opspilot.simulator.enabled 控制）。
 */
@RestController
@RequestMapping("/api/simulator")
public class SimulatorController {

    private final FaultSimulator faultSimulator;
    private final TargetProbePort targetProbePort;
    private final boolean simulatorEnabled;

    public SimulatorController(
            FaultSimulator faultSimulator,
            TargetProbePort targetProbePort,
            @Value("${opspilot.simulator.enabled:true}") boolean simulatorEnabled) {
        this.faultSimulator = faultSimulator;
        this.targetProbePort = targetProbePort;
        this.simulatorEnabled = simulatorEnabled;
    }

    @PostMapping("/fault/{domain}/trigger")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Map<String, Object>> triggerFault(
            @PathVariable String domain,
            @RequestParam(defaultValue = "30") int durationSec,
            @RequestParam(defaultValue = "true") boolean saturatePool,
            @RequestParam(defaultValue = "512") int sizeKb,
            @RequestParam(defaultValue = "5000") int burstCount) {
        ensureSimulatorEnabled();
        String normalized = domain.toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "DB" -> Result.ok(faultSimulator.triggerDbPoolExhaustion(durationSec));
            case "APP" -> Result.ok(faultSimulator.triggerAppFault(saturatePool));
            case "REDIS" -> Result.ok(faultSimulator.triggerRedisBigKeyFault(sizeKb, 3));
            case "MQ" -> Result.ok(faultSimulator.triggerMqLagFault(burstCount));
            default -> throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD,
                    "不支持的故障域（仅支持 DB / APP / REDIS / MQ），收到: " + domain);
        };
    }

    @PostMapping("/fault/{domain}/recover")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Map<String, Object>> recoverFault(@PathVariable String domain) {
        ensureSimulatorEnabled();
        String normalized = domain.toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "DB" -> Result.ok(faultSimulator.recoverDbFault());
            case "APP" -> Result.ok(faultSimulator.recoverAppFault());
            case "REDIS" -> Result.ok(faultSimulator.recoverRedisFault());
            case "MQ" -> Result.ok(faultSimulator.recoverMqFault());
            case "ALL" -> {
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("db", faultSimulator.recoverDbFault());
                summary.put("app", faultSimulator.recoverAppFault());
                summary.put("redis", faultSimulator.recoverRedisFault());
                summary.put("mq", faultSimulator.recoverMqFault());
                yield Result.ok(summary);
            }
            default -> throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD,
                    "不支持的恢复域: " + domain);
        };
    }

    @GetMapping("/status")
    public Result<Map<String, Object>> status() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("enabled", simulatorEnabled);
        data.put("simulator", faultSimulator.snapshotStatus());
        data.put("dbPool", targetProbePort.getHikariPoolMetrics());
        data.put("appThreadPool", targetProbePort.getJvmThreadPoolMetrics());
        if (simulatorEnabled) {
            data.put("activeSlowSqlCount", targetProbePort.queryActiveSlowSql(1).size());
            data.put("redisBigKeyCount", targetProbePort.scanBigKeys(FaultSimulator.SIM_REDIS_PREFIX, 10).size());
            data.put("mqLag", targetProbePort.getMqConsumerLag(
                    FaultSimulator.SIM_MQ_TOPIC, FaultSimulator.SIM_MQ_CONSUMER_GROUP));
        } else {
            // 免 Docker 单机版或靶场关闭时，不执行 MySQL SHOW FULL PROCESSLIST 与 Redis SCAN
            data.put("activeSlowSqlCount", 0);
            data.put("redisBigKeyCount", 0);
            data.put("mqLag", new TargetProbePort.MqConsumerLagInfo(
                    FaultSimulator.SIM_MQ_TOPIC, FaultSimulator.SIM_MQ_CONSUMER_GROUP, false, 0L, 0L, 0L, 0));
        }
        return Result.ok(data);
    }

    @GetMapping("/order/{orderNo}")
    public Result<Map<String, Object>> simulateOrder(@PathVariable String orderNo) {
        return Result.ok(faultSimulator.simulateOrderEndpoint(orderNo));
    }

    private void ensureSimulatorEnabled() {
        if (!simulatorEnabled) {
            throw new BizException(ErrorCode.TOOL_PERMISSION_DENIED, "当前环境已关闭故障靶场写入操作");
        }
    }
}
