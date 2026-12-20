package com.opspilot.notify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.common.enums.NotifyEventType;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.spi.NotificationChannel;
import com.opspilot.common.spi.NotificationChannel.NotificationCard;
import com.opspilot.common.spi.NotificationChannel.NotificationChannelConfig;
import com.opspilot.notify.NotifyChannelModels.DeliveryResult;
import com.opspilot.notify.NotifyChannelModels.StoredChannel;
import com.opspilot.project.ProjectSecurityValidator;
import com.opspilot.service.PostmortemService.PostmortemReport;
import jakarta.annotation.PreDestroy;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 多渠道异步通知分发器：
 * - 独立有界线程池（2 线程 / 队列 100），通知失败/超时绝不拖慢排障主链与 SSE；
 * - 同一事件并发投递到多个匹配渠道，单渠道失败独立重试（最多 2 次），互不影响；
 * - 投递前二次校验 webhookUrl（防 SSRF）；严禁在卡片中透传 alertPayload 原文或 alertFingerprint。
 */
@Service
public class NotificationDispatchService {

    private static final Logger log = LoggerFactory.getLogger(NotificationDispatchService.class);
    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_ATTEMPTS = 2;

    private final NotifyChannelService channelService;
    private final ProjectSecurityValidator securityValidator;
    private final ObjectMapper objectMapper;
    private final String consoleBaseUrl;
    private final OkHttpClient httpClient;
    private final ExecutorService executor;

    @Autowired
    public NotificationDispatchService(
            NotifyChannelService channelService,
            ProjectSecurityValidator securityValidator,
            ObjectMapper objectMapper,
            @Value("${opspilot.notify.console-base-url:}") String consoleBaseUrl) {
        this.channelService = channelService;
        this.securityValidator = securityValidator;
        this.objectMapper = objectMapper;
        this.consoleBaseUrl = consoleBaseUrl == null ? "" : consoleBaseUrl.trim().replaceAll("/+$", "");
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .build();
        this.executor = new ThreadPoolExecutor(
                2, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(100),
                r -> {
                    Thread t = new Thread(r, "ops-notify-dispatch");
                    t.setDaemon(true);
                    return t;
                },
                (r, exec) -> log.warn("通知投递队列已满，丢弃一条非关键通知以避免阻塞排障主链")
        );
    }

    /** 将复盘摘要推送给订阅了 EXECUTION_RESULT 的已启用通知渠道（同步返回投递回执） */
    public List<DeliveryResult> pushPostmortem(PostmortemReport report) {
        if (report == null) {
            return List.of();
        }
        String summary = "复盘状态：" + (report.evidenceVerified() ? "已通过台账校验" : "含待确认/拦截引用")
                + "；持续 " + (report.durationMinutes() == null ? "-" : report.durationMinutes() + " 分钟")
                + "；关联信号 " + report.linkedSignalCount()
                + " 条；疑似变更 " + report.suspectedChangeCount() + " 条。"
                + (report.rootCauseNotes().isEmpty() ? "" : "\n" + report.rootCauseNotes().get(0));
        NotificationCard card = new NotificationCard(
                NotifyEventType.EXECUTION_RESULT,
                "故障复盘报告 · " + report.ticketNo(),
                report.severity(),
                null,
                report.ticketNo(),
                report.serviceName(),
                report.status(),
                NotifyCardFormatter.truncate(summary, 420),
                null,
                report.evidenceVerified() ? "HIGH" : "LOW",
                report.validEvidenceIds().stream().limit(3).map(id -> "[" + id + "] 已通过台账校验").toList(),
                null,
                null,
                null,
                null,
                buildConsoleUrl(report.ticketNo()),
                Instant.now().toString()
        );
        List<StoredChannel> targets = channelService.findMatchingChannels(NotifyEventType.EXECUTION_RESULT, null);
        List<DeliveryResult> results = new ArrayList<>(targets.size());
        for (StoredChannel ch : targets) {
            results.add(deliverWithRetry(ch, card));
        }
        return results;
    }

    /** 同步发送测试消息（供管理台「发测试消息」按钮使用） */
    public DeliveryResult sendTest(Long channelId) {
        StoredChannel ch = channelService.requireStoredChannel(channelId);
        NotificationCard card = new NotificationCard(
                NotifyEventType.TEST,
                "OpsPilot 通知渠道连通测试",
                "INFO",
                null,
                "OPS-TEST-NOTIFY",
                ch.projectKey() != null ? ch.projectKey() : "all-projects",
                "TEST",
                "如果你在群里看到这条卡片，说明「" + ch.channelName() + "」配置已生效。",
                null,
                null,
                List.of("[EV-1] 通知渠道连通性探测通过（测试消息不含业务告警原文）"),
                null,
                null,
                null,
                null,
                buildConsoleUrl(null),
                Instant.now().toString()
        );
        return deliverWithRetry(ch, card);
    }

