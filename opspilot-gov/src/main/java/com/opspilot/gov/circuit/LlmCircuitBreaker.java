package com.opspilot.gov.circuit;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 大模型三态熔断器（CLOSED / OPEN / HALF_OPEN · 对齐设计基线 §8.2）：
 * - CLOSED：维护滑动窗口（默认 60s 内最近 10 次调用）：
 *   1. 失败率 >= 50%（至少 4 次样本）-> 切至 OPEN
 *   2. 连续 3 次触发首包/响应超时（TTFT > ttftTimeoutMs，默认 5000ms）或 HTTP 429/5xx 失败 -> 切至 OPEN
 * - OPEN：冷却期（默认 30s）内直接短路抛 LLM_CIRCUIT_OPEN，交由上游确定性规则降级引擎产出 DEGRADED_DONE
 * - HALF_OPEN：冷却期结束放行 1~2 个探测请求；全部正常（且未超 TTFT）恢复 CLOSED，任一失败立刻退回 OPEN
 * - 状态变更同步镜像写入 Redis 无 TTL 治理键 opspilot:cb:llm:state 供集群观测
 */
@Component
public class LlmCircuitBreaker {

    private static final Logger log = LoggerFactory.getLogger(LlmCircuitBreaker.class);
    private static final String REDIS_STATE_KEY = "opspilot:cb:llm:state";

    public enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private record CallRecord(long timestampMs, boolean failed, long latencyMs) {
    }

    private final StringRedisTemplate stringRedisTemplate;
    private final int windowSize;
    private final long windowDurationMs;
    private final int minCallsInWindow;
    private final double failureRateThreshold;
    private final int consecutiveFailureThreshold;
    private final long ttftTimeoutMs;
    private final long openCooldownMs;
    private final int halfOpenProbeLimit;

    private State state = State.CLOSED;
    private long openedAtMs = 0L;
    private int consecutiveFailures = 0;
    private int halfOpenInFlight = 0;
    private int halfOpenSuccesses = 0;
    private long totalTrips = 0L;
    private String lastTripReason = "";
    private final Deque<CallRecord> slidingWindow = new ArrayDeque<>();

