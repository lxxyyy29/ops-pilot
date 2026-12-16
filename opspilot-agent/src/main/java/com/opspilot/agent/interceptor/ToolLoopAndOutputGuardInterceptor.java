package com.opspilot.agent.interceptor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * 切面 B · Layer 3（order=300）：死循环检测 + 单工具超时保护(8s) + 超 4KB 输出脱敏与智能头尾裁剪
 */
@Component
public class ToolLoopAndOutputGuardInterceptor implements ToolCallInterceptor {

    private static final Logger log = LoggerFactory.getLogger(ToolLoopAndOutputGuardInterceptor.class);

    public static final long DEFAULT_TIMEOUT_MS = 8_000L;
    public static final int DEFAULT_MAX_OUTPUT_CHARS = 4_000;

    private static final Pattern SECRET_KV_PATTERN = Pattern.compile(
            "(?i)(password|passwd|secret|api[_-]?key|token|authorization)(\\s*[:=]\\s*\"?)([^\"\\s,&}]+)");
    private static final Pattern BEARER_TOKEN_PATTERN = Pattern.compile(
            "(?i)(sk-|ghp_|gho_)[A-Za-z0-9_\\-]{8,}");

    private final ObjectMapper objectMapper;
    private final long timeoutMs;
    private final int maxOutputChars;

    @Autowired
    public ToolLoopAndOutputGuardInterceptor(ObjectMapper objectMapper) {
        this(objectMapper, DEFAULT_TIMEOUT_MS, DEFAULT_MAX_OUTPUT_CHARS);
    }

    public ToolLoopAndOutputGuardInterceptor(ObjectMapper objectMapper, long timeoutMs, int maxOutputChars) {
        this.objectMapper = objectMapper;
        this.timeoutMs = Math.max(50L, timeoutMs);
        this.maxOutputChars = Math.max(256, maxOutputChars);
    }

    @Override
    public int order() {
        return 300;
    }

    @Override
    public ToolExecutionOutcome intercept(ToolCallContext context, ToolCallChain chain) {
        String toolName = context.getRequest().name();

        // 1. 死循环检测（连续重复相同 tool+args 或单会话重复超限）
        if (context.getLoopDetector() != null) {
            ToolLoopDetector.CheckResult check = context.getLoopDetector()
                    .checkAndRecord(toolName, context.getRequest().argumentsJson());
            if (check.blocked()) {
                log.warn("工具调用死循环拦截: ticketId={}, tool={}, reason={}",
                        context.getAgentContext().ticketId(), toolName, check.reason());
                String json = toErrorJson("TOOL_LOOP_DETECTED",
                        check.reason() + "。请直接复用已有 [EV-x] 证据，或改调其他探针工具。");
                return ToolExecutionOutcome.loopBlocked(toolName, check.reason(), json);
            }
        }

        // 2. 单工具超时保护（默认 8 秒，避免慢探针拖垮排障线程池）
        ToolExecutionOutcome outcome;
        CompletableFuture<ToolExecutionOutcome> future = CompletableFuture.supplyAsync(() -> chain.proceed(context));
        try {
            outcome = future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException tex) {
            future.cancel(true);
            String reason = "工具 " + toolName + " 执行超时（>" + timeoutMs + "ms），已强制熔断中断";
            log.warn("单工具超时拦截: ticketId={}, {}", context.getAgentContext().ticketId(), reason);
            return ToolExecutionOutcome.timedOut(toolName, reason, toErrorJson("TOOL_EXECUTION_TIMEOUT", reason));
        } catch (Exception ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            String reason = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            log.error("工具调用链异常: tool={}, err={}", toolName, reason);
            return ToolExecutionOutcome.error(toolName, reason, toErrorJson("TOOL_EXECUTION_ERROR", reason));
        }

        if (outcome == null || outcome.toolMessageJson() == null) {
            return outcome;
        }

        // 3. 敏感凭据脱敏 + 超 4KB 智能头尾摘要裁剪（保留开头结构与末尾关键报错）
        String redacted = redactSecrets(outcome.toolMessageJson());
        String trimmed = smartTruncate(redacted, maxOutputChars);
        if (trimmed.equals(outcome.toolMessageJson())) {
            return outcome;
        }

        return new ToolExecutionOutcome(
                outcome.success(),
                outcome.denied(),
                outcome.loopBlocked(),
                outcome.timedOut(),
                outcome.suspendedForHitl(),
                outcome.toolName(),
                outcome.evidenceId(),
                outcome.rawResult(),
                trimmed,
                outcome.errorReason(),
                outcome.hitlActionId()
        );
    }

    public static String redactSecrets(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String step1 = SECRET_KV_PATTERN.matcher(raw).replaceAll("$1$2***REDACTED***");
        return BEARER_TOKEN_PATTERN.matcher(step1).replaceAll("$1***REDACTED***");
    }

    public static String smartTruncate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text;
        }
        int headLen = (int) (maxLen * 0.65);
        int tailLen = Math.max(120, maxLen - headLen - 64);
        int omitted = text.length() - headLen - tailLen;
        return text.substring(0, headLen)
                + "\n...[已智能裁剪中间 " + omitted + " 字符以控制上下文窗口]...\n"
                + text.substring(text.length() - tailLen);
    }

    private String toErrorJson(String code, String message) {
        try {
            return objectMapper.writeValueAsString(Map.of("error", code, "message", message));
        } catch (Exception ex) {
            return "{\"error\":\"" + code + "\"}";
        }
    }
}
