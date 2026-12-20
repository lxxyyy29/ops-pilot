package com.opspilot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.cache.TicketQueryCacheService;
import com.opspilot.alert.entity.OpsSignal;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.entity.OpsTicketAction;
import com.opspilot.alert.entity.OpsTicketEvent;
import com.opspilot.alert.mapper.OpsSignalMapper;
import com.opspilot.alert.mapper.OpsTicketActionMapper;
import com.opspilot.controller.EvidenceController;
import com.opspilot.sse.SseTicketEventPublisher;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * P1-1 一键复盘报告（Postmortem）生成服务（带确定性证据防线校验）：
 * - 基于工单状态、ops_ticket_event 时间线、evidence_snapshot 台账、ops_ticket_action 审批记录、
 *   关联外部信号与故障前 30 分钟疑似变更，5 秒内确定性生成结构化 JSON + Markdown 复盘；
 * - 严格过证据防线：校验所有 [EV-x] 引用是否真实存在于 evidence_snapshot 中；
 *   伪造编号强制打标替换并计入 blockedInvalidRefs；缺少真实证据的根因强制标注「待确认」；
 * - 严禁泄露 alertPayload 原文与内部 alertFingerprint。
 */
@Service
public class PostmortemService {

    private static final Pattern EV_REF = Pattern.compile("\\[(EV-\\d+)]");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final TicketQueryCacheService ticketCache;
    private final SseTicketEventPublisher ssePublisher;
    private final OpsTicketActionMapper actionMapper;
    private final OpsSignalMapper signalMapper;
    private final EvidenceController evidenceController;
    private final ObjectMapper mapper;

    public PostmortemService(
            TicketQueryCacheService ticketCache,
            SseTicketEventPublisher ssePublisher,
            OpsTicketActionMapper actionMapper,
            OpsSignalMapper signalMapper,
            EvidenceController evidenceController,
            ObjectMapper mapper) {
        this.ticketCache = ticketCache;
        this.ssePublisher = ssePublisher;
        this.actionMapper = actionMapper;
        this.signalMapper = signalMapper;
        this.evidenceController = evidenceController;
        this.mapper = mapper;
    }

    public record PostmortemReport(
            String ticketNo,
            String serviceName,
            String severity,
            String status,
            String diagnosisMode,
            Long durationMinutes,
            int alertCount,
            boolean evidenceVerified,
            List<String> validEvidenceIds,
            List<String> blockedInvalidRefs,
            List<String> rootCauseNotes,
            List<String> impactScope,
            List<String> actionItems,
            int linkedSignalCount,
            int suspectedChangeCount,
            int hitlActionCount,
            String generatedAt,
            String markdown
    ) {
    }

    public PostmortemReport generate(String ticketNo) {
        OpsTicket t = ticketCache.getByTicketNoSafe(ticketNo);
        List<OpsTicketEvent> events = safeList(ssePublisher.replayEventsAfter(t.getId(), 0));
        List<OpsTicketAction> actions = safeList(actionMapper.selectByTicketId(t.getId()));
        List<OpsSignal> signals = safeList(signalMapper.selectByTicketId(t.getId(), 100));
        List<EvidenceController.ChangeView> changes = safeList(evidenceController.ticketChanges(t.getTicketNo(), 30).data());

        return buildReport(t, events, actions, signals, changes);
    }

