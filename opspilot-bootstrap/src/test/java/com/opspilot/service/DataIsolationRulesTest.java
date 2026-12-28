package com.opspilot.service;

import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsSignalMapper;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.alert.service.DataIsolationRules;
import com.opspilot.alert.service.DataIsolationRules.TicketDataScope;
import com.opspilot.alert.service.SimilarTicketService;
import com.opspilot.alert.service.SimilarTicketService.SimilarTicketView;
import com.opspilot.alert.service.TicketStateMachineService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DataIsolationRulesTest {

    @Test
    void identifiesDemoTicketsAndSignalsWithoutFalsePositives() {
        assertTrue(DataIsolationRules.isDemoTicketFields("OPS-DEMO-001", "custom-fp"));
        assertTrue(DataIsolationRules.isDemoTicketFields("ops-demo-999", "x"));
        assertTrue(DataIsolationRules.isDemoTicketFields("OPS-20261228-AAA111", "demo-fp-hikari-001"));
        assertFalse(DataIsolationRules.isDemoTicketFields("OPS-20261228-AAA111", "manual:cloud-full-matrix:abc"));
        assertFalse(DataIsolationRules.isDemoTicketFields("OPS-20261228-AAA111", "patrol:demo-service:abc"));

        assertTrue(DataIsolationRules.isDemoSignalFields("demo-sig-fp-1", null));
        assertTrue(DataIsolationRules.isDemoSignalFields("demo-fp-123", null));
        assertTrue(DataIsolationRules.isDemoSignalFields("real-fp-123", "OPS-DEMO-001"));
        assertFalse(DataIsolationRules.isDemoSignalFields("real-fp-123", "OPS-20261228-AAA111"));
        assertFalse(DataIsolationRules.isDemoSignalFields(null, null));
    }

    @Test
    void parsesScopesWithSafeDefault() {
        assertEquals(TicketDataScope.PROJECTS, TicketDataScope.parseOrDefault("projects", TicketDataScope.REAL));
        assertEquals(TicketDataScope.PROJECTS, TicketDataScope.parseOrDefault("connected", TicketDataScope.REAL));
        assertEquals(TicketDataScope.REAL, TicketDataScope.parseOrDefault("live", TicketDataScope.PROJECTS));
        assertEquals(TicketDataScope.DEMO, TicketDataScope.parseOrDefault("demo", TicketDataScope.REAL));
        assertEquals(TicketDataScope.ALL, TicketDataScope.parseOrDefault("ALL", TicketDataScope.REAL));
        assertEquals(TicketDataScope.REAL, TicketDataScope.parseOrDefault(null, TicketDataScope.REAL));
        assertEquals(TicketDataScope.PROJECTS, TicketDataScope.parseOrDefault("unknown-value", TicketDataScope.PROJECTS));
    }

    @Test
    void excludesDemoCandidatesWhenFindingSimilarForRealTicket() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 28, 12, 0, 0);

        OpsTicket realTarget = new OpsTicket();
        realTarget.setId(1L);
        realTarget.setTicketNo("OPS-20261228-REAL1");
        realTarget.setServiceName("demo-order-service");
        realTarget.setAlertFingerprint("real-fp-db");
        realTarget.setTargetProjectId(37L);
        realTarget.setFaultDomain("DB");
        realTarget.setSeverity("P0");
        realTarget.setStatus("RESOLVED");
        realTarget.setCreateTime(now.minusMinutes(5));
        realTarget.setUpdateTime(now);

        OpsTicket demoCandidate = new OpsTicket();
        demoCandidate.setId(2L);
        demoCandidate.setTicketNo("OPS-DEMO-001");
        demoCandidate.setServiceName("demo-order-service");
        demoCandidate.setAlertFingerprint("demo-fp-hikari-001");
        demoCandidate.setFaultDomain("DB");
        demoCandidate.setSeverity("P0");
        demoCandidate.setStatus("RESOLVED");
        demoCandidate.setCreateTime(now.minusMinutes(10));
        demoCandidate.setUpdateTime(now.minusMinutes(1));

        OpsTicket realCandidate = new OpsTicket();
        realCandidate.setId(3L);
        realCandidate.setTicketNo("OPS-20261228-REAL2");
        realCandidate.setServiceName("demo-order-service");
        realCandidate.setAlertFingerprint("real-fp-db");
        realCandidate.setTargetProjectId(37L);
        realCandidate.setFaultDomain("DB");
        realCandidate.setSeverity("P0");
        realCandidate.setStatus("RESOLVED");
        realCandidate.setCreateTime(now.minusMinutes(20));
        realCandidate.setUpdateTime(now.minusMinutes(2));

        List<SimilarTicketView> res = SimilarTicketService.rankSimilarTickets(
                realTarget, List.of(demoCandidate, realCandidate), 5);
        assertEquals(1, res.size());
        assertEquals("OPS-20261228-REAL2", res.get(0).ticketNo());
    }

    @Test
    void ticketAndSignalServicesEnforceIsolationDefaults() {
        OpsTicketMapper ticketMapper = mock(OpsTicketMapper.class);
        when(ticketMapper.selectTicketsByScope(any(), any(), any(), anyString(), anyInt())).thenReturn(List.of());
        TicketStateMachineService ticketService = new TicketStateMachineService(ticketMapper, null, null, null);

        ticketService.listTickets("PENDING", "DB", "P0", 30);
        verify(ticketMapper).selectTicketsByScope("PENDING", "DB", "P0", "REAL", 30);

        ticketService.listTickets(" ", null, "", 250, TicketDataScope.PROJECTS);
        verify(ticketMapper).selectTicketsByScope(null, null, null, "PROJECTS", 100);

        OpsSignalMapper signalMapper = mock(OpsSignalMapper.class);
        when(signalMapper.selectRecentFiltered(any(), anyBoolean(), anyBoolean(), anyInt())).thenReturn(List.of());
        SignalIngestService signalService = new SignalIngestService(signalMapper, ticketMapper, new ObjectMapper());

        signalService.recent("cloud-full-matrix", false, 50);
        verify(signalMapper).selectRecentFiltered("cloud-full-matrix", false, false, 50);

        signalService.recent("  ", true, true, 500);
        verify(signalMapper).selectRecentFiltered(null, true, true, 200);
    }
}
