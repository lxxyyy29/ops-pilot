package com.opspilot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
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

    @Test
    void infoSignalNotLinkedAndNotQueried() {
        OpsTicketMapper tickets = mock(OpsTicketMapper.class);
        var saved = service(tickets).persist(List.of(signal("INFO")));
        assertNull(saved.get(0).getTicketId());
        verifyNoInteractions(tickets);
    }
}
