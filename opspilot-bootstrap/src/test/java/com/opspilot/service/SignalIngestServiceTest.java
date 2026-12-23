package com.opspilot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsSignal;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsSignalMapper;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.common.spi.UniversalSignal;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SignalIngestServiceTest {

    private SignalIngestService service(OpsTicketMapper tickets) {
        return new SignalIngestService(mock(OpsSignalMapper.class), tickets, new ObjectMapper());
    }

    private UniversalSignal signal(String severity) {
        return new UniversalSignal("jsonlog", "pay", severity, "db timeout 3", null, Map.of());
    }

    private OpsTicket ticket(long id) {
        OpsTicket t = new OpsTicket();
        t.setId(id);
        t.setServiceName("pay");
        return t;
    }

    @Test
    void linksWhenExactlyOneActiveTicket() {
        OpsTicketMapper tickets = mock(OpsTicketMapper.class);
        when(tickets.selectActiveByService("pay", 2)).thenReturn(List.of(ticket(7L)));
        var saved = service(tickets).persist(List.of(signal("ERROR")));
        assertEquals(7L, saved.get(0).getTicketId());
        assertNotNull(saved.get(0).getFingerprint());
    }

    @Test
    void doesNotGuessWhenMultipleActiveTickets() {
        OpsTicketMapper tickets = mock(OpsTicketMapper.class);
        when(tickets.selectActiveByService("pay", 2)).thenReturn(List.of(ticket(7L), ticket(8L)));
        var saved = service(tickets).persist(List.of(signal("FATAL")));
        assertNull(saved.get(0).getTicketId());
    }

    private OpsSignal unlinked(long id, String serviceName) {
        OpsSignal e = new OpsSignal();
        e.setId(id);
        e.setServiceName(serviceName);
        e.setSeverity("ERROR");
        return e;
    }

    @Test
    void backfillLinksOnlyUniqueActiveTicketAndCachesPerService() {
        OpsSignalMapper signals = mock(OpsSignalMapper.class);
        OpsTicketMapper tickets = mock(OpsTicketMapper.class);
        when(signals.selectUnlinkedError(100))
                .thenReturn(List.of(unlinked(1L, "pay"), unlinked(2L, "pay"), unlinked(3L, "order")));
        when(tickets.selectActiveByService("pay", 2)).thenReturn(List.of(ticket(7L)));
        when(tickets.selectActiveByService("order", 2)).thenReturn(List.of(ticket(8L), ticket(9L)));
        when(signals.updateTicketIdIfUnlinked(anyLong(), eq(7L))).thenReturn(1);
        var svc = new SignalIngestService(signals, tickets, new ObjectMapper());
        var r = svc.backfillUnlinked(100);
        assertEquals(3, r.scanned());
        assertEquals(2, r.linked());
        assertEquals(1, r.skipped());
        // 同服务只查一次活跃工单
        verify(tickets, times(1)).selectActiveByService("pay", 2);
        verify(signals, never()).updateTicketIdIfUnlinked(eq(3L), anyLong());
    }

    @Test
    void backfillEmptyAndLimitClamped() {
        OpsSignalMapper signals = mock(OpsSignalMapper.class);
        when(signals.selectUnlinkedError(500)).thenReturn(List.of());
        var svc = new SignalIngestService(signals, mock(OpsTicketMapper.class), new ObjectMapper());
        var r = svc.backfillUnlinked(99999);
        assertEquals(0, r.scanned());
        assertEquals(0, r.linked());
    }

    @Test
    void infoSignalNotLinkedAndNotQueried() {
        OpsTicketMapper tickets = mock(OpsTicketMapper.class);
        var saved = service(tickets).persist(List.of(signal("INFO")));
        assertNull(saved.get(0).getTicketId());
        verifyNoInteractions(tickets);
    }

    @Test
    void linksViaProjectKeyFallbackWhenDisplayNameDiffers() {
        OpsTicketMapper tickets = mock(OpsTicketMapper.class);
        when(tickets.selectActiveByService("cloud-py-api", 2)).thenReturn(List.of());
        when(tickets.selectActiveByProjectKey("cloud-py-api", 2)).thenReturn(List.of(ticket(42L)));
        var sig = new UniversalSignal("health", "cloud-py-api", "ERROR", "health=fault", null, Map.of());
        var saved = service(tickets).persist(List.of(sig));
        assertEquals(42L, saved.get(0).getTicketId());
    }
}
