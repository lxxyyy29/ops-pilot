package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.llm.LlmClient;
import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.agent.llm.LlmClient.ToolCallRequest;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.simulator.FaultSimulator;
import com.opspilot.sse.SseTicketEventPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 1 确定性纵向切片全链路集成测试（不依赖外网 API Key，真 MySQL + 真故障靶场 + 真探针 + 真 SSE 落盘）：
 * 仅替身 LlmClient 驱动 2 轮 Tool Calling，真实执行后端全部取证、状态机 CAS、事件落盘与终态释放。
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class VerticalSliceIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("${opspilot.security.webhook.secret:dev-only-webhook-secret}")
    private String webhookSecret;

    @Autowired
    private FaultSimulator faultSimulator;

    @Autowired
    private TicketStateMachineService ticketService;

    @Autowired
    private SseTicketEventPublisher ssePublisher;

    @Autowired
    @Qualifier("opspilotJdbcTemplate")
    private JdbcTemplate opspilotJdbcTemplate;

    @MockBean
    private LlmClient llmClient;

    private final List<Long> createdTicketIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        faultSimulator.recoverDbFault();
        faultSimulator.recoverAppFault();
        faultSimulator.clearErrorLogs();
        for (Long ticketId : createdTicketIds) {
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket_event WHERE ticket_id = ?", ticketId);
            opspilotJdbcTemplate.update("DELETE FROM ops_ticket WHERE id = ?", ticketId);
        }
        createdTicketIds.clear();
    }

    @Test
    void shouldRunFullDbVerticalSliceWithRealMysqlProbeAndSseEvents() throws Exception {
        // 1. 真实点燃 DB 连接池打满故障
        faultSimulator.triggerDbPoolExhaustion(25);
        Thread.sleep(1200);

        // 2. 驱动 2 轮标准 OpenAI Tool Calling：第 1 轮调用两个 DB 只读探针，第 2 轮汇总输出 RCA
        when(llmClient.chat(anyList(), anyList()))
                .thenReturn(new LlmResponse(
                        "我将依次采集连接池水位与活跃慢 SQL。",
                        List.of(
                                new ToolCallRequest("tc_db_1", "getHikariPoolMetrics", "{}"),
                                new ToolCallRequest("tc_db_2", "queryActiveSlowSql", "{\"minDurationSec\":1}")
                        ),
                        240, 60, 80
                ))
                .thenReturn(new LlmResponse(
                        "【核心根因】依据 [EV-1] 靶场连接池 5/5 已打满，依据 [EV-2] 存在多条含 opspilot-sim-slow-sql 的长耗时 SLEEP 慢 SQL。【建议修复】审批通过后执行 killSlowQuery。",
                        List.of(),
                        520, 110, 95
                ));

        // 3. 真实 HTTP POST /api/alerts/ingest 触发全链路异步排障
        String fingerprint = "slice-db-" + UUID.randomUUID().toString().substring(0, 8);
        String body = objectMapper.writeValueAsString(Map.of(
                "serviceName", "order-service",
                "alertFingerprint", fingerprint,
                "faultDomain", "DB",
                "severity", "P0",
                "payload", Map.of("alertName", "HikariPoolExhausted")
        ));

        MvcResult mvcResult = mockMvc.perform(post("/api/alerts/ingest")
                        .header("X-OpsPilot-Signature", hmacSha256Hex(webhookSecret, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();

        Long ticketId = objectMapper.readTree(mvcResult.getResponse().getContentAsString())
                .path("data").path("ticketId").asLong();
        createdTicketIds.add(ticketId);

        OpsTicket finalTicket = awaitTerminal(ticketId, 30_000);
        assertThat(finalTicket.getStatus()).isEqualTo("RESOLVED");
        assertThat(finalTicket.getActiveFingerprint()).isNull();
        assertThat(finalTicket.getRcaSummary()).contains("[EV-1]").contains("[EV-2]");
        // 断言落盘的证据快照是真实从 MySQL 探针抓取的现场数据！
        assertThat(finalTicket.getEvidenceSnapshot())
                .contains("opspilot-sim-target-pool")
                .contains(FaultSimulator.SIM_SLOW_SQL_TAG);

        List<OpsTicketEvent> events = ssePublisher.replayEventsAfter(ticketId, 0L);
        assertThat(events).extracting(OpsTicketEvent::getEventType)
                .contains("state_change", "thought", "tool_call", "tool_result", "rca_report", "done");
    }

    @Test
    void shouldRunFullAppVerticalSliceWithAutoTriageRealLogsAndSseEvents() throws Exception {
        // 1. 真实点燃 APP 故障（NPE + 线程池塞满拒绝）
        faultSimulator.triggerAppFault(true);

        when(llmClient.chat(anyList(), anyList()))
                .thenReturn(new LlmResponse(
                        "正在拉取应用错误日志与 JVM 线程池水位。",
                        List.of(
                                new ToolCallRequest("tc_app_1", "tailAppErrorLogs", "{\"limit\":10}"),
                                new ToolCallRequest("tc_app_2", "getJvmThreadPoolMetrics", "{}")
                        ),
                        230, 55, 70
                ))
                .thenReturn(new LlmResponse(
                        "【核心根因】依据 [EV-1] 订单接口抛出 NullPointerException 与 TaskRejectedException，依据 [EV-2] sim-biz- 线程池队列积压严重。【建议修复】开启 /api/simulator/order 降级开关止血。",
                        List.of(),
                        480, 105, 85
                ));

        // 故意传 UNKNOWN，验证规则预分诊自动判为 APP 域
        String fingerprint = "slice-app-" + UUID.randomUUID().toString().substring(0, 8);
        String body = objectMapper.writeValueAsString(Map.of(
                "serviceName", "order-service",
                "alertFingerprint", fingerprint,
                "faultDomain", "UNKNOWN",
                "severity", "P0",
                "payload", Map.of("alertName", "OrderEndpoint500", "summary", "订单接口 NPE 且线程池 Rejected")
        ));

        MvcResult mvcResult = mockMvc.perform(post("/api/alerts/ingest")
                        .header("X-OpsPilot-Signature", hmacSha256Hex(webhookSecret, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();

        Long ticketId = objectMapper.readTree(mvcResult.getResponse().getContentAsString())
                .path("data").path("ticketId").asLong();
        createdTicketIds.add(ticketId);

        OpsTicket finalTicket = awaitTerminal(ticketId, 30_000);
        assertThat(finalTicket.getStatus()).isEqualTo("RESOLVED");
        assertThat(finalTicket.getFaultDomain()).isEqualTo("APP");
        assertThat(finalTicket.getActiveFingerprint()).isNull();
        assertThat(finalTicket.getEvidenceSnapshot())
                .contains("NullPointerException")
                .contains("sim-biz-");

        List<OpsTicketEvent> events = ssePublisher.replayEventsAfter(ticketId, 0L);
        assertThat(events).extracting(OpsTicketEvent::getEventType)
                .contains("state_change", "thought", "tool_call", "tool_result", "rca_report", "done");
    }

    private static String hmacSha256Hex(String secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("计算 Webhook HMAC 签名失败", ex);
        }
    }

    private OpsTicket awaitTerminal(Long ticketId, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        OpsTicket ticket = ticketService.getById(ticketId);
        while (System.currentTimeMillis() < deadline) {
            ticket = ticketService.getById(ticketId);
            if ("RESOLVED".equals(ticket.getStatus()) || "FAILED".equals(ticket.getStatus())) {
                return ticket;
            }
            Thread.sleep(200);
        }
        return ticket;
    }
}
