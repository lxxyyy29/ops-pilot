package com.opspilot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsSignal;
import com.opspilot.alert.entity.OpsTargetProject;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.mapper.OpsSignalMapper;
import com.opspilot.alert.mapper.OpsTargetProjectMapper;
import com.opspilot.sse.SseTicketEventPublisher;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EvidenceControllerTest {

    @Test
    void bundlesVerdictAndEventsWithoutAlertPayload() {
        TicketQueryCacheService cache = mock(TicketQueryCacheService.class);
        SseTicketEventPublisher sse = mock(SseTicketEventPublisher.class);
        OpsTicket t = new OpsTicket();
        t.setId(1L); t.setTicketNo("T-1"); t.setServiceName("order-svc"); t.setStatus("RESOLVED");
        t.setRcaVerdictJson("{\"level\":\"CODE_LINE\"}");
        t.setAlertPayload("secret");
        LocalDateTime createdAt = LocalDateTime.of(2026, 12, 20, 12, 30, 0);
        t.setCreateTime(createdAt);
        when(cache.getByTicketNoSafe("T-1")).thenReturn(t);
        OpsTicketEvent e = new OpsTicketEvent();
        e.setId(9L); e.setEventType("EVIDENCE"); e.setPayloadJson("{\"ev\":\"EV-1\"}");
        when(sse.replayEventsAfter(1L, 0)).thenReturn(List.of(e));
        OpsSignalMapper signals = mock(OpsSignalMapper.class);
        OpsSignal sig = new OpsSignal();
        sig.setId(5L); sig.setSource("jsonlog"); sig.setSeverity("ERROR");
        sig.setMessage("db timeout"); sig.setAttributesJson("{\"traceId\":\"abc\"}");
        sig.setFingerprint("internal");
        when(signals.selectByTicketId(1L, 100)).thenReturn(List.of(sig));

        OpsSignal chg = new OpsSignal();
        chg.setId(8L); chg.setSource("change"); chg.setServiceName("order-svc"); chg.setSeverity("INFO");
        chg.setMessage("abcdef123456 hotfix coupon null");
        chg.setAttributesJson("{\"kind\":\"git_commit\",\"commitSha\":\"abcdef123456\",\"author\":\"alice\",\"changedFiles\":\"Checkout.java,Order.java\"}");
        chg.setCreateTime(createdAt.minusMinutes(7));
        when(signals.selectRecentChangesByService(eq("order-svc"), any(), any(), eq(20)))
                .thenReturn(List.of(chg));

        var controller = new EvidenceController(cache, sse, signals, new ObjectMapper());
        var bundle = controller.evidence("T-1").data();

        assertEquals("CODE_LINE", bundle.rcaVerdict().get("level").asText());
        assertEquals("EV-1", bundle.events().get(0).payload().get("ev").asText());
        assertEquals(1, bundle.signals().size());
        assertEquals("db timeout", bundle.signals().get(0).message());
        assertEquals("abc", bundle.signals().get(0).attributes().get("traceId").asText());
        assertEquals(1, bundle.recentChanges().size());
        assertEquals("abcdef123456", bundle.recentChanges().get(0).commitSha());
        assertEquals(7L, bundle.recentChanges().get(0).minutesBeforeTicket());
        assertEquals(List.of("Checkout.java", "Order.java"), bundle.recentChanges().get(0).changedFiles());

        var customChanges = controller.ticketChanges("T-1", 60).data();
        assertEquals(1, customChanges.size());
    }

    @Test
    void matchesBackfilledChangeBySignalTimeAndProjectKey() {
        TicketQueryCacheService cache = mock(TicketQueryCacheService.class);
        SseTicketEventPublisher sse = mock(SseTicketEventPublisher.class);
        OpsSignalMapper signals = mock(OpsSignalMapper.class);
        OpsTargetProjectMapper projects = mock(OpsTargetProjectMapper.class);

        OpsTicket t = new OpsTicket();
        t.setId(2L); t.setTicketNo("T-2"); t.setServiceName("云端 Python API");
        t.setTargetProjectId(25L); t.setStatus("DEGRADED_DONE");
        LocalDateTime createdAt = LocalDateTime.of(2026, 12, 21, 17, 6, 37);
        t.setCreateTime(createdAt);
        when(cache.getByTicketNoSafe("T-2")).thenReturn(t);
        when(sse.replayEventsAfter(2L, 0)).thenReturn(List.of());
        when(signals.selectByTicketId(2L, 100)).thenReturn(List.of());

        OpsTargetProject proj = new OpsTargetProject();
        proj.setId(25L); proj.setProjectKey("cloud-py-api");
        when(projects.selectById(25L)).thenReturn(proj);

        // 事后 5 分钟才入库，且 signalTime 为 UTC Z 格式（对应 Asia/Shanghai 17:06:22，故障前 15 秒）
        OpsSignal backfilled = new OpsSignal();
        backfilled.setId(99L); backfilled.setSource("change"); backfilled.setServiceName("cloud-py-api");
        backfilled.setMessage("config_change POST /fault/on");
        backfilled.setSignalTime("2026-12-21T09:06:22Z");
        backfilled.setCreateTime(createdAt.plusMinutes(5));
        backfilled.setAttributesJson("{\"kind\":\"config_change\"}");
        when(signals.selectRecentChangesByService(anyString(), any(), any(), eq(20))).thenReturn(List.of());
        when(signals.selectRecentChangesByServiceLatest(eq("云端 Python API"), eq(50))).thenReturn(List.of());
        when(signals.selectRecentChangesByServiceLatest(eq("cloud-py-api"), eq(50))).thenReturn(List.of(backfilled));

        var controller = new EvidenceController(cache, sse, signals, projects, new ObjectMapper());
        var bundle = controller.evidence("T-2").data();
        assertEquals(1, bundle.recentChanges().size());
        assertEquals(99L, bundle.recentChanges().get(0).id());
        assertEquals(0L, bundle.recentChanges().get(0).minutesBeforeTicket());
    }
}
