package com.opspilot.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsSignal;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.mapper.OpsSignalMapper;
import com.opspilot.sse.SseTicketEventPublisher;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EvidenceControllerTest {

    @Test
    void bundlesVerdictAndEventsWithoutAlertPayload() {
        TicketQueryCacheService cache = mock(TicketQueryCacheService.class);
        SseTicketEventPublisher sse = mock(SseTicketEventPublisher.class);
        OpsTicket t = new OpsTicket();
        t.setId(1L); t.setTicketNo("T-1"); t.setStatus("RESOLVED");
        t.setRcaVerdictJson("{\"level\":\"CODE_LINE\"}");
        t.setAlertPayload("secret");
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

        var bundle = new EvidenceController(cache, sse, signals, new ObjectMapper())
                .evidence("T-1").data();

        assertEquals("CODE_LINE", bundle.rcaVerdict().get("level").asText());
        assertEquals("EV-1", bundle.events().get(0).payload().get("ev").asText());
        assertEquals(1, bundle.signals().size());
        assertEquals("db timeout", bundle.signals().get(0).message());
        assertEquals("abc", bundle.signals().get(0).attributes().get("traceId").asText());
    }
}
