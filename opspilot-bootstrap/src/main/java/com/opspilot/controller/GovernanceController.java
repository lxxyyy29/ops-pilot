package com.opspilot.controller;

import com.opspilot.common.model.Result;
import com.opspilot.gov.circuit.LlmCircuitBreaker;
import com.opspilot.gov.ratelimit.PriorityAgingRateLimiter;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 生产级高可用治理实时遥测接口（限流水位/老化提权计数 + 三态熔断器状态观测）
 */
@RestController
@RequestMapping("/api/governance")
public class GovernanceController {

    private final PriorityAgingRateLimiter rateLimiter;
    private final LlmCircuitBreaker circuitBreaker;

    public GovernanceController(
            PriorityAgingRateLimiter rateLimiter,
            LlmCircuitBreaker circuitBreaker) {
        this.rateLimiter = rateLimiter;
        this.circuitBreaker = circuitBreaker;
    }

    @GetMapping("/status")
    public Result<Map<String, Object>> status() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("rateLimiter", rateLimiter.snapshotStats());
        data.put("circuitBreaker", circuitBreaker.snapshot());
        return Result.ok(data);
    }

    @PostMapping("/circuit/reset")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Map<String, Object>> resetCircuit() {
        circuitBreaker.reset();
        return Result.ok(circuitBreaker.snapshot());
    }
}
