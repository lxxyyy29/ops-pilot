package com.opspilot.controller;

import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.common.model.Result;
import com.opspilot.sse.SseTicketEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

/**
 * 工单查询与 SSE 实时排障流接口（支撑 Last-Event-ID 断线回放）
 */
@RestController
@RequestMapping("/api/tickets")
public class TicketController {

    private final TicketStateMachineService ticketService;
    private final SseTicketEventPublisher ssePublisher;

    public TicketController(
            TicketStateMachineService ticketService,
            SseTicketEventPublisher ssePublisher) {
        this.ticketService = ticketService;
        this.ssePublisher = ssePublisher;
    }

    @GetMapping
    public Result<List<OpsTicket>> listTickets(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String faultDomain,
            @RequestParam(required = false) String severity,
            @RequestParam(defaultValue = "20") int limit) {
        return Result.ok(ticketService.listTickets(status, faultDomain, severity, limit));
    }

    @GetMapping("/{ticketNo}")
    public Result<OpsTicket> getTicket(@PathVariable String ticketNo) {
        return Result.ok(ticketService.getByTicketNo(ticketNo));
    }

    @GetMapping("/{id}/events")
    public Result<List<OpsTicketEvent>> listEvents(
            @PathVariable Long id,
            @RequestParam(defaultValue = "0") long afterId) {
        ticketService.getById(id);
        return Result.ok(ssePublisher.replayEventsAfter(id, afterId));
    }

    @GetMapping(value = "/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamTicket(
            @PathVariable Long id,
            @RequestHeader(value = "Last-Event-ID", required = false) Long headerLastEventId,
            @RequestParam(value = "lastEventId", required = false) Long queryLastEventId) {
        ticketService.getById(id);
        Long effectiveLastId = headerLastEventId != null ? headerLastEventId : queryLastEventId;
        return ssePublisher.subscribe(id, effectiveLastId);
    }
}
