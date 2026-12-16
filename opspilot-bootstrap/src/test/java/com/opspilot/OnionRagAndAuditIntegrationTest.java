package com.opspilot;

import com.opspilot.agent.llm.LlmClient;
import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.agent.llm.LlmClient.ToolCallRequest;
import com.opspilot.agent.orchestrator.InvestigationOrchestrator;
import com.opspilot.alert.entity.OpsAuditLog;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.service.AuditLogService;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.rag.ingest.SopIngestService;
import com.opspilot.rag.ingest.SopIngestService.IngestResult;
import com.opspilot.simulator.FaultSimulator;
import com.opspilot.sse.SseTicketEventPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3 第一关真库集成验收（真 MySQL 8.0 + 真 PG 16 pgvector RAG + 真 DB 靶场 + 双切面洋葱 + ops_audit_log 落盘）：
 * 1. 先向 PostgreSQL 入库真实 DB 慢 SQL 应急 SOP
 * 2. 排障编排自动检索 RAG 并向前端发射 rag_hit 事件，将历史 SOP 注入 Prompt
 * 3. LLM 故意伪造 [EV-99] 被切面 A 证据防线打回后，引用真实 [EV-1] 闭环
 * 4. 校验 ops_audit_log 真实写入 RAG / LLM(含 guardRejected) / TOOL 全链路轨迹
 */
@SpringBootTest(properties = "opspilot.mq.consumers.enabled=false")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OnionRagAndAuditIntegrationTest {

    @Autowired
    private SopIngestService sopIngestService;

    @Autowired
    private TicketStateMachineService ticketService;

    @Autowired
    private InvestigationOrchestrator orchestrator;

    @Autowired
    private AuditLogService auditLogService;

    @Autowired
    private SseTicketEventPublisher ssePublisher;

    @Autowired
    private FaultSimulator faultSimulator;

    @Autowired
    @Qualifier("opspilotJdbcTemplate")
    private JdbcTemplate opspilotJdbcTemplate;

    @MockBean
    private LlmClient llmClient;

    private final List<Long> createdTicketIds = new ArrayList<>();
    private final List<Long> createdDocIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        faultSimulator.recoverDbFault();
        for (Long ticketId : createdTicketIds) {
            opspilotJdbcTemplate.update("DELETE FROM ops_audit_log WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket_event WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket WHERE id = ?", ticketId);
        }
        createdTicketIds.clear();
        for (Long docId : createdDocIds) {
            sopIngestService.deleteDocById(docId);
        }
        createdDocIds.clear();
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldInjectPgRagSopGuardForgedEvidenceAndPersistAuditLogs() throws Exception {
        String runTag = UUID.randomUUID().toString().substring(0, 8);
        String sopTitle = "Phase3-HikariCP连接池耗尽SOP-" + runTag;
        String sopMd = """
                # HikariCP 数据库连接池耗尽排查 SOP
                ## 排查步骤
                优先通过 getHikariPoolMetrics 和 queryActiveSlowSql 检查是否存在 opspilot-sim-slow-sql 慢查询占满连接。
                """ + "\n<!-- tag:" + runTag + " -->";

        IngestResult ingest = sopIngestService.ingestMarkdown(sopTitle, FaultDomain.DB, sopMd);
        createdDocIds.add(ingest.docId());

        faultSimulator.triggerDbPoolExhaustion(20);
        Thread.sleep(1000);

        String fp = "p3-onion-rag-" + runTag;
        OpsTicket created = ticketService.createOrConvergeTicket(
                "order-service",
                fp,
                FaultDomain.DB,
                Severity.P0,
                "{\"alertName\":\"HikariCP连接池耗尽\",\"summary\":\"order-service 数据库连接池耗尽并伴随慢SQL\"}"
        ).ticket();
        createdTicketIds.add(created.getId());

        when(llmClient.chat(anyList(), anyList()))
                // 第 1 轮：调用只读探针拿 EV-1
                .thenReturn(new LlmResponse(
                        "按 SOP 先采集连接池指标。",
                        List.of(new ToolCallRequest("tc_1", "getHikariPoolMetrics", "{}")),
                        260, 45, 50
                ))
                // 第 2 轮：故意伪造 [EV-99]，将被切面 A 第 4 层拦截打回
                .thenReturn(new LlmResponse(
                        "根据 [EV-99]，我怀疑是磁盘满了。",
                        List.of(),
                        300, 40, 40
                ))
                // 第 3 轮：老实引用真实 [EV-1] 输出最终根因报告
                .thenReturn(new LlmResponse(
                        "【核心根因】依据真实取证 [EV-1]，opspilot-sim-target-pool 连接池已打满。",
                        List.of(),
                        380, 65, 55
                ));

        OpsTicket finalTicket = orchestrator.investigateSync(created.getId());

        assertThat(finalTicket.getStatus()).isEqualTo("RESOLVED");
        assertThat(finalTicket.getActiveFingerprint()).isNull();
        assertThat(finalTicket.getRcaSummary()).contains("[EV-1]").doesNotContain("[EV-99]");

        // 校验 PG RAG SOP 已注入给 LLM 的 Prompt
        ArgumentCaptor<List<Map<String, Object>>> messagesCaptor = ArgumentCaptor.forClass(List.class);
        verify(llmClient, atLeast(3)).chat(messagesCaptor.capture(), anyList());
        String firstUserPrompt = String.valueOf(messagesCaptor.getAllValues().get(0).get(1).get("content"));
        assertThat(firstUserPrompt).contains("历史 SOP 参考").contains(sopTitle);

        // 校验 SSE 事件流包含 rag_hit + tool_call + tool_result + rca_report + done
        List<OpsTicketEvent> events = ssePublisher.replayEventsAfter(created.getId(), 0L);
        assertThat(events).extracting(OpsTicketEvent::getEventType)
                .contains("state_change", "rag_hit", "tool_call", "tool_result", "rca_report", "done");

        // 校验 ops_audit_log 真实落盘 RAG / LLM / TOOL，且记录了证据防线打回事件
        List<OpsAuditLog> auditLogs = auditLogService.listByTicketId(created.getId());
        assertThat(auditLogs).extracting(OpsAuditLog::getStepType)
                .contains("RAG", "LLM", "TOOL");
        assertThat(auditLogs).anySatisfy(a -> {
            assertThat(a.getStepType()).isEqualTo("LLM");
            assertThat(a.getDetailJson()).contains("rejectedByGuard").contains("EV-99");
        });
    }
}
