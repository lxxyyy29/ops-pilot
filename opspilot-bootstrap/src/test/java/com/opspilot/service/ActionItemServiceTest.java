package com.opspilot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsActionItem;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsActionItemMapper;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.service.ActionItemService.ActionItemView;
import com.opspilot.service.ActionItemService.FromPostmortemResult;
import com.opspilot.service.ActionItemService.PatchActionItemCommand;
import com.opspilot.service.PostmortemService.PostmortemReport;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ActionItemServiceTest {

    private static OpsTicket ticket(String ticketNo) {
        OpsTicket t = new OpsTicket();
        t.setId(9L);
        t.setTicketNo(ticketNo);
        t.setAlertPayload("{\"secret\":\"never-leak\"}");
        t.setAlertFingerprint("secret-fp");
        return t;
    }

    private static PostmortemReport reportWithItems(String ticketNo, List<String> items) {
        return new PostmortemReport(
                ticketNo, "order-svc", "P0", "RESOLVED", "AI", 5L, 2,
                true, List.of("EV-1"), List.of(), List.of(), List.of(),
                items, 0, 0, 0, "2026-12-28 11:00:00", "# md"
        );
    }

    @Test
    void statusTransitionsWriteAndClearDoneAtAndPreserveUnspecifiedFields() {
        LocalDateTime t0 = LocalDateTime.of(2026, 12, 28, 10, 0, 0);
        LocalDateTime t1 = t0.plusMinutes(10);
        LocalDateTime t2 = t0.plusMinutes(20);
        LocalDateTime t3 = t0.plusMinutes(30);

        OpsActionItem item = new OpsActionItem();
        item.setId(1L);
        item.setTicketNo("OPS-1");
        item.setTitle("补充数据库慢查询索引");
        item.setOwner("张三");
        item.setDueDate(LocalDate.of(2026, 12, 31));
        item.setStatus("OPEN");
        item.setSource("MANUAL");
        item.setCreatedAt(t0);
        item.setUpdatedAt(t0);

        ActionItemService.applyPatch(item, new PatchActionItemCommand("DONE", false, null, false, null), t1);
        assertEquals("DONE", item.getStatus());
        assertEquals(t1, item.getDoneAt());
        assertEquals("张三", item.getOwner());
        assertEquals(LocalDate.of(2026, 12, 31), item.getDueDate());
        assertEquals(t1, item.getUpdatedAt());

        ActionItemService.applyPatch(item, new PatchActionItemCommand("done", true, "  ", true, null), t2);
        assertEquals("DONE", item.getStatus());
        assertEquals(t1, item.getDoneAt());
        assertNull(item.getOwner());
        assertNull(item.getDueDate());
        assertEquals(t2, item.getUpdatedAt());

        ActionItemService.applyPatch(item, new PatchActionItemCommand("OPEN", false, null, false, null), t3);
        assertEquals("OPEN", item.getStatus());
        assertNull(item.getDoneAt());
        assertEquals(t3, item.getUpdatedAt());

        BizException bad = assertThrows(BizException.class, () ->
                ActionItemService.applyPatch(item, new PatchActionItemCommand("CLOSED", false, null, false, null), t3));
        assertEquals(ErrorCode.INVALID_ALERT_PAYLOAD, bad.getErrorCode());
    }

    @Test
    void validatesTitleAndOwnerConstraints() {
        assertThrows(BizException.class, () -> ActionItemService.validateAndNormalizeTitle(null));
        assertThrows(BizException.class, () -> ActionItemService.validateAndNormalizeTitle("   \n\t  "));
        assertThrows(BizException.class, () -> ActionItemService.validateAndNormalizeTitle("a".repeat(201)));
        assertEquals("修正 连接池上限", ActionItemService.validateAndNormalizeTitle("  修正\n连接池上限  "));
        assertEquals(200, ActionItemService.validateAndNormalizeTitle("x".repeat(200)).length());

        assertNull(ActionItemService.validateAndNormalizeOwner("  "));
        assertThrows(BizException.class, () -> ActionItemService.validateAndNormalizeOwner("o".repeat(65)));
        assertEquals("李四", ActionItemService.validateAndNormalizeOwner(" 李四 "));

        String truncated = ActionItemService.normalizePostmortemTitle("长".repeat(220));
        assertNotNull(truncated);
        assertEquals(200, truncated.codePointCount(0, truncated.length()));
        assertTrue(truncated.endsWith("…"));
    }

    @Test
    void importFromPostmortemDeduplicatesExistingAndInReportItems() {
        OpsActionItemMapper mapper = mock(OpsActionItemMapper.class);
        TicketQueryCacheService cache = mock(TicketQueryCacheService.class);
        PostmortemService postmortem = mock(PostmortemService.class);
        ActionItemService service = new ActionItemService(mapper, cache, postmortem);

        when(cache.getByTicketNoSafe("OPS-PM-1")).thenReturn(ticket("OPS-PM-1"));
        List<OpsActionItem> store = new ArrayList<>();
        OpsActionItem preExisting = new OpsActionItem();
        preExisting.setId(10L);
        preExisting.setTicketNo("OPS-PM-1");
        preExisting.setTitle("已存在的事项");
        preExisting.setStatus("OPEN");
        preExisting.setSource("MANUAL");
        store.add(preExisting);

        when(mapper.selectByTicketNo("OPS-PM-1")).thenAnswer(inv -> List.copyOf(store));
        when(postmortem.generate("OPS-PM-1")).thenReturn(reportWithItems("OPS-PM-1", List.of(
                "已存在的事项",
                "新增事项一",
                "新增事项一",
                "  ",
                "新增事项二"
        )));
        when(mapper.insert(any(OpsActionItem.class))).thenAnswer(inv -> {
            OpsActionItem e = inv.getArgument(0);
            if ("新增事项二".equals(e.getTitle())) {
                throw new DuplicateKeyException("race");
            }
            e.setId(11L);
            store.add(e);
            return 1;
        });

        FromPostmortemResult res = service.importFromPostmortem("OPS-PM-1");
        assertEquals(1, res.createdCount());
        assertEquals(4, res.skippedCount());
        assertEquals(2, res.items().size());
        assertEquals("POSTMORTEM", res.items().get(1).source());
        assertEquals("OPEN", res.items().get(1).status());
        assertNull(res.items().get(1).doneAt());
    }

    @Test
    void handlesMissingTicketAndExposesOnlyWhitelistFields() throws Exception {
        OpsActionItemMapper mapper = mock(OpsActionItemMapper.class);
        TicketQueryCacheService cache = mock(TicketQueryCacheService.class);
        PostmortemService postmortem = mock(PostmortemService.class);
        ActionItemService service = new ActionItemService(mapper, cache, postmortem);

        when(cache.getByTicketNoSafe("OPS-MISS"))
                .thenThrow(new BizException(ErrorCode.TICKET_NOT_FOUND, "工单不存在: ticketNo=OPS-MISS"));

        assertEquals(ErrorCode.TICKET_NOT_FOUND,
                assertThrows(BizException.class, () -> service.listByTicketNo("OPS-MISS")).getErrorCode());
        assertEquals(ErrorCode.TICKET_NOT_FOUND,
                assertThrows(BizException.class, () -> service.createManual("OPS-MISS", "t", null, null)).getErrorCode());
        assertEquals(ErrorCode.TICKET_NOT_FOUND,
                assertThrows(BizException.class, () -> service.importFromPostmortem("OPS-MISS")).getErrorCode());

        when(cache.getByTicketNoSafe("OPS-OK")).thenReturn(ticket("OPS-OK"));
        when(mapper.selectByTicketNoAndTitle("OPS-OK", "补齐监控告警")).thenReturn(null);
        when(mapper.insert(any(OpsActionItem.class))).thenAnswer(inv -> {
            OpsActionItem e = inv.getArgument(0);
            e.setId(99L);
            return 1;
        });

        ActionItemView created = service.createManual("OPS-OK", "补齐监控告警", "王五", LocalDate.of(2026, 12, 31));
        ObjectMapper jsonMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        JsonNode json = jsonMapper.readTree(jsonMapper.writeValueAsString(created));
        Set<String> fieldNames = new HashSet<>();
        json.fieldNames().forEachRemaining(fieldNames::add);

        assertEquals(Set.of(
                "id", "ticketNo", "title", "owner", "dueDate",
                "status", "source", "createdAt", "updatedAt", "doneAt"
        ), fieldNames);
        assertFalse(json.has("alertPayload"));
        assertFalse(json.has("alertFingerprint"));
        assertFalse(json.has("evidenceSnapshot"));
    }
}