    PostmortemReport buildReport(
            OpsTicket t,
            List<OpsTicketEvent> events,
            List<OpsTicketAction> actions,
            List<OpsSignal> signals,
            List<EvidenceController.ChangeView> changes) {

        Set<String> validIds = extractValidEvidenceIds(t.getEvidenceSnapshot());
        Set<String> blockedRefs = new LinkedHashSet<>();

        String rawSummary = t.getRcaSummary() == null ? "" : t.getRcaSummary().trim();
        String sanitizedSummary = scrubInvalidRefs(rawSummary, validIds, blockedRefs);

        JsonNode verdict = parseJson(t.getRcaVerdictJson());
        List<String> rootCauseNotes = new ArrayList<>();
        List<String> impactScope = new ArrayList<>();

        boolean hasValidEvidence = !validIds.isEmpty();
        if (verdict != null && verdict.isObject()) {
            JsonNode prc = verdict.path("primaryRootCause");
            if (prc.isObject() && !prc.path("summary").asText("").isBlank()) {
                String s = scrubInvalidRefs(prc.path("summary").asText(""), validIds, blockedRefs);
                String target = prc.path("target").asText("-");
                boolean cited = hasValidRefIn(s, validIds);
                if (!hasValidEvidence || !cited) {
                    s = "[待确认：缺少台账证据] " + s;
                }
                rootCauseNotes.add(target + "：" + s);
            }
            JsonNode cascades = verdict.path("cascadingImpacts");
            if (cascades.isArray()) {
                for (JsonNode c : cascades) {
                    String txt = c.asText("").trim();
                    if (!txt.isEmpty()) impactScope.add(txt);
                }
            }
        }
        if (rootCauseNotes.isEmpty()) {
            if (sanitizedSummary.isBlank()) {
                rootCauseNotes.add("[待确认] 工单尚无已落盘根因摘要，请结合时间线人工核实。");
            } else if (!hasValidEvidence || !hasValidRefIn(sanitizedSummary, validIds)) {
                rootCauseNotes.add("[待确认：缺少台账证据] " + sanitizedSummary);
            } else {
                rootCauseNotes.add(sanitizedSummary);
            }
        }
        if (impactScope.isEmpty()) {
            impactScope.add("主受影响服务：" + nullSafe(t.getServiceName(), "unknown")
                    + "（聚合告警 " + (t.getAlertCount() == null ? 1 : t.getAlertCount()) + " 次）");
        }
        if (!signals.isEmpty()) {
            impactScope.add("关联外部异常信号 " + signals.size() + " 条");
        }

        boolean evidenceVerified = hasValidEvidence && blockedRefs.isEmpty();
        Long durationMin = computeDurationMinutes(t);
        List<String> actionItems = buildActionItems(t, verdict, changes, actions, evidenceVerified);
        String nowStr = LocalDateTime.now().format(TS_FMT);

        String md = renderMarkdown(
                t, durationMin, evidenceVerified, validIds, blockedRefs,
                rootCauseNotes, impactScope, changes, events, actions, signals, actionItems, nowStr
        );

        return new PostmortemReport(
                t.getTicketNo(),
                t.getServiceName(),
                t.getSeverity(),
                t.getStatus(),
                t.getDiagnosisMode(),
                durationMin,
                t.getAlertCount() == null ? 1 : t.getAlertCount(),
                evidenceVerified,
                List.copyOf(validIds),
                List.copyOf(blockedRefs),
                rootCauseNotes,
                impactScope,
                actionItems,
                signals.size(),
                changes.size(),
                actions.size(),
                nowStr,
                md
        );
    }