    /** 由 SseTicketEventPublisher 在关键工单事件落库后异步调用 */
    public void dispatchForTicketEvent(OpsTicket ticket, TicketEventType eventType, String payloadJson) {
        if (ticket == null || eventType == null) {
            return;
        }
        try {
            NotificationCard card = buildCardFromEvent(ticket, eventType, payloadJson);
            if (card == null) {
                return;
            }
            String projectKey = channelService.resolveProjectKey(ticket.getTargetProjectId());
            List<StoredChannel> targets = channelService.findMatchingChannels(card.eventType(), projectKey);
            for (StoredChannel ch : targets) {
                executor.execute(() -> deliverWithRetry(ch, card));
            }
        } catch (Exception ex) {
            log.warn("异步构建通知任务失败（不影响主链）: ticketId={}, event={}, err={}",
                    ticket.getId(), eventType, ex.getMessage());
        }
    }

    private NotificationCard buildCardFromEvent(OpsTicket ticket, TicketEventType eventType, String payloadJson) {
        JsonNode p = readJsonQuietly(payloadJson);
        String consoleUrl = buildConsoleUrl(ticket.getTicketNo());
        List<String> topEv = extractTopEvidence(ticket.getEvidenceSnapshot(), 3);
        String[] verdictInfo = extractVerdictMeta(ticket.getRcaVerdictJson());

        switch (eventType) {
            case STATE_CHANGE -> {
                String toStatus = p.path("toStatus").asText(p.path("status").asText(ticket.getStatus()));
                if ("PENDING".equalsIgnoreCase(toStatus)) {
                    return new NotificationCard(
                            NotifyEventType.TICKET_CREATED,
                            "新故障工单已创建",
                            ticket.getSeverity(), ticket.getId(), ticket.getTicketNo(), ticket.getServiceName(),
                            toStatus, "已触发自动告警收敛与排障流程。",
                            verdictInfo[0], verdictInfo[1], topEv,
                            null, null, null, null, consoleUrl, Instant.now().toString()
                    );
                }
                if ("MANUAL_REQUIRED".equalsIgnoreCase(toStatus)) {
                    String reason = p.path("reason").asText("自动排查或回归验证超限，需人工接管");
                    return new NotificationCard(
                            NotifyEventType.MANUAL_REQUIRED,
                            "工单需人工接管",
                            ticket.getSeverity(), ticket.getId(), ticket.getTicketNo(), ticket.getServiceName(),
                            toStatus, reason, verdictInfo[0], verdictInfo[1], topEv,
                            null, null, null, null, consoleUrl, Instant.now().toString()
                    );
                }
                if ("REJECTED".equalsIgnoreCase(toStatus)
                        || "TIMEOUT_CLOSED".equalsIgnoreCase(toStatus)
                        || "EXEC_FAILED".equalsIgnoreCase(toStatus)) {
                    return new NotificationCard(
                            NotifyEventType.EXECUTION_RESULT,
                            "工单处置结果：" + toStatus,
                            ticket.getSeverity(), ticket.getId(), ticket.getTicketNo(), ticket.getServiceName(),
                            toStatus, p.path("reason").asText(ticket.getRcaSummary()),
                            verdictInfo[0], verdictInfo[1], topEv,
                            null, null, null, null, consoleUrl, Instant.now().toString()
                    );
                }
                return null;
            }
            case RCA_REPORT -> {
                String summary = p.path("summary").asText(ticket.getRcaSummary());
                return new NotificationCard(
                        NotifyEventType.RCA_READY,
                        "故障结论卡已生成",
                        ticket.getSeverity(), ticket.getId(), ticket.getTicketNo(), ticket.getServiceName(),
                        ticket.getStatus(), NotifyCardFormatter.truncate(summary, 400),
                        verdictInfo[0], verdictInfo[1], topEv,
                        null, null, null, null, consoleUrl, Instant.now().toString()
                );
            }
            case HITL_CARD -> {
                long actionId = p.path("actionId").asLong(0L);
                if (actionId <= 0) {
                    return null;
                }
                return new NotificationCard(
                        NotifyEventType.PENDING_APPROVAL,
                        "高危修复待人工审批",
                        ticket.getSeverity(), ticket.getId(), ticket.getTicketNo(), ticket.getServiceName(),
                        "PENDING_APPROVAL",
                        NotifyCardFormatter.truncate(ticket.getRcaSummary(), 300),
                        verdictInfo[0], verdictInfo[1], topEv,
                        actionId,
                        p.path("toolName").asText(""),
                        p.path("riskLevel").asText("HIGH"),
                        p.path("expireTime").asText(""),
                        consoleUrl, Instant.now().toString()
                );
            }
            case VERIFY_RESULT -> {
                boolean recovered = p.path("recovered").asBoolean(false);
                String msg = p.path("summary").asText(recovered ? "回归验证已恢复正常" : "回归验证未通过");
                return new NotificationCard(
                        NotifyEventType.EXECUTION_RESULT,
                        recovered ? "修复后回归验证通过" : "修复后回归验证未通过",
                        ticket.getSeverity(), ticket.getId(), ticket.getTicketNo(), ticket.getServiceName(),
                        ticket.getStatus(), msg, verdictInfo[0], verdictInfo[1], topEv,
                        null, null, null, null, consoleUrl, Instant.now().toString()
                );
            }
            default -> {
                return null;
            }
        }
    }

