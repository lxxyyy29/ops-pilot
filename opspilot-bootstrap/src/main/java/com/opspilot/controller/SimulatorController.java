package com.opspilot.controller;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.model.Result;
import com.opspilot.common.spi.TargetProbePort;
import com.opspilot.simulator.FaultSimulator;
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
 * 故障靶场控制面 REST 接口（Phase 1：支持 DB 与 APP 故障触发、恢复与状态查看）
 */
@RestController
@RequestMapping("/api/simulator")
public class SimulatorController {

    private final FaultSimulator faultSimulator;
    private final TargetProbePort targetProbePort;

    public SimulatorController(FaultSimulator faultSimulator, TargetProbePort targetProbePort) {
        this.faultSimulator = faultSimulator;
        this.targetProbePort = targetProbePort;
    }

    @PostMapping("/fault/{domain}/trigger")
    public Result<Map<String, Object>> triggerFault(
            @PathVariable String domain,
            @RequestParam(defaultValue = "30") int durationSec,
            @RequestParam(defaultValue = "true") boolean saturatePool) {
        String normalized = domain.toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "DB" -> Result.ok(faultSimulator.triggerDbPoolExhaustion(durationSec));
            case "APP" -> Result.ok(faultSimulator.triggerAppFault(saturatePool));
            default -> throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD,
                    "Phase 1 仅开放 DB / APP 故障靶场，收到: " + domain);
        };
    }

    @PostMapping("/fault/{domain}/recover")
    public Result<Map<String, Object>> recoverFault(@PathVariable String domain) {
        String normalized = domain.toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "DB" -> Result.ok(faultSimulator.recoverDbFault());
            case "APP" -> Result.ok(faultSimulator.recoverAppFault());
            case "ALL" -> {
                Map<String, Object> summary = new LinkedHashMap<>();
                summary.put("db", faultSimulator.recoverDbFault());
                summary.put("app", faultSimulator.recoverAppFault());
                yield Result.ok(summary);
            }
            default -> throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD,
                    "不支持的恢复域: " + domain);
        };
    }

    @GetMapping("/status")
    public Result<Map<String, Object>> status() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("simulator", faultSimulator.snapshotStatus());
        data.put("dbPool", targetProbePort.getHikariPoolMetrics());
        data.put("appThreadPool", targetProbePort.getJvmThreadPoolMetrics());
        data.put("activeSlowSqlCount", targetProbePort.queryActiveSlowSql(1).size());
        return Result.ok(data);
    }

    @GetMapping("/order/{orderNo}")
    public Result<Map<String, Object>> simulateOrder(@PathVariable String orderNo) {
        return Result.ok(faultSimulator.simulateOrderEndpoint(orderNo));
    }
}