    @Autowired
    public LlmCircuitBreaker(
            @Autowired(required = false) StringRedisTemplate stringRedisTemplate,
            @Value("${opspilot.gov.circuit.window-size:10}") int windowSize,
            @Value("${opspilot.gov.circuit.window-duration-ms:60000}") long windowDurationMs,
            @Value("${opspilot.gov.circuit.min-calls:4}") int minCallsInWindow,
            @Value("${opspilot.gov.circuit.failure-rate-threshold:0.5}") double failureRateThreshold,
            @Value("${opspilot.gov.circuit.consecutive-failure-threshold:3}") int consecutiveFailureThreshold,
            @Value("${opspilot.gov.circuit.ttft-timeout-ms:5000}") long ttftTimeoutMs,
            @Value("${opspilot.gov.circuit.open-cooldown-ms:30000}") long openCooldownMs,
            @Value("${opspilot.gov.circuit.half-open-probes:2}") int halfOpenProbeLimit) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.windowSize = Math.max(4, windowSize);
        this.windowDurationMs = Math.max(1_000L, windowDurationMs);
        this.minCallsInWindow = Math.max(2, minCallsInWindow);
        this.failureRateThreshold = Math.max(0.1D, Math.min(1.0D, failureRateThreshold));
        this.consecutiveFailureThreshold = Math.max(1, consecutiveFailureThreshold);
        this.ttftTimeoutMs = Math.max(100L, ttftTimeoutMs);
        this.openCooldownMs = Math.max(100L, openCooldownMs);
        this.halfOpenProbeLimit = Math.max(1, halfOpenProbeLimit);
    }

    public synchronized void beforeCall() {
        long now = System.currentTimeMillis();
        if (state == State.OPEN) {
            if (now - openedAtMs >= openCooldownMs) {
                transitionTo(State.HALF_OPEN, "冷却期结束，进入半开探测态");
                halfOpenInFlight = 1;
                halfOpenSuccesses = 0;
                return;
            }
            throw new BizException(ErrorCode.LLM_CIRCUIT_OPEN,
                    "LLM 熔断器处于 OPEN 状态，短路触发规则降级（上次熔断原因：" + lastTripReason + "）");
        }

        if (state == State.HALF_OPEN) {
            if (halfOpenInFlight + halfOpenSuccesses >= halfOpenProbeLimit) {
                throw new BizException(ErrorCode.LLM_CIRCUIT_OPEN,
                        "LLM 熔断器处于 HALF_OPEN 探测期，超出探测并发名额，暂短路降级");
            }
            halfOpenInFlight++;
        }
    }

    public synchronized void onSuccess(long latencyMs) {
        // 首包/慢响应 TTFT 超时探测：即使返回 200，只要耗时突破 ttftTimeoutMs 也记为慢超时故障！
        if (latencyMs > ttftTimeoutMs) {
            onFailure("TTFT 首包/响应超时: " + latencyMs + "ms > " + ttftTimeoutMs + "ms", latencyMs);
            return;
        }

        long now = System.currentTimeMillis();
        if (state == State.HALF_OPEN) {
            halfOpenInFlight = Math.max(0, halfOpenInFlight - 1);
            halfOpenSuccesses++;
            if (halfOpenSuccesses >= halfOpenProbeLimit) {
                consecutiveFailures = 0;
                slidingWindow.clear();
                transitionTo(State.CLOSED, "半开探测连续 " + halfOpenProbeLimit + " 次健康恢复 CLOSED");
            }
            return;
        }

        consecutiveFailures = 0;
        recordWindow(now, false, latencyMs);
    }

    public synchronized void onFailure(String reason, long latencyMs) {
        long now = System.currentTimeMillis();
        String safeReason = (reason != null && !reason.isBlank()) ? reason : "LLM call failed";

        if (state == State.HALF_OPEN) {
            halfOpenInFlight = Math.max(0, halfOpenInFlight - 1);
            halfOpenSuccesses = 0;
            tripOpen("半开探测失败立即回退 OPEN: " + safeReason, now);
            return;
        }

        consecutiveFailures++;
        recordWindow(now, true, latencyMs);

        if (consecutiveFailures >= consecutiveFailureThreshold) {
            tripOpen("连续失败/TTFT超时达阈值(" + consecutiveFailures + "次): " + safeReason, now);
            return;
        }

        double failureRate = computeFailureRate(now);
        if (slidingWindow.size() >= minCallsInWindow && failureRate >= failureRateThreshold) {
            tripOpen(String.format("滑动窗口失败率 %.0f%% >= %.0f%% (%d 样本): %s",
                    failureRate * 100, failureRateThreshold * 100, slidingWindow.size(), safeReason), now);
        }
    }

    public synchronized State getState() {
        if (state == State.OPEN && System.currentTimeMillis() - openedAtMs >= openCooldownMs) {
            return State.HALF_OPEN;
        }
        return state;
    }

    public synchronized boolean isOpen() {
        return getState() == State.OPEN;
    }

    public synchronized void reset() {
        this.state = State.CLOSED;
        this.openedAtMs = 0L;
        this.consecutiveFailures = 0;
        this.halfOpenInFlight = 0;
        this.halfOpenSuccesses = 0;
        this.lastTripReason = "";
        this.slidingWindow.clear();
        syncStateToRedis();
    }

    public synchronized Map<String, Object> snapshot() {
        long now = System.currentTimeMillis();
        pruneExpired(now);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", getState().name());
        data.put("windowSamples", slidingWindow.size());
        data.put("windowFailureRate", Math.round(computeFailureRate(now) * 1000.0D) / 1000.0D);
        data.put("consecutiveFailures", consecutiveFailures);
        data.put("totalTrips", totalTrips);
        data.put("lastTripReason", lastTripReason);
        data.put("ttftTimeoutMs", ttftTimeoutMs);
        data.put("openCooldownMs", openCooldownMs);
        return data;
    }

    private void tripOpen(String reason, long now) {
        this.openedAtMs = now;
        this.totalTrips++;
        this.lastTripReason = reason;
        transitionTo(State.OPEN, reason);
    }

    private void transitionTo(State next, String reason) {
        State prev = this.state;
        this.state = next;
        log.warn("LlmCircuitBreaker 状态跃迁: {} -> {}, reason={}", prev, next, reason);
        syncStateToRedis();
    }

    private void syncStateToRedis() {
        if (stringRedisTemplate == null) {
            return;
        }
        try {
            stringRedisTemplate.opsForValue().set(REDIS_STATE_KEY, state.name());
        } catch (Exception ex) {
            log.debug("同步熔断状态到 Redis 失败（本地状态不受影响）: {}", ex.getMessage());
        }
    }

    private void recordWindow(long now, boolean failed, long latencyMs) {
        pruneExpired(now);
        slidingWindow.addLast(new CallRecord(now, failed, latencyMs));
        while (slidingWindow.size() > windowSize) {
            slidingWindow.pollFirst();
        }
    }

    private void pruneExpired(long now) {
        long cutoff = now - windowDurationMs;
        while (!slidingWindow.isEmpty() && slidingWindow.peekFirst().timestampMs() < cutoff) {
            slidingWindow.pollFirst();
        }
    }

    private double computeFailureRate(long now) {
        pruneExpired(now);
        if (slidingWindow.isEmpty()) {
            return 0.0D;
        }
        long failedCount = slidingWindow.stream().filter(CallRecord::failed).count();
        return (double) failedCount / slidingWindow.size();
    }
}
