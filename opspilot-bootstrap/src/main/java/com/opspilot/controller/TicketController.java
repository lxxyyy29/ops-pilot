package com.opspilot.controller;

import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.cache.TicketQueryCacheService.CacheStats;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.service.DataIsolationRules.TicketDataScope;
import com.opspilot.alert.service.SimilarTicketService;
import com.opspilot.alert.service.SimilarTicketService.SimilarTicketView;
import com.opspilot.alert.service.TicketGroupingService;
import com.opspilot.alert.service.TicketGroupingService.TicketGroupingView;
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
 * 工单查询与 SSE 实时排障流接口（读路径走 Redisson 布隆 + 空值缓存 + RLock 防穿透；流式接口支持 Last-Event-ID 回放）
 */
@RestController
@RequestMapping("/api/tickets")
public class TicketController {

    private final TicketStateMachineService ticketService;
    private final TicketQueryCacheService ticketQueryCacheService;
    private final SimilarTicketService similarTicketService;
    private final TicketGroupingService ticketGroupingService;
    private final SseTicketEventPublisher ssePublisher;

    public TicketController(
            TicketStateMachineService ticketService,
            TicketQueryCacheService ticketQueryCacheService,
            SimilarTicketService similarTicketService,
            TicketGroupingService ticketGroupingService,
            SseTicketEventPublisher ssePublisher) {
        this.ticketService = ticketService;
        this.ticketQueryCacheService = ticketQueryCacheService;
        this.similarTicketService = similarTicketService;
        this.ticketGroupingService = ticketGroupingService;
        this.ssePublisher = ssePublisher;
    }

    @GetMapping
    public Result<List<OpsTicket>> listTickets(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String faultDomain,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false, defaultValue = "real") String scope,
            @RequestParam(defaultValue = "20") int limit) {
        TicketDataScope parsedScope = TicketDataScope.parseOrDefault(scope, TicketDataScope.REAL);
        return Result.ok(ticketService.listTickets(status, faultDomain, severity, limit, parsedScope));
    }

    @GetMapping("/cache/stats")
    public Result<CacheStats> cacheStats() {
        return Result.ok(ticketQueryCacheService.getStats());
    }

    @GetMapping("/{ticketNo}")
    public Result<OpsTicket> getTicket(@PathVariable String ticketNo) {
        return Result.ok(ticketQueryCacheService.getByTicketNoSafe(ticketNo));
    }

    @GetMapping("/{ticketNo}/similar")
    public Result<List<SimilarTicketView>> similarTickets(
            @PathVariable String ticketNo,
            @RequestParam(defaultValue = "5") int limit) {
        return Result.ok(similarTicketService.findSimilar(ticketNo, limit));
    }

    @GetMapping("/{ticketNo}/grouping")
    public Result<TicketGroupingView> ticketGrouping(@PathVariable String ticketNo) {
        return Result.ok(ticketGroupingService.getGrouping(ticketNo));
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
