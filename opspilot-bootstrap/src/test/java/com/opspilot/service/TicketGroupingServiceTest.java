package com.opspilot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.alert.service.TicketGroupingService;
import com.opspilot.alert.service.TicketGroupingService.TicketGroupingView;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TicketGroupingServiceTest {

    private static OpsTicket baseTicket(String ticketNo, Integer alertCount, String status, String activeFp) {
        LocalDateTime created = LocalDateTime.of(2026, 12, 27, 1, 0, 0);
        OpsTicket t = new OpsTicket();
        t.setId(1L);
        t.setTicketNo(ticketNo);
        t.setAlertCount(alertCount);
        t.setStatus(status);
        t.setAlertFingerprint("secret-alert-fp-hash-xyz");
        t.setActiveFingerprint(activeFp);
        t.setAlertPayload("{\"secret\":\"never-leak\"}");
        t.setEvidenceSnapshot("[{\"raw\":\"never-leak\"}]");
        t.setRcaVerdictJson("{\"verdict\":\"never-leak\"}");
        t.setCreateTime(created);
        t.setUpdateTime(created.plusMinutes(5));
        t.setLastFiredAt(created.plusMinutes(8));
        return t;
    }

    private static void assertNoForbiddenTerms(TicketGroupingView view) {
        String combined = view.explanation() + " " + String.join(" ", view.reasons());
        assertFalse(combined.contains("指纹"), "解释文案不应出现指纹术语: " + combined);
        assertFalse(combined.contains("去重"), "解释文案不应出现去重术语: " + combined);
        assertFalse(combined.contains("抑制"), "解释文案不应出现抑制术语: " + combined);
        assertFalse(combined.contains("secret-alert-fp-hash-xyz"), "不应泄露告警特征原文");
    }

    @Test
    void explainsMergedActiveTicketWithActiveMarker() {
        OpsTicket ticket = baseTicket("OPS-MERGED-1", 5, "PENDING_APPROVAL", "secret-active-fp-123");

        TicketGroupingView view = TicketGroupingService.explainGrouping(ticket);

        assertEquals("OPS-MERGED-1", view.ticketNo());
        assertEquals(5, view.alertCount());
        assertEquals(4, view.mergedCount());
        assertEquals(ticket.getCreateTime(), view.firstFiredAt());
        assertEquals(ticket.getLastFiredAt(), view.lastFiredAt());
        assertTrue(view.stillActive());
        assertTrue(view.explanation().contains("5 次"));
        assertTrue(view.explanation().contains("只保留了这一张单"));
        assertTrue(view.reasons().stream().anyMatch(r -> r.contains("合并了 4 次")));
        assertTrue(view.reasons().stream().anyMatch(r -> r.contains("2026-12-27 01:00:00") && r.contains("2026-12-27 01:08:00")));
        assertTrue(view.reasons().stream().anyMatch(r -> r.contains("这张单还没结束，期间同一种故障再来会继续合并进来，不会新建")));
        assertTrue(view.reasons().stream().anyMatch(r -> r.contains("持续合并保护")));
        assertFalse(String.join(" ", view.reasons()).contains("secret-active-fp-123"));
        assertNoForbiddenTerms(view);
    }

    @Test
    void explainsSingleAlertAndTerminalReuseWindow() {
        OpsTicket ticket = baseTicket("OPS-SINGLE-1", 1, "RESOLVED", null);

        TicketGroupingView view = TicketGroupingService.explainGrouping(ticket);

        assertEquals(1, view.alertCount());
        assertEquals(0, view.mergedCount());
        assertFalse(view.stillActive());
        assertTrue(view.explanation().contains("只收到 1 次"));
        assertTrue(view.explanation().contains("没有合并其他告警"));
        assertTrue(view.reasons().stream().anyMatch(r -> r.contains("这张单已结束，一般告警再来会新建一张；项目巡检/手动诊断在结束后 10 分钟内可能合并复用这张")));
        assertNoForbiddenTerms(view);
    }

    @Test
    void handlesAllTerminalStatusesAndActiveStatuses() {
        for (String terminal : new String[]{"RESOLVED", "DEGRADED_DONE", "REJECTED", "TIMEOUT_CLOSED", "FAILED", "EXEC_FAILED", "MANUAL_REQUIRED"}) {
            TicketGroupingView view = TicketGroupingService.explainGrouping(baseTicket("OPS-" + terminal, 2, terminal, null));
            assertFalse(view.stillActive(), terminal + " should be terminal");
        }
        for (String active : new String[]{"PENDING", "INVESTIGATING", "PENDING_APPROVAL", "EXECUTING", "VERIFYING"}) {
            TicketGroupingView view = TicketGroupingService.explainGrouping(baseTicket("OPS-" + active, 2, active, null));
            assertTrue(view.stillActive(), active + " should be active");
            assertTrue(view.reasons().stream().anyMatch(r -> r.contains("这张单还没结束")));
        }
    }

    @Test
    void defaultsNullAlertCountAndFallsBackLastFiredAt() {
        LocalDateTime created = LocalDateTime.of(2026, 12, 27, 2, 0, 0);
        LocalDateTime updated = created.plusMinutes(12);

        OpsTicket fallbackToUpdate = baseTicket("OPS-NULL-1", null, "FAILED", null);
        fallbackToUpdate.setCreateTime(created);
        fallbackToUpdate.setUpdateTime(updated);
        fallbackToUpdate.setLastFiredAt(null);

        TicketGroupingView v1 = TicketGroupingService.explainGrouping(fallbackToUpdate);
        assertEquals(1, v1.alertCount());
        assertEquals(0, v1.mergedCount());
        assertEquals(created, v1.firstFiredAt());
        assertEquals(updated, v1.lastFiredAt());
        assertNoForbiddenTerms(v1);

        OpsTicket fallbackToCreate = baseTicket("OPS-NULL-2", 0, "INVESTIGATING", "  ");
        fallbackToCreate.setCreateTime(created);
        fallbackToCreate.setUpdateTime(null);
        fallbackToCreate.setLastFiredAt(null);

        TicketGroupingView v2 = TicketGroupingService.explainGrouping(fallbackToCreate);
        assertEquals(1, v2.alertCount());
        assertEquals(0, v2.mergedCount());
        assertEquals(created, v2.lastFiredAt());
        assertTrue(v2.stillActive());
        assertFalse(v2.reasons().stream().anyMatch(r -> r.contains("持续合并保护")));
        assertNoForbiddenTerms(v2);
    }

    @Test
    void exposesOnlyWhitelistFieldsWithoutSensitiveData() throws Exception {
        OpsTicket ticket = baseTicket("OPS-WL-1", 12, "PENDING_APPROVAL", "secret-active-fp-xyz");
        TicketGroupingView view = TicketGroupingService.explainGrouping(ticket);

        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        JsonNode json = mapper.readTree(mapper.writeValueAsString(view));
        Set<String> fieldNames = new HashSet<>();
        json.fieldNames().forEachRemaining(fieldNames::add);

        assertEquals(
                Set.of("ticketNo", "alertCount", "mergedCount", "firstFiredAt",
                        "lastFiredAt", "stillActive", "explanation", "reasons"),
                fieldNames);
        assertFalse(json.has("alertPayload"));
        assertFalse(json.has("evidenceSnapshot"));
        assertFalse(json.has("alertFingerprint"));
        assertFalse(json.has("activeFingerprint"));
        assertFalse(json.has("rcaVerdictJson"));
    }

    @Test
    void serviceDelegatesToCacheAndHandlesMissingTicket() {
        OpsTicketMapper mapper = mock(OpsTicketMapper.class);
        TicketQueryCacheService cache = mock(TicketQueryCacheService.class);
        TicketGroupingService service = new TicketGroupingService(mapper, cache);

        OpsTicket ticket = baseTicket("OPS-OK-1", 3, "RESOLVED", null);
        when(cache.getByTicketNoSafe("OPS-OK-1")).thenReturn(ticket);
        TicketGroupingView res = service.getGrouping("OPS-OK-1");
        assertEquals(3, res.alertCount());
        assertEquals(2, res.mergedCount());

        when(cache.getByTicketNoSafe("OPS-MISS"))
                .thenThrow(new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: ticketNo=OPS-MISS"));
        BizException ex = assertThrows(BizException.class, () -> service.getGrouping("OPS-MISS"));
        assertEquals(ErrorCode.TICKET_NOT_FOUND, ex.getErrorCode());

        TicketGroupingService noCacheService = new TicketGroupingService(mapper, null);
        when(mapper.selectByTicketNo("OPS-DB")).thenReturn(baseTicket("OPS-DB", 4, "INVESTIGATING", "fp"));
        assertEquals(3, noCacheService.getGrouping("OPS-DB").mergedCount());
        assertThrows(BizException.class, () -> noCacheService.getGrouping(" "));
    }
}
