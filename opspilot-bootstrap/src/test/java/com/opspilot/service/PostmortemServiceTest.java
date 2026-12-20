package com.opspilot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsSignal;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketAction;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.controller.EvidenceController;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PostmortemServiceTest {

    private final PostmortemService service = new PostmortemService(null, null, null, null, null, new ObjectMapper());

    @Test
    void scrubsForgedEvidenceRefAndLeaksNoSecrets() {
        OpsTicket t = new OpsTicket();
        t.setTicketNo("OPS-PM-1");
        t.setServiceName("order-svc");
        t.setFaultDomain("DB");
        t.setSeverity("P0");
        t.setStatus("RESOLVED");
        t.setDiagnosisMode("AI");
        t.setAlertCount(5);
        t.setAlertPayload("TOP_SECRET_ALERT_BODY");
        t.setAlertFingerprint("internal-fp-xyz");
        t.setCreateTime(LocalDateTime.of(2026, 12, 20, 10, 0, 0));
        t.setUpdateTime(LocalDateTime.of(2026, 12, 20, 10, 12, 0));
        t.setEvidenceSnapshot("[{\"evidenceId\":\"EV-1\",\"toolName\":\"getHikariPoolMetrics\"}]");
        t.setRcaSummary("慢 SQL 占满连接池 [EV-1]，另有猜测引用 [EV-99]");

        OpsTicketEvent ev = new OpsTicketEvent();
        ev.setEventType("rca_report");
        ev.setAgentName("DB-Investigator");
        ev.setPayloadJson("{\"summary\":\"completed\"}");
        ev.setCreateTime(LocalDateTime.of(2026, 12, 20, 10, 3, 0));

        OpsTicketAction act = new OpsTicketAction();
        act.setToolName("killSlowQuery");
        act.setRiskLevel("CRITICAL");
        act.setApprovalStatus("EXECUTED");
        act.setApprover("im:feishu:ou_alice");
        act.setExecuteResult("killed");

        OpsSignal sig = new OpsSignal();
        sig.setSource("jsonlog");
        sig.setSeverity("ERROR");
        sig.setMessage("timeout");

        var chg = new EvidenceController.ChangeView(
                1L, "git_commit", "abc12345", "v1.2", "alice", "prod", "main",
                "SUCCESS", "tighten timeout", List.of("Order.java"), null, null, null, 4L);

        var report = service.buildReport(t, List.of(ev), List.of(act), List.of(sig), List.of(chg));

        assertFalse(report.evidenceVerified());
        assertEquals(List.of("EV-1"), report.validEvidenceIds());
        assertEquals(List.of("EV-99"), report.blockedInvalidRefs());
        assertEquals(12L, report.durationMinutes());
        assertTrue(report.markdown().contains("[已拦截:无台账引用 EV-99]"));
        assertTrue(report.markdown().contains("abc12345"));
        assertTrue(report.markdown().contains("killSlowQuery"));
        assertFalse(report.markdown().contains("TOP_SECRET_ALERT_BODY"));
        assertFalse(report.markdown().contains("internal-fp-xyz"));
    }

    @Test
    void marksUnsupportedConclusionAsPendingConfirmation() {
        OpsTicket t = new OpsTicket();
        t.setTicketNo("OPS-PM-2");
        t.setServiceName("pay-svc");
        t.setStatus("MANUAL_REQUIRED");
        t.setEvidenceSnapshot("[]");
        t.setRcaSummary("可能是网络抖动");

        var report = service.buildReport(t, List.of(), List.of(), List.of(), List.of());
        assertFalse(report.evidenceVerified());
        assertTrue(report.rootCauseNotes().get(0).contains("待确认"));
        assertTrue(report.actionItems().get(0).contains("补齐缺失"));
    }
}
