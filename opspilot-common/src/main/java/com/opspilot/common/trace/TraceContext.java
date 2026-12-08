package com.opspilot.common.trace;

import com.alibaba.ttl.TransmittableThreadLocal;
import org.slf4j.MDC;

import java.util.UUID;

/**
 * 全链路上下文（MDC + TransmittableThreadLocal，保障 CompletableFuture 异步多域取证不丢 traceId/ticketId）
 */
public final class TraceContext {

    public static final String TRACE_ID_KEY = "traceId";
    public static final String TICKET_ID_KEY = "ticketId";

    private static final TransmittableThreadLocal<ContextHolder> CONTEXT = new TransmittableThreadLocal<>();

    private TraceContext() {
    }

    public record ContextHolder(String traceId, Long ticketId) {
    }

    public static String initTrace(String traceId, Long ticketId) {
        String effectiveTraceId = (traceId == null || traceId.isBlank())
                ? UUID.randomUUID().toString().replace("-", "")
                : traceId;
        CONTEXT.set(new ContextHolder(effectiveTraceId, ticketId));
        MDC.put(TRACE_ID_KEY, effectiveTraceId);
        if (ticketId != null) {
            MDC.put(TICKET_ID_KEY, String.valueOf(ticketId));
        }
        return effectiveTraceId;
    }

    public static String currentTraceId() {
        ContextHolder holder = CONTEXT.get();
        return holder != null ? holder.traceId() : MDC.get(TRACE_ID_KEY);
    }

    public static Long currentTicketId() {
        ContextHolder holder = CONTEXT.get();
        return holder != null ? holder.ticketId() : null;
    }

    public static void clear() {
        CONTEXT.remove();
        MDC.remove(TRACE_ID_KEY);
        MDC.remove(TICKET_ID_KEY);
    }
}