    private String renderMarkdown(
            OpsTicket t, Long durationMin, boolean evidenceVerified,
            Set<String> validIds, Set<String> blockedRefs,
            List<String> rootCauseNotes, List<String> impactScope,
            List<EvidenceController.ChangeView> changes,
            List<OpsTicketEvent> events, List<OpsTicketAction> actions,
            List<OpsSignal> signals, List<String> actionItems, String nowStr) {

        StringBuilder sb = new StringBuilder();
        sb.append("# 故障复盘报告 (Postmortem) · ").append(t.getTicketNo()).append("\n\n");
        sb.append("> 生成时间：").append(nowStr)
                .append(" ｜ 证据防线：").append(evidenceVerified ? "✅ 已通过台账校验" : "⚠️ 含待确认项/已拦截无效引用")
                .append(" ｜ 本报告不包含告警原文与内部指纹。\n\n");

        sb.append("## 一、概览\n\n");
        sb.append("| 字段 | 内容 |\n| :--- | :--- |\n");
        sb.append("| 工单编号 | `").append(t.getTicketNo()).append("` |\n");
        sb.append("| 服务对象 | ").append(esc(t.getServiceName())).append(" |\n");
        sb.append("| 故障域 / 级别 | ").append(nullSafe(t.getFaultDomain(), "-")).append(" / ").append(nullSafe(t.getSeverity(), "-")).append(" |\n");
        sb.append("| 状态 / 诊断模式 | ").append(nullSafe(t.getStatus(), "-")).append(" / ").append(nullSafe(t.getDiagnosisMode(), "-")).append(" |\n");
        sb.append("| 持续时长 | ").append(durationMin == null ? "-" : durationMin + " 分钟").append(" |\n");
        sb.append("| 合并告警数 | ").append(t.getAlertCount() == null ? 1 : t.getAlertCount()).append(" |\n");
        sb.append("| 合法证据台账 | ").append(validIds.isEmpty() ? "无" : String.join(", ", validIds)).append(" |\n");
        if (!blockedRefs.isEmpty()) {
            sb.append("| 已拦截伪造引用 | `").append(String.join(", ", blockedRefs)).append("` |\n");
        }
        sb.append("\n");

        sb.append("## 二、影响范围\n\n");
        for (String item : impactScope) {
            sb.append("- ").append(item).append("\n");
        }
        sb.append("\n");

        sb.append("## 三、根因结论（过证据防线）\n\n");
        for (String note : rootCauseNotes) {
            sb.append("- ").append(note).append("\n");
        }
        sb.append("\n");

        sb.append("## 四、疑似变更（故障前 30 分钟发布 / 提交）\n\n");
        if (changes.isEmpty()) {
            sb.append("_未在故障前 30 分钟内检测到同服务变更事件_\n\n");
        } else {
            for (EvidenceController.ChangeView c : changes) {
                sb.append("- [").append(nullSafe(c.kind(), "change")).append("] ");
                if (c.commitSha() != null) sb.append("`").append(c.commitSha()).append("` ");
                if (c.version() != null) sb.append("(").append(c.version()).append(") ");
                sb.append(c.summary());
                if (c.minutesBeforeTicket() != null && c.minutesBeforeTicket() >= 0) {
                    sb.append(" — 故障前 ").append(c.minutesBeforeTicket()).append(" 分钟");
                }
                if (c.author() != null) sb.append(" · ").append(c.author());
                sb.append("\n");
            }
            sb.append("\n");
        }

        sb.append("## 五、关键时间线\n\n");
        if (events.isEmpty()) {
            sb.append("_暂无时间线事件_\n\n");
        } else {
            for (OpsTicketEvent ev : events) {
                String time = ev.getCreateTime() != null ? ev.getCreateTime().format(TS_FMT) : "-";
                sb.append("- `").append(time).append("` **").append(ev.getEventType())
                        .append("** (").append(nullSafe(ev.getAgentName(), "System")).append("): ")
                        .append(extractEventBrief(ev.getPayloadJson())).append("\n");
            }
            sb.append("\n");
        }

        sb.append("## 六、处置与审批记录 (HITL)\n\n");
        if (actions.isEmpty()) {
            sb.append("_本次未触发高危修复审批单_\n\n");
        } else {
            sb.append("| 工具 | 风险 | 审批状态 | 审批人 | 执行回执 |\n| :--- | :--- | :--- | :--- | :--- |\n");
            for (OpsTicketAction a : actions) {
                sb.append("| `").append(esc(a.getToolName()))
                        .append("` | ").append(nullSafe(a.getRiskLevel(), "-"))
                        .append(" | ").append(nullSafe(a.getApprovalStatus(), "-"))
                        .append(" | ").append(esc(a.getApprover()))
                        .append(" | ").append(esc(truncate(a.getExecuteResult(), 120)))
                        .append(" |\n");
            }
            sb.append("\n");
        }

        if (!signals.isEmpty()) {
            sb.append("## 七、关联外部信号摘要（").append(signals.size()).append(" 条）\n\n");
            for (int i = 0; i < Math.min(10, signals.size()); i++) {
                OpsSignal s = signals.get(i);
                sb.append("- `").append(s.getSource()).append("` [").append(s.getSeverity()).append("] ")
                        .append(truncate(s.getMessage(), 140)).append("\n");
            }
            sb.append("\n");
        }

        sb.append("## ").append(signals.isEmpty() ? "七" : "八").append("、改进项（Action Items）\n\n");
        for (String item : actionItems) {
            sb.append("- [ ] ").append(item).append("\n");
        }
        return sb.toString();
    }

