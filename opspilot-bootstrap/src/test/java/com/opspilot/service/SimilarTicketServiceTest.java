package com.opspilot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.alert.service.SimilarTicketService;
import com.opspilot.alert.service.SimilarTicketService.SimilarTicketView;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SimilarTicketServiceTest {

    private static OpsTicket ticket(
            long id,
            String ticketNo,
            String serviceName,
            String fingerprint,
            Long projectId,
            String faultDomain,
            String severity,
            String status,
            String rcaSummary,
            LocalDateTime updateTime) {
        OpsTicket t = new OpsTicket();
        t.setId(id);
        t.setTicketNo(ticketNo);
        t.setServiceName(serviceName);
        t.setAlertFingerprint(fingerprint);
        t.setTargetProjectId(projectId);
        t.setFaultDomain(faultDomain);
        t.setSeverity(severity);
        t.setStatus(status);
        t.setAlertPayload("{\"secret\":\"never-leak\"}");
        t.setEvidenceSnapshot("[{\"raw\":\"never-leak\"}]");
        t.setRcaSummary(rcaSummary);
        t.setCreateTime(updateTime.minusMinutes(5));
        t.setUpdateTime(updateTime);
        return t;
    }

    @Test
    void ranksSameFingerprintFirstAndBreaksTiesByUpdateTimeDesc() {
        LocalDateTime base = LocalDateTime.of(2026, 12, 26, 1, 0, 0);
        OpsTicket target = ticket(1L, "OPS-TARGET", "order-svc", "fp-same", 37L, "DB", "P0",
                "INVESTIGATING", "current", base);

        OpsTicket sameFpOlder = ticket(2L, "OPS-FP-OLD", "other-svc", "fp-same", null, "APP", "P2",
                "RESOLVED", "same fp only older", base.minusHours(3));
        OpsTicket sameFpNewer = ticket(3L, "OPS-FP-NEW", "other-svc", "fp-same", null, "APP", "P2",
                "FAILED", "same fp only newer", base.minusHours(1));
        OpsTicket allOtherDims = ticket(4L, "OPS-OTHER-DIMS", "order-svc", "fp-diff", 37L, "DB", "P0",
                "RESOLVED", "svc+proj+domain+sev", base.minusMinutes(10));
        OpsTicket sameFpAndSvc = ticket(5L, "OPS-FP-SVC", "order-svc", "fp-same", null, "APP", "P2",
                "RESOLVED", "fp + svc", base.minusDays(2));

        List<SimilarTicketView> result = SimilarTicketService.rankSimilarTickets(
                target,
                List.of(sameFpOlder, allOtherDims, sameFpNewer, sameFpAndSvc),
                5);

        assertEquals(4, result.size());
        // fp(50) + svc(20) = 70 ranks first
        assertEquals("OPS-FP-SVC", result.get(0).ticketNo());
        assertEquals(70, result.get(0).score());
        assertEquals(List.of("同一种故障", "同一个服务"), result.get(0).matchReasons());

        // Ties at score=50 ordered by updateTime DESC: allOtherDims (-10m) > sameFpNewer (-1h) > sameFpOlder (-3h)
        assertEquals("OPS-OTHER-DIMS", result.get(1).ticketNo());
        assertEquals(50, result.get(1).score());
        assertEquals(List.of("同一个服务", "同一个项目", "同一类问题", "同等级"), result.get(1).matchReasons());
        assertEquals("OPS-FP-NEW", result.get(2).ticketNo());
        assertEquals(50, result.get(2).score());
        assertEquals(List.of("同一种故障"), result.get(2).matchReasons());
        assertEquals("OPS-FP-OLD", result.get(3).ticketNo());
        assertEquals(50, result.get(3).score());
    }

    @Test
    void returnsEmptyWhenNoMatchAndDoesNotMatchNullProjectId() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 26, 1, 0, 0);
        OpsTicket target = ticket(1L, "OPS-T", "svc-a", "fp-a", null, "DB", "P0",
                "RESOLVED", "target", now);
        OpsTicket unrelated = ticket(2L, "OPS-U", "svc-b", "fp-b", null, "MQ", "P2",
                "RESOLVED", "unrelated", now.minusMinutes(1));

        List<SimilarTicketView> result = SimilarTicketService.rankSimilarTickets(target, List.of(unrelated), 5);
        assertTrue(result.isEmpty());
    }

    @Test
    void excludesSelfAndNonTerminalStatusesWhileKeepingAllTerminalStatuses() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 26, 1, 0, 0);
        OpsTicket target = ticket(10L, "OPS-SELF", "svc-a", "fp-a", 1L, "DB", "P0",
                "RESOLVED", "self", now);

        List<OpsTicket> candidates = List.of(
                ticket(10L, "OPS-SELF-BY-ID", "svc-a", "fp-a", 1L, "DB", "P0", "RESOLVED", "dup id", now),
                ticket(11L, "OPS-SELF", "svc-a", "fp-a", 1L, "DB", "P0", "RESOLVED", "dup no", now),
                ticket(12L, "OPS-PENDING", "svc-a", "fp-a", 1L, "DB", "P0", "PENDING", "skip", now),
                ticket(13L, "OPS-INV", "svc-a", "fp-a", 1L, "DB", "P0", "INVESTIGATING", "skip", now),
                ticket(14L, "OPS-APPR", "svc-a", "fp-a", 1L, "DB", "P0", "PENDING_APPROVAL", "skip", now),
                ticket(15L, "OPS-EXEC", "svc-a", "fp-a", 1L, "DB", "P0", "EXECUTING", "skip", now),
                ticket(16L, "OPS-VER", "svc-a", "fp-a", 1L, "DB", "P0", "VERIFYING", "skip", now),
                ticket(17L, "OPS-BAD", "svc-a", "fp-a", 1L, "DB", "P0", "UNKNOWN_STATUS", "skip", now),
                ticket(21L, "OPS-OK-1", "svc-a", "fp-a", 1L, "DB", "P0", "RESOLVED", "ok", now.minusMinutes(1)),
                ticket(22L, "OPS-OK-2", "svc-a", "fp-a", 1L, "DB", "P0", "DEGRADED_DONE", "ok", now.minusMinutes(2)),
                ticket(23L, "OPS-OK-3", "svc-a", "fp-a", 1L, "DB", "P0", "REJECTED", "ok", now.minusMinutes(3)),
                ticket(24L, "OPS-OK-4", "svc-a", "fp-a", 1L, "DB", "P0", "TIMEOUT_CLOSED", "ok", now.minusMinutes(4)),
                ticket(25L, "OPS-OK-5", "svc-a", "fp-a", 1L, "DB", "P0", "FAILED", "ok", now.minusMinutes(5)),
                ticket(26L, "OPS-OK-6", "svc-a", "fp-a", 1L, "DB", "P0", "EXEC_FAILED", "ok", now.minusMinutes(6)),
                ticket(27L, "OPS-OK-7", "svc-a", "fp-a", 1L, "DB", "P0", "MANUAL_REQUIRED", "ok", now.minusMinutes(7))
        );

        List<SimilarTicketView> result = SimilarTicketService.rankSimilarTickets(target, candidates, 10);
        assertEquals(7, result.size());
        assertEquals(
                List.of("OPS-OK-1", "OPS-OK-2", "OPS-OK-3", "OPS-OK-4", "OPS-OK-5", "OPS-OK-6", "OPS-OK-7"),
                result.stream().map(SimilarTicketView::ticketNo).toList());
    }

    @Test
    void clampsLimitAndTruncatesSummaryAndExposesOnlyAllowedFields() throws Exception {
        LocalDateTime now = LocalDateTime.of(2026, 12, 26, 1, 0, 0);
        OpsTicket target = ticket(1L, "OPS-T", "svc-a", "fp-a", 1L, "DB", "P0", "RESOLVED", "t", now);
        String longSummary = "因".repeat(260);

        List<OpsTicket> candidates = IntStream.rangeClosed(2, 15)
                .mapToObj(i -> ticket(i, "OPS-" + i, "svc-a", "fp-a", 1L, "DB", "P0",
                        "RESOLVED", longSummary, now.minusMinutes(i)))
                .toList();

        assertEquals(1, SimilarTicketService.rankSimilarTickets(target, candidates, -5).size());
        assertEquals(1, SimilarTicketService.rankSimilarTickets(target, candidates, 0).size());
        assertEquals(5, SimilarTicketService.rankSimilarTickets(target, candidates, 5).size());
        List<SimilarTicketView> maxResult = SimilarTicketService.rankSimilarTickets(target, candidates, 99);
        assertEquals(10, maxResult.size());

        String truncated = maxResult.get(0).rcaSummary();
        assertNotNull(truncated);
        assertEquals(200, truncated.length());
        assertTrue(truncated.endsWith("…"));

        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        JsonNode json = mapper.readTree(mapper.writeValueAsString(maxResult.get(0)));
        Set<String> fieldNames = new java.util.HashSet<>();
        json.fieldNames().forEachRemaining(fieldNames::add);
        assertEquals(
                Set.of("ticketNo", "serviceName", "faultDomain", "severity", "status",
                        "score", "matchReasons", "rcaSummary", "createTime", "updateTime"),
                fieldNames);
        assertFalse(json.has("alertPayload"));
        assertFalse(json.has("evidenceSnapshot"));
        assertFalse(json.has("alertFingerprint"));
        assertFalse(json.has("activeFingerprint"));
        assertFalse(json.has("rcaVerdictJson"));
    }

    @Test
    void findSimilarDelegatesToMapperWithTerminalStatusesAndSkipsQueryWhenNoDimensions() {
        OpsTicketMapper mapper = mock(OpsTicketMapper.class);
        TicketQueryCacheService cache = mock(TicketQueryCacheService.class);
        SimilarTicketService service = new SimilarTicketService(mapper, cache);

        OpsTicket blank = new OpsTicket();
        blank.setId(1L);
        blank.setTicketNo("OPS-BLANK");
        when(cache.getByTicketNoSafe("OPS-BLANK")).thenReturn(blank);
        assertTrue(service.findSimilar("OPS-BLANK", 5).isEmpty());
        verify(mapper, never()).selectSimilarCandidates(any(), any(), any(), any(), any(), any(), any(), anyInt(), anyBoolean());

        LocalDateTime now = LocalDateTime.of(2026, 12, 26, 2, 0, 0);
        OpsTicket target = ticket(1L, "OPS-1", "svc-a", "fp-1", 37L, "APP", "P0", "RESOLVED", "ok", now);
        OpsTicket hit = ticket(2L, "OPS-2", "svc-a", "fp-1", 37L, "APP", "P0", "RESOLVED", "prev", now.minusHours(1));
        when(cache.getByTicketNoSafe("OPS-1")).thenReturn(target);
        when(mapper.selectSimilarCandidates(
                eq("OPS-1"),
                argThat(list -> list.contains("RESOLVED") && list.contains("FAILED") && list.contains("EXEC_FAILED")
                        && !list.contains("PENDING") && !list.contains("INVESTIGATING")),
                eq("fp-1"), eq("svc-a"), eq(37L), eq("APP"), eq("P0"), anyInt(), eq(false)))
                .thenReturn(List.of(hit));

        List<SimilarTicketView> res = service.findSimilar("OPS-1", 50);
        assertEquals(1, res.size());
        assertEquals(100, res.get(0).score());
        assertEquals("OPS-2", res.get(0).ticketNo());
    }
}
