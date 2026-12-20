package com.opspilot.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.hitl.HitlActionService;
import com.opspilot.agent.hitl.HitlActionService.HitlDecisionResult;
import com.opspilot.common.enums.NotifyEventType;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.NotificationChannel.NotificationCard;
import com.opspilot.common.spi.NotificationChannel.NotificationChannelConfig;
import com.opspilot.common.spi.NotificationChannel.NotifyCallbackResult;
import com.opspilot.controller.NotifyCallbackController;
import com.opspilot.notify.NotifyChannelModels.StoredChannel;
import com.opspilot.project.ProjectSecurityValidator;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P0-2 多渠道通知适配器、密钥加密、签名防重放与零信任卡片审批单测（非 Spring）。
 */
class NotifyChannelsAndCallbackTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final NotifyCrypto crypto = new NotifyCrypto("test-master-key-32-bytes-minimum!", "fallback");

    private NotificationCard sampleApprovalCard() {
        return new NotificationCard(
                NotifyEventType.PENDING_APPROVAL,
                "高危修复待人工审批",
                "P0",
                1001L,
                "OPS-20261220-001",
                "order-service",
                "PENDING_APPROVAL",
                "数据库连接池被慢 SQL 占满",
                "RESOURCE",
                "HIGH",
                List.of("[EV-1] active=5/5", "[EV-2] SELECT SLEEP(30)"),
                90001L,
                "killSlowQuery",
                "CRITICAL",
                "2026-12-20T18:00:00",
                "http://127.0.0.1:18088/?ticket=OPS-20261220-001",
                Instant.now().toString()
        );
    }

    @Test
    void cryptoEncryptDecryptMaskAndReplayWindow() {
        String enc = crypto.encrypt("super-secret-token");
        assertThat(enc).startsWith("v1:");
        assertThat(enc).doesNotContain("super-secret-token");
        assertThat(crypto.decrypt(enc)).isEqualTo("super-secret-token");

        assertThat(NotifyCrypto.maskWebhookUrl("https://open.feishu.cn/open-apis/bot/v2/hook/abcdef1234"))
                .isEqualTo("https://open.feishu.cn/****1234");
        assertThat(NotifyCrypto.maskWebhookUrl("https://oapi.dingtalk.com/robot/send?access_token=secret"))
                .isEqualTo("https://oapi.dingtalk.com/****send?****");

        long nowMs = 1_700_000_000_000L;
        assertThat(NotifyCrypto.isTimestampFresh(String.valueOf(nowMs / 1000L), nowMs)).isTrue();
        assertThat(NotifyCrypto.isTimestampFresh(String.valueOf(nowMs / 1000L - 301L), nowMs)).isFalse();
        assertThat(NotifyCrypto.isTimestampFresh("bad-ts", nowMs)).isFalse();
    }

    @Test
    void feishuCardPayloadSigningChallengeAndZeroTrustCallback() throws Exception {
        FeishuNotificationChannel feishu = new FeishuNotificationChannel(mapper);
        NotificationChannelConfig cfg = new NotificationChannelConfig(
                1L, "feishu-main", "feishu",
                "https://open.feishu.cn/open-apis/bot/v2/hook/demo",
                "hook-sec", "cb-sec", true);

        String payload = feishu.buildPayload(sampleApprovalCard(), cfg);
        JsonNode root = mapper.readTree(payload);
        assertThat(root.path("msg_type").asText()).isEqualTo("interactive");
        assertThat(root.path("timestamp").asText()).isNotBlank();
        assertThat(root.path("sign").asText()).isNotBlank();
        // 按钮 value 不得携带 toolName 或工具参数
        assertThat(payload).contains("\"actionId\":90001").contains("\"decision\":\"APPROVE\"");
        JsonNode firstBtnVal = root.path("card").path("elements").get(1).path("actions").get(0).path("value");
        assertThat(firstBtnVal.has("toolName")).isFalse();
        assertThat(firstBtnVal.has("toolParams")).isFalse();

        // url_verification challenge
        long nowMs = System.currentTimeMillis();
        String ts = String.valueOf(nowMs / 1000L);
        String challengeBody = "{\"type\":\"url_verification\",\"challenge\":\"xyz-chal\",\"token\":\"cb-sec\"}";
        String chalSig = NotifyCrypto.sha256Hex(ts + "nonce1" + "cb-sec" + challengeBody);
        NotifyCallbackResult chalRes = feishu.parseAndVerifyCallback(
                challengeBody,
                Map.of("x-lark-request-timestamp", ts, "x-lark-request-nonce", "nonce1", "x-lark-signature", chalSig),
                cfg, nowMs);
        assertThat(chalRes.verified()).isTrue();
        assertThat(chalRes.challengeOnly()).isTrue();
        assertThat(chalRes.challengeResponseJson()).contains("xyz-chal");

        // 合法卡片审批（即使攻击者塞入伪造 toolName 字段，结果中也不会传递）
        String clickBody = """
                {"open_id":"ou_alice","action":{"value":{"ticketId":1001,"actionId":90001,"decision":"APPROVE","toolName":"dropAll"}}}
                """;
        String clickSig = NotifyCrypto.sha256Hex(ts + "n2" + "cb-sec" + clickBody);
        NotifyCallbackResult ok = feishu.parseAndVerifyCallback(
                clickBody,
                Map.of("x-lark-request-timestamp", ts, "x-lark-request-nonce", "n2", "x-lark-signature", clickSig),
                cfg, nowMs);
        assertThat(ok.verified()).isTrue();
        assertThat(ok.externalUserId()).isEqualTo("ou_alice");
        assertThat(ok.ticketId()).isEqualTo(1001L);
        assertThat(ok.actionId()).isEqualTo(90001L);
        assertThat(ok.decision()).isEqualTo("APPROVE");

        // 伪造签名必须拒绝
        NotifyCallbackResult bad = feishu.parseAndVerifyCallback(
                clickBody,
                Map.of("x-lark-request-timestamp", ts, "x-lark-request-nonce", "n2", "x-lark-signature", "deadbeef"),
                cfg, nowMs);
        assertThat(bad.verified()).isFalse();

        // 过期时间戳必须防重放拒绝
        String staleTs = String.valueOf(nowMs / 1000L - 600L);
        String staleSig = NotifyCrypto.sha256Hex(staleTs + "n2" + "cb-sec" + clickBody);
        NotifyCallbackResult stale = feishu.parseAndVerifyCallback(
                clickBody,
                Map.of("x-lark-request-timestamp", staleTs, "x-lark-request-nonce", "n2", "x-lark-signature", staleSig),
                cfg, nowMs);
        assertThat(stale.verified()).isFalse();
    }

    @Test
    void dingtalkAndWecomFormatAndCapabilities() throws Exception {
        DingTalkNotificationChannel dt = new DingTalkNotificationChannel(mapper);
        NotificationChannelConfig dtCfg = new NotificationChannelConfig(
                2L, "dt", "dingtalk", "https://oapi.dingtalk.com/robot/send?access_token=abc", "SECxyz", null, false);
        assertThat(dt.supportsInteractiveApproval()).isFalse();
        String target = dt.resolveTargetUrl(dtCfg, 1_700_000_000_000L);
        assertThat(target).contains("timestamp=1700000000000").contains("&sign=");
        JsonNode dtJson = mapper.readTree(dt.buildPayload(sampleApprovalCard(), dtCfg));
        assertThat(dtJson.path("msgtype").asText()).isEqualTo("actionCard");

        WeComNotificationChannel wc = new WeComNotificationChannel(mapper);
        NotificationChannelConfig wcCfg = new NotificationChannelConfig(
                3L, "wc", "wecom", "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=k", null, null, false);
        assertThat(wc.supportsInteractiveApproval()).isFalse();
        assertThat(wc.supportsWebhookSecret()).isFalse();
        JsonNode wcJson = mapper.readTree(wc.buildPayload(sampleApprovalCard(), wcCfg));
        assertThat(wcJson.path("msgtype").asText()).isEqualTo("markdown");
        assertThat(wcJson.path("markdown").path("content").asText()).contains("OPS-20261220-001");
    }

    @Test
    void slackV0SignatureAndFormEncodedCallback() throws Exception {
        SlackNotificationChannel slack = new SlackNotificationChannel(mapper);
        NotificationChannelConfig cfg = new NotificationChannelConfig(
                4L, "sl", "slack", "https://hooks.slack.com/services/T/B/X", null, "slack-signing-sec", true);
        JsonNode body = mapper.readTree(slack.buildPayload(sampleApprovalCard(), cfg));
        assertThat(body.path("blocks").isArray()).isTrue();

        long nowMs = System.currentTimeMillis();
        String ts = String.valueOf(nowMs / 1000L);
        String jsonInner = "{\"user\":{\"id\":\"U12345\"},\"actions\":[{\"value\":\"1001:90001:REJECT\"}]}";
        String rawForm = "payload=" + URLEncoder.encode(jsonInner, StandardCharsets.UTF_8);
        String sig = "v0=" + NotifyCrypto.hmacSha256Hex("slack-signing-sec", "v0:" + ts + ":" + rawForm);

        NotifyCallbackResult ok = slack.parseAndVerifyCallback(
                rawForm,
                Map.of("x-slack-request-timestamp", ts, "x-slack-signature", sig),
                cfg, nowMs);
        assertThat(ok.verified()).isTrue();
        assertThat(ok.externalUserId()).isEqualTo("U12345");
        assertThat(ok.decision()).isEqualTo("REJECT");
        assertThat(ok.actionId()).isEqualTo(90001L);

        NotifyCallbackResult bad = slack.parseAndVerifyCallback(
                rawForm,
                Map.of("x-slack-request-timestamp", ts, "x-slack-signature", "v0=bad"),
                cfg, nowMs);
        assertThat(bad.verified()).isFalse();
    }

    @Test
    void webhookHmacHeadersAndControllerFailClosedSecurity() {
        GenericWebhookNotificationChannel wh = new GenericWebhookNotificationChannel(mapper);
        NotifyChannelService channelService = new NotifyChannelService(
                null, crypto, new ProjectSecurityValidator(List.of()), List.of(wh));
        assertThat(channelService.listSupportedTypes()).hasSize(1);

        // 单元测试回调控制器五道防线
        NotifyChannelService mockSvc = mock(NotifyChannelService.class);
        HitlActionService mockHitl = mock(HitlActionService.class);
        NotifyCallbackController controller = new NotifyCallbackController(mockSvc, mockHitl);

        StoredChannel stored = new StoredChannel(
                10L, "wh", "webhook", "https://example.com/hook",
                crypto.encrypt("out-sec"), crypto.encrypt("cb-sec"),
                true, true, List.of("PENDING_APPROVAL"), null, "sre_alice");
        NotificationChannelConfig runtimeCfg = new NotificationChannelConfig(
                10L, "wh", "webhook", "https://example.com/hook", "out-sec", "cb-sec", true);
        when(mockSvc.requireStoredChannel(10L)).thenReturn(stored);
        when(mockSvc.requireAdapter("webhook")).thenReturn(wh);
        when(mockSvc.toRuntimeConfig(stored)).thenReturn(runtimeCfg);
        when(mockSvc.isApproverAllowed(stored, "sre_alice")).thenReturn(true);
        when(mockSvc.isApproverAllowed(stored, "intruder")).thenReturn(false);

        long nowMs = System.currentTimeMillis();
        String ts = String.valueOf(nowMs / 1000L);
        String bodyOk = "{\"ticketId\":1001,\"actionId\":90001,\"decision\":\"APPROVE\",\"userId\":\"sre_alice\"}";
        String sigOk = "sha256=" + NotifyCrypto.hmacSha256Hex("cb-sec", ts + "." + bodyOk);

        // 出站加签校验
        Map<String, String> outHdr = wh.extraHeaders(bodyOk, runtimeCfg, nowMs);
        assertThat(outHdr.get("X-OpsPilot-Signature")).startsWith("sha256=");

        // 1. 渠道类型错配 -> 403
        ResponseEntity<?> wrongType = controller.handleCallback("feishu", 10L, bodyOk, reqWith(ts, sigOk));
        assertThat(wrongType.getStatusCode().value()).isEqualTo(403);

        // 2. 签名伪造 -> 401
        ResponseEntity<?> badSig = controller.handleCallback("webhook", 10L, bodyOk, reqWith(ts, "sha256=bad"));
        assertThat(badSig.getStatusCode().value()).isEqualTo(401);

        // 3. 签名合法但非白名单用户 -> 403
        String bodyIntruder = "{\"ticketId\":1001,\"actionId\":90001,\"decision\":\"APPROVE\",\"userId\":\"intruder\"}";
        String sigIntruder = "sha256=" + NotifyCrypto.hmacSha256Hex("cb-sec", ts + "." + bodyIntruder);
        ResponseEntity<?> denied = controller.handleCallback("webhook", 10L, bodyIntruder, reqWith(ts, sigIntruder));
        assertThat(denied.getStatusCode().value()).isEqualTo(403);
        verify(mockHitl, never()).decide(any(), any(), anyString(), anyString(), anyString());

        // 4. 合法白名单用户 -> 200 并走 HitlActionService.decide
        when(mockHitl.decide(eq(1001L), eq(90001L), eq("APPROVE"), eq("im:webhook:sre_alice"), anyString()))
                .thenReturn(new HitlDecisionResult(90001L, 1001L, "APPROVE", "EXECUTED", "RESOLVED", "killSlowQuery", "ok", null));
        ResponseEntity<?> ok = controller.handleCallback("webhook", 10L, bodyOk, reqWith(ts, sigOk));
        assertThat(ok.getStatusCode().value()).isEqualTo(200);

        // 5. 重复点击（CAS 冲突） -> 409
        when(mockHitl.decide(eq(1001L), eq(90001L), eq("APPROVE"), eq("im:webhook:sre_alice"), anyString()))
                .thenThrow(new BizException(ErrorCode.HITL_ACTION_CONFLICT, "审批单已处理"));
        ResponseEntity<?> dup = controller.handleCallback("webhook", 10L, bodyOk, reqWith(ts, sigOk));
        assertThat(dup.getStatusCode().value()).isEqualTo(409);

        // 6. 空白名单（fail-closed）校验
        StoredChannel emptyAllow = new StoredChannel(
                11L, "wh2", "webhook", "https://example.com/hook", null, null, true, true, List.of(), null, null);
        assertThat(channelService.isApproverAllowed(emptyAllow, "sre_alice")).isFalse();
    }

    private static MockHttpServletRequest reqWith(String ts, String sig) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-OpsPilot-Timestamp", ts);
        req.addHeader("X-OpsPilot-Signature", sig);
        return req;
    }
}
