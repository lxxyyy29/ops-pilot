package com.opspilot.common.trace;

import com.alibaba.ttl.TransmittableThreadLocal;
import org.slf4j.MDC;

import java.util.UUID;

/**
 * 全链路追踪上下文：
 * - 基于 TransmittableThreadLocal 保存 traceId / ticketId / ticketNo
 * - 同步维护 SLF4J MDC（与 application.yml 中 %X{traceId} / %X{ticketId} 严格对齐）
 * - 配合 TraceTaskDecorator 在异步线程池中安全透传并在 finally 清理，防止线程复用串日志
 */
public final class TraceContext {

    public static final String MDC_TRACE_ID = "traceId";
    public static final String MDC_TICKET_ID = "ticketId";
    public static final String MDC_TICKET_NO = "ticketNo";

    private static final TransmittableThreadLocal<TraceSnapshot> HOLDER = new TransmittableThreadLocal<>();
    private static final TransmittableThreadLocal<Long> CURRENT_PROJECT_ID = new TransmittableThreadLocal<>();

    private TraceContext() {
    }

    public record TraceSnapshot(String traceId, Long ticketId, String ticketNo) {
        public boolean isEmpty() {
            return traceId == null && ticketId == null && ticketNo == null;
        }
    }

    public static String newTraceId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    public static String ensureTraceId() {
        TraceSnapshot current = HOLDER.get();
        if (current != null && current.traceId() != null && !current.traceId().isBlank()) {
            return current.traceId();
        }
        String generated = newTraceId();
        set(generated, current != null ? current.ticketId() : null, current != null ? current.ticketNo() : null);
        return generated;
    }

    public static void set(String traceId, Long ticketId, String ticketNo) {
        TraceSnapshot snapshot = new TraceSnapshot(traceId, ticketId, ticketNo);
        HOLDER.set(snapshot);
        syncMdc(snapshot);
    }

    public static void bindTicket(Long ticketId, String ticketNo) {
        String traceId = ensureTraceId();
        set(traceId, ticketId, ticketNo);
    }

    public static TraceSnapshot capture() {
        TraceSnapshot current = HOLDER.get();
        if (current != null) {
            return current;
        }
        String mdcTraceId = MDC.get(MDC_TRACE_ID);
        String mdcTicketId = MDC.get(MDC_TICKET_ID);
        String mdcTicketNo = MDC.get(MDC_TICKET_NO);
        if (mdcTraceId == null && mdcTicketId == null && mdcTicketNo == null) {
            return null;
        }
        Long parsedTicketId = null;
        if (mdcTicketId != null && !mdcTicketId.isBlank()) {
            try {
                parsedTicketId = Long.parseLong(mdcTicketId);
            } catch (NumberFormatException ignored) {
                parsedTicketId = null;
            }
        }
        return new TraceSnapshot(mdcTraceId, parsedTicketId, mdcTicketNo);
    }

    public static void restore(TraceSnapshot snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            clear();
            return;
        }
        HOLDER.set(snapshot);
        syncMdc(snapshot);
    }

    public static String getTraceId() {
        TraceSnapshot snapshot = HOLDER.get();
        return snapshot != null ? snapshot.traceId() : MDC.get(MDC_TRACE_ID);
    }

    public static Long getTicketId() {
        TraceSnapshot snapshot = HOLDER.get();
        return snapshot != null ? snapshot.ticketId() : null;
    }

    public static String getTicketNo() {
        TraceSnapshot snapshot = HOLDER.get();
        return snapshot != null ? snapshot.ticketNo() : MDC.get(MDC_TICKET_NO);
    }

    public static void bindProjectId(Long projectId) {
        if (projectId == null || projectId <= 0L) {
            CURRENT_PROJECT_ID.remove();
        } else {
            CURRENT_PROJECT_ID.set(projectId);
        }
    }

    public static Long getProjectId() {
        return CURRENT_PROJECT_ID.get();
    }

    public static void clearProjectId() {
        CURRENT_PROJECT_ID.remove();
    }

    public static void clear() {
        HOLDER.remove();
        CURRENT_PROJECT_ID.remove();
        MDC.remove(MDC_TRACE_ID);
        MDC.remove(MDC_TICKET_ID);
        MDC.remove(MDC_TICKET_NO);
    }

    private static void syncMdc(TraceSnapshot snapshot) {
        putOrRemove(MDC_TRACE_ID, snapshot.traceId());
        putOrRemove(MDC_TICKET_ID, snapshot.ticketId() != null ? String.valueOf(snapshot.ticketId()) : null);
        putOrRemove(MDC_TICKET_NO, snapshot.ticketNo());
    }

    private static void putOrRemove(String key, String value) {
        if (value == null || value.isBlank()) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }
}
