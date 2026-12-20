package com.opspilot.sse;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.mapper.OpsTicketEventMapper;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.spi.TicketEventPublisher;
import com.opspilot.notify.NotificationDispatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 六边形架构 · SSE 事件持久化与实时推送适配器（实现 TicketEventPublisher）：
 * 1. 每条事件先落库 ops_ticket_event 拿到 MySQL 全局单调递增 ID（直接作为 SSE id: 字段）
 * 2. 客户端断线重连携带 Last-Event-ID 时，先从 DB 补发 id > lastEventId 的历史事件再切入实时推送
 * 3. 每 15s 发送注释心跳 : keep-alive 保活，死连接自动剔除；终态发 done 并释放防内存泄漏
 */
@Component
public class SseTicketEventPublisher implements TicketEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(SseTicketEventPublisher.class);

    private final OpsTicketEventMapper eventMapper;
    private final OpsTicketMapper ticketMapper;
    private final ObjectMapper objectMapper;
    private final NotificationDispatchService notificationDispatchService;
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<SseEmitter>> registry = new ConcurrentHashMap<>();

    public SseTicketEventPublisher(
            OpsTicketEventMapper eventMapper,
            OpsTicketMapper ticketMapper,
            ObjectMapper objectMapper) {
        this(eventMapper, ticketMapper, objectMapper, null);
    }

    @Autowired
    public SseTicketEventPublisher(
            OpsTicketEventMapper eventMapper,
            OpsTicketMapper ticketMapper,
            ObjectMapper objectMapper,
            @Autowired(required = false) NotificationDispatchService notificationDispatchService) {
        this.eventMapper = eventMapper;
        this.ticketMapper = ticketMapper;
        this.objectMapper = objectMapper;
        this.notificationDispatchService = notificationDispatchService;
    }

    @Override
    public Long publish(Long ticketId, TicketEventType eventType, String agentName, Object payload) {
        String payloadJson = toJson(payload);

        OpsTicketEvent entity = new OpsTicketEvent();
        entity.setTicketId(ticketId);
        entity.setEventType(eventType.getCode());
        entity.setAgentName(agentName);
        entity.setPayloadJson(payloadJson);
        entity.setCreateTime(LocalDateTime.now());
        eventMapper.insert(entity);

        Long eventId = entity.getId();
        broadcast(ticketId, eventId, eventType.getCode(), payloadJson);
        if (notificationDispatchService != null
                && (eventType == TicketEventType.STATE_CHANGE
                || eventType == TicketEventType.RCA_REPORT
                || eventType == TicketEventType.HITL_CARD
                || eventType == TicketEventType.VERIFY_RESULT)) {
            try {
                OpsTicket ticket = ticketMapper.selectById(ticketId);
                notificationDispatchService.dispatchForTicketEvent(ticket, eventType, payloadJson);
            } catch (Exception ex) {
                log.debug("触发多渠道异步通知异常（忽略，不影响 SSE 主链）: ticketId={}, err={}", ticketId, ex.getMessage());
            }
        }
        return eventId;
    }

    @Override
    public void complete(Long ticketId) {
        publish(ticketId, TicketEventType.DONE, "System", Map.of("ticketId", ticketId, "done", true));
        CopyOnWriteArrayList<SseEmitter> emitters = registry.remove(ticketId);
        if (emitters == null) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // 连接已关闭时忽略
            }
        }
    }

    /**
     * 订阅工单 SSE 实时流（自动先补发 Last-Event-ID 之后的历史事件，再接入实时推送）
     */
    public SseEmitter subscribe(Long ticketId, Long lastEventId) {
        long cursor = lastEventId != null && lastEventId > 0 ? lastEventId : 0L;
        SseEmitter emitter = new SseEmitter(0L);

        List<OpsTicketEvent> missedEvents = replayEventsAfter(ticketId, cursor);
        boolean alreadyDone = false;
        for (OpsTicketEvent event : missedEvents) {
            try {
                emitter.send(SseEmitter.event()
                        .id(String.valueOf(event.getId()))
                        .name(event.getEventType())
                        .data(event.getPayloadJson()));
                if (TicketEventType.DONE.getCode().equals(event.getEventType())) {
                    alreadyDone = true;
                }
            } catch (IOException ex) {
                emitter.completeWithError(ex);
                return emitter;
            }
        }

        // 若工单已到终态，补发历史后直接关闭连接，不再占用内存注册表
        OpsTicket ticket = ticketMapper.selectById(ticketId);
        if (alreadyDone || (ticket != null && TicketStatus.valueOf(ticket.getStatus()).isTerminal())) {
            emitter.complete();
            return emitter;
        }

        CopyOnWriteArrayList<SseEmitter> list = registry.computeIfAbsent(ticketId, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);

        Runnable cleanup = () -> removeEmitter(ticketId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());
        return emitter;
    }

    public List<OpsTicketEvent> replayEventsAfter(Long ticketId, long lastEventId) {
        return eventMapper.selectAfterEventId(ticketId, Math.max(0L, lastEventId));
    }

    public int activeSubscriberCount(Long ticketId) {
        CopyOnWriteArrayList<SseEmitter> list = registry.get(ticketId);
        return list == null ? 0 : list.size();
    }

    @Scheduled(fixedRate = 15000)
    public void sendKeepAliveHeartbeat() {
        for (Map.Entry<Long, CopyOnWriteArrayList<SseEmitter>> entry : registry.entrySet()) {
            Long ticketId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                try {
                    emitter.send(SseEmitter.event().comment("keep-alive"));
                } catch (IOException ex) {
                    removeEmitter(ticketId, emitter);
                }
            }
        }
    }

    private void broadcast(Long ticketId, Long eventId, String eventName, String payloadJson) {
        CopyOnWriteArrayList<SseEmitter> emitters = registry.get(ticketId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .id(String.valueOf(eventId))
                        .name(eventName)
                        .data(payloadJson));
            } catch (IOException ex) {
                log.debug("SSE 推送失败，移除已断开订阅: ticketId={}, eventId={}", ticketId, eventId);
                removeEmitter(ticketId, emitter);
            }
        }
    }

    private void removeEmitter(Long ticketId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = registry.get(ticketId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                registry.remove(ticketId, list);
            }
        }
    }

    private String toJson(Object payload) {
        if (payload == null) {
            return "{}";
        }
        if (payload instanceof String s) {
            String trimmed = s.trim();
            if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                    || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
                return trimmed;
            }
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            return "{\"raw\":\"" + payload.toString().replace("\"", "'") + "\"}";
        }
    }
}