    private List<String> buildActionItems(
            OpsTicket t, JsonNode verdict,
            List<EvidenceController.ChangeView> changes,
            List<OpsTicketAction> actions,
            boolean evidenceVerified) {
        List<String> items = new ArrayList<>();
        if (!evidenceVerified) {
            items.add("补齐缺失的现场探针或关联信号，人工复核「待确认」根因结论后再归档");
        }
        if (!changes.isEmpty()) {
            EvidenceController.ChangeView latest = changes.get(0);
            String ref = latest.commitSha() != null ? latest.commitSha() : nullSafe(latest.version(), "最近发布");
            items.add("复核故障前疑似变更 `" + ref + "`，评估是否需要补充灰度回滚检查或回归测试");
        }
        if (verdict != null && verdict.path("recommendedAction").isObject()) {
            String rec = verdict.path("recommendedAction").path("summary").asText("").trim();
            if (!rec.isEmpty()) {
                items.add("落实建议处置：" + rec);
            }
        }
        if ("RULE_DEGRADED".equalsIgnoreCase(t.getDiagnosisMode())) {
            items.add("排查本次大模型降级原因（配额/限流/网络/TTFT 超时），确认熔断器已恢复 CLOSED");
        }
        if (actions.stream().anyMatch(a -> "FAILED".equalsIgnoreCase(a.getApprovalStatus())
                || "EXPIRED".equalsIgnoreCase(a.getApprovalStatus()))) {
            items.add("复查失败或过期的 HITL 审批动作，确认值班触达渠道与超时阈值是否合理");
        }
        if (items.isEmpty()) {
            items.add("将本次根因与排查路径沉淀至 SOP 知识库，提升下次同类故障召回命中率");
        }
        return items;
    }

    static Set<String> extractValidEvidenceIds(String snapshotJson) {
        Set<String> ids = new LinkedHashSet<>();
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return ids;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode arr = new ObjectMapper().readTree(snapshotJson);
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    String id = n.path("evidenceId").asText("").trim();
                    if (!id.isEmpty()) ids.add(id);
                }
            }
        } catch (Exception ignored) {
            Matcher m = EV_REF.matcher(snapshotJson);
            while (m.find()) ids.add(m.group(1));
        }
        return ids;
    }

    static String scrubInvalidRefs(String text, Set<String> validIds, Set<String> blockedRefs) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Matcher m = EV_REF.matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String id = m.group(1);
            if (validIds.contains(id)) {
                m.appendReplacement(sb, Matcher.quoteReplacement("[" + id + "]"));
            } else {
                blockedRefs.add(id);
                m.appendReplacement(sb, Matcher.quoteReplacement("[已拦截:无台账引用 " + id + "]"));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static boolean hasValidRefIn(String text, Set<String> validIds) {
        Matcher m = EV_REF.matcher(text == null ? "" : text);
        while (m.find()) {
            if (validIds.contains(m.group(1))) return true;
        }
        return false;
    }

    private String extractEventBrief(String payloadJson) {
        JsonNode p = parseJson(payloadJson);
        if (p == null) return truncate(payloadJson, 120);
        for (String k : List.of("summary", "thought", "reason", "message")) {
            String v = p.path(k).asText("").trim();
            if (!v.isEmpty()) return truncate(v, 140);
        }
        String to = p.path("toStatus").asText("");
        if (!to.isEmpty()) {
            String from = p.path("fromStatus").asText("");
            return from.isEmpty() ? "-> " + to : from + " -> " + to;
        }
        String tool = p.path("toolName").asText("");
        if (!tool.isEmpty()) return "tool=" + tool;
        return truncate(payloadJson, 120);
    }

    private static Long computeDurationMinutes(OpsTicket t) {
        LocalDateTime start = t.getCreateTime();
        LocalDateTime end = t.getUpdateTime() != null ? t.getUpdateTime() : t.getLastFiredAt();
        if (start == null || end == null || end.isBefore(start)) {
            return null;
        }
        return Duration.between(start, end).toMinutes();
    }

    private JsonNode parseJson(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return mapper.readTree(raw);
        } catch (Exception ex) {
            return null;
        }
    }

    private static <T> List<T> safeList(List<T> list) {
        return list == null ? List.of() : list;
    }

    private static String nullSafe(String s, String fallback) {
        return (s == null || s.isBlank()) ? fallback : s;
    }

    private static String esc(String s) {
        if (s == null || s.isBlank()) return "-";
        return s.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
    }

    private static String truncate(String s, int max) {
        if (s == null) return "-";
        String clean = s.replace("\r", " ").replace("\n", " ").trim();
        return clean.length() > max ? clean.substring(0, max) + "…" : clean;
    }
}
