package com.opspilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.llm.LlmProperties;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.simulator.FaultSimulator;
import com.opspilot.sse.SseTicketEventPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Phase 1 终极验收 · 最小纵向切片端到端实测（真 Docker MySQL + 真故障靶场 + 真只读探针 + 真 LLM API + 真 SSE 事件落盘）：
 * POST /api/alerts/ingest -> PENDING -> INVESTIGATING -> 只读 Tool 取证 -> SSE(tool_call/tool_result/rca_report/done) -> RESOLVED
 */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MinimalVerticalSliceE2ETest {

    private static final Logger log = LoggerFactory.getLogger(MinimalVerticalSliceE2ETest.class);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("${opspilot.security.webhook.secret:dev-only-webhook-secret}")
    private String webhookSecret;

    @Autowired
    private LlmProperties llmProperties;

    @Autowired
    private FaultSimulator faultSimulator;

    @Autowired
    private TicketStateMachineService ticketService;

    @Autowired
    private SseTicketEventPublisher ssePublisher;

    @Autowired
    @Qualifier("opspilotJdbcTemplate")
    private JdbcTemplate opspilotJdbcTemplate;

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

    private boolean hasRealApiKey() {
        String key = llmProperties.getApiKey();
        return key != null && !key.isBlank() && !key.startsWith("replace-with");
    }

    @Test
    void shouldCompleteDbFaultVerticalSliceEndToEndWithRealLlm() throws Exception {
        Assumptions.assumeTrue(hasRealApiKey(),
                "跳过真 LLM 端到端用例：OPSPILOT_LLM_API_KEY 为空或仍是模板占位符");

        // 1. 点燃真实 DB 故障：5 条带标签慢 SQL 打满靶场连接池
        faultSimulator.triggerDbPoolExhaustion(30);
        Thread.sleep(1200);

        // 2. 通过真实 HTTP POST /api/alerts/ingest 触发建单并自动异步排障
        String fingerprint = "e2e-db-pool-" + UUID.randomUUID().toString().substring(0, 8);
        String body = objectMapper.writeValueAsString(Map.of(
                "serviceName", "order-service",
                "alertFingerprint", fingerprint,
                "faultDomain", "DB",
                "severity", "P0",
                "payload", Map.of(
                        "alertName", "HikariPoolExhausted",
                        "summary", "order-service 数据库连接池使用率持续 100%，请求大量超时"
                )
        ));

        MvcResult mvcResult = mockMvc.perform(post("/api/alerts/ingest")
                        .header("X-OpsPilot-Signature", hmacSha256Hex(webhookSecret, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode data = objectMapper.readTree(mvcResult.getResponse().getContentAsString()).path("data");
        Long ticketId = data.path("ticketId").asLong();
        createdTicketIds.add(ticketId);
        assertThat(data.path("deduplicated").asBoolean()).isFalse();

        // 3. 等待异步排障线程完成并落终态 RESOLVED（最长等 45 秒）
        OpsTicket finalTicket = awaitTerminal(ticketId, 45_000);
        assertThat(finalTicket.getStatus()).isEqualTo("RESOLVED");
        assertThat(finalTicket.getActiveFingerprint()).isNull();
        assertThat(finalTicket.getRcaSummary()).isNotBlank();
        assertThat(finalTicket.getEvidenceSnapshot()).contains("EV-1");

        // 4. 校验 SSE 持久化事件完整包含 tool_call -> tool_result -> rca_report -> done
        List<OpsTicketEvent> events = ssePublisher.replayEventsAfter(ticketId, 0L);
        List<String> eventTypes = events.stream().map(OpsTicketEvent::getEventType).toList();
        log.info("DB 切片事件序列: {}", eventTypes);
        log.info("DB 切片 AI 根因报告:\n{}", finalTicket.getRcaSummary());

        assertThat(eventTypes).contains("state_change", "tool_call", "tool_result", "rca_report", "done");
    }

    @Test
    void shouldCompleteAppFaultVerticalSliceEndToEndWithRealLlm() throws Exception {
        Assumptions.assumeTrue(hasRealApiKey(),
                "跳过真 LLM 端到端用例：OPSPILOT_LLM_API_KEY 为空或仍是模板占位符");

        // 1. 点燃真实 APP 故障：NPE 开关 + 塞满 simulatorBizExecutor 触发拒绝
        faultSimulator.triggerAppFault(true);

        // 2. HTTP POST /api/alerts/ingest（故意传 UNKNOWN，顺便验收规则预分诊自动识别 APP 域！）
        String fingerprint = "e2e-app-npe-" + UUID.randomUUID().toString().substring(0, 8);
        String body = objectMapper.writeValueAsString(Map.of(
                "serviceName", "order-service",
                "alertFingerprint", fingerprint,
                "faultDomain", "UNKNOWN",
                "severity", "P0",
                "payload", Map.of(
                        "alertName", "OrderEndpoint500Spike",
                        "summary", "订单接口 /api/simulator/order 报错率飙升且线程池出现 Rejected 拒绝异常"
                )
        ));

        MvcResult mvcResult = mockMvc.perform(post("/api/alerts/ingest")
                        .header("X-OpsPilot-Signature", hmacSha256Hex(webhookSecret, body))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode data = objectMapper.readTree(mvcResult.getResponse().getContentAsString()).path("data");
        Long ticketId = data.path("ticketId").asLong();
        createdTicketIds.add(ticketId);

        // 3. 等待异步排障闭环落终态 RESOLVED
        OpsTicket finalTicket = awaitTerminal(ticketId, 45_000);
        assertThat(finalTicket.getStatus()).isEqualTo("RESOLVED");
        assertThat(finalTicket.getFaultDomain()).isEqualTo("APP");
        assertThat(finalTicket.getActiveFingerprint()).isNull();
        assertThat(finalTicket.getRcaSummary()).isNotBlank();
        assertThat(finalTicket.getEvidenceSnapshot()).contains("EV-1");

        List<OpsTicketEvent> events = ssePublisher.replayEventsAfter(ticketId, 0L);
        List<String> eventTypes = events.stream().map(OpsTicketEvent::getEventType).toList();
        log.info("APP 切片事件序列: {}", eventTypes);
        log.info("APP 切片 AI 根因报告:\n{}", finalTicket.getRcaSummary());

        assertThat(eventTypes).contains("state_change", "tool_call", "tool_result", "rca_report", "done");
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
            Thread.sleep(500);
        }
        return ticket;
    }
}