    DeliveryResult deliverWithRetry(StoredChannel ch, NotificationCard card) {
        NotificationChannel adapter = channelService.requireAdapter(ch.channelType());
        NotificationChannelConfig config = channelService.toRuntimeConfig(ch);

        long startNs = System.nanoTime();
        Integer lastStatus = null;
        String lastErr = null;
        int attempts = 0;

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            attempts = attempt;
            try {
                securityValidator.validateRemoteHttpUrl(config.webhookUrl(), "webhookUrl");
                long nowMs = System.currentTimeMillis();
                String payload = adapter.buildPayload(card, config);
                String targetUrl = adapter.resolveTargetUrl(config, nowMs);
                Map<String, String> headers = adapter.extraHeaders(payload, config, nowMs);

                Request.Builder rb = new Request.Builder()
                        .url(targetUrl)
                        .post(RequestBody.create(payload, JSON_MEDIA))
                        .header("Content-Type", "application/json; charset=utf-8");
                headers.forEach(rb::header);

                try (Response resp = httpClient.newCall(rb.build()).execute()) {
                    lastStatus = resp.code();
                    if (resp.isSuccessful()) {
                        long costMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                        channelService.recordDelivery(
                                ch.id(), card.ticketId(), card.eventType(), "SUCCESS", lastStatus, attempt, null, costMs);
                        return new DeliveryResult(ch.id(), ch.channelName(), ch.channelType(), true, lastStatus, attempt, null, costMs);
                    }
                    String body = resp.body() != null ? resp.body().string() : "";
                    lastErr = "HTTP " + resp.code() + ": " + NotifyCardFormatter.truncate(body, 220);
                    // 4xx 不重试（配置/签名错误重试无意义）
                    if (resp.code() >= 400 && resp.code() < 500) {
                        break;
                    }
                }
            } catch (Exception ex) {
                lastErr = ex.getClass().getSimpleName() + ": " + ex.getMessage();
            }
            if (attempt < MAX_ATTEMPTS) {
                try {
                    Thread.sleep(300L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        long costMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
        channelService.recordDelivery(
                ch.id(), card.ticketId(), card.eventType(), "FAILED", lastStatus, attempts, lastErr, costMs);
        log.warn("通知投递失败: channelId={}, type={}, event={}, status={}, err={}",
                ch.id(), ch.channelType(), card.eventType(), lastStatus, lastErr);
        return new DeliveryResult(ch.id(), ch.channelName(), ch.channelType(), false, lastStatus, attempts, lastErr, costMs);
    }

    private String buildConsoleUrl(String ticketNo) {
        if (consoleBaseUrl.isEmpty()) {
            return null;
        }
        if (ticketNo == null || ticketNo.isBlank()) {
            return consoleBaseUrl;
        }
        return consoleBaseUrl + "/?ticket=" + ticketNo;
    }

    private List<String> extractTopEvidence(String evidenceSnapshotJson, int limit) {
        if (evidenceSnapshotJson == null || evidenceSnapshotJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode arr = objectMapper.readTree(evidenceSnapshotJson);
            if (!arr.isArray()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            for (JsonNode n : arr) {
                if (out.size() >= limit) {
                    break;
                }
                String id = n.path("evidenceId").asText("");
                String tool = n.path("toolName").asText("");
                String summary = n.path("summary").asText(n.path("data").toString());
                out.add("[" + id + "] " + tool + ": " + NotifyCardFormatter.truncate(summary, 110));
            }
            return out;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private String[] extractVerdictMeta(String verdictJson) {
        if (verdictJson == null || verdictJson.isBlank()) {
            return new String[]{null, null};
        }
        try {
            JsonNode v = objectMapper.readTree(verdictJson);
            return new String[]{
                    v.path("lockLevel").isMissingNode() ? null : v.path("lockLevel").asText(null),
                    v.path("confidence").isMissingNode() ? null : v.path("confidence").asText(null)
            };
        } catch (Exception ignored) {
            return new String[]{null, null};
        }
    }

    private JsonNode readJsonQuietly(String raw) {
        if (raw == null || raw.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ignored) {
            return objectMapper.createObjectNode();
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
