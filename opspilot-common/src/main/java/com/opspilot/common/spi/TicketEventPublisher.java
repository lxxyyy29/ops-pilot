package com.opspilot.common.spi;

import com.opspilot.common.enums.TicketEventType;

/**
 * 六边形架构 · 排障事件发布端口（Ports）
 * 由 opspilot-agent 在推理与工具调用过程中发布事件，
 * 由 opspilot-bootstrap 的 SSE/事件持久化适配器实现（先落 ops_ticket_event 拿自增 id，再实时推送 SSE）。
 */
public interface TicketEventPublisher {

    /**
     * 持久化并实时推送一条工单事件，返回全局递增事件 ID（作为 SSE Last-Event-ID）
     */
    Long publish(Long ticketId, TicketEventType eventType, String agentName, Object payload);

    /**
     * 工单到达终态时调用，向订阅端发送 done 并关闭/清理 SseEmitter 防内存泄漏
     */
    void complete(Long ticketId);
}
