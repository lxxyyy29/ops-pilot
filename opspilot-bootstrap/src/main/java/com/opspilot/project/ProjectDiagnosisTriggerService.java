package com.opspilot.project;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.orchestrator.InvestigationOrchestrator;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.alert.service.AlertIngestService;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.model.RcaVerdict;
import com.opspilot.common.trace.TraceContext;
import com.opspilot.project.TargetProjectModels.ComponentHealthStatus;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.ProjectStatusSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 通用外部项目故障锁定统一触发服务（打通手动巡检 + 定时巡检建单收敛 + 编排器衔接）：
 * - 手动触发：POST /api/projects/{id}/diagnose
 * - 定时巡检：ProjectPatrolScheduler 发现异常后生成确定性指纹 patrol:{projectKey}:{rootCauseHash} 收敛建单
 * - 所有工单统一落 target_project_id 并进入 InvestigationOrchestrator
 */
@Service
public class ProjectDiagnosisTriggerService {

    private static final Logger log = LoggerFactory.getLogger(ProjectDiagnosisTriggerService.class);
    private static final int TERMINAL_TICKET_REUSE_WINDOW_MINUTES = 10;

    private final TargetProjectService targetProjectService;
    private final AlertIngestService alertIngestService;
    private final OpsTicketMapper opsTicketMapper;
    private final InvestigationOrchestrator orchestrator;
    private final ObjectMapper objectMapper;
    private final boolean mqConsumersEnabled;

    public ProjectDiagnosisTriggerService(
            TargetProjectService targetProjectService,
            AlertIngestService alertIngestService,
            OpsTicketMapper opsTicketMapper,
            InvestigationOrchestrator orchestrator,
            ObjectMapper objectMapper,
            @Value("${opspilot.mq.consumers.enabled:true}") boolean mqConsumersEnabled) {
        this.targetProjectService = targetProjectService;
        this.alertIngestService = alertIngestService;
        this.opsTicketMapper = opsTicketMapper;
        this.orchestrator = orchestrator;
        this.objectMapper = objectMapper;
        this.mqConsumersEnabled = mqConsumersEnabled;
    }

    public record ProjectDiagnoseResult(
            Long ticketId,
            String ticketNo,
            String status,
            String diagnosisMode,
            boolean deduplicated,
            int alertCount,
            Long targetProjectId,
            String projectKey,
            String displayName,
            String streamUrl,
            String rcaSummary,
            RcaVerdict rcaVerdict
    ) {
    }

    /**
     * 入口一：控制台手动一键深度诊断
     */
    public ProjectDiagnoseResult triggerManualDiagnosis(
            Long projectId,
            Severity severity,
            String reason,
            boolean sync,
            boolean autoInvestigate) {
        TraceContext.ensureTraceId();
        ProjectProfileDto profile = targetProjectService.getProject(projectId);
        ProjectStatusSnapshot snapshot = targetProjectService.inspectProjectStatus(projectId);

        // 健康态直接拦截，避免凭空制造假工单；只有拓扑异常（存在离线/降级节点）才允许深度诊断
        if ("HEALTHY".equalsIgnoreCase(snapshot.overallStatus())) {
            throw new com.opspilot.common.exception.BizException(
                    com.opspilot.common.exception.ErrorCode.PROJECT_HEALTHY,
                    "当前项目拓扑健康（" + snapshot.upCount() + "/" + snapshot.totalCount() + " 在线），无需深度诊断"
            );
        }

        String rootCauseHash = computeRootCauseHash(snapshot);
        String fingerprint = "manual:" + profile.projectKey() + ":" + rootCauseHash;

        // 同一故障指纹在终态后短时间窗口内重复触发：合并复用上一张工单，避免连续点击或补检刷出重复工单
        OpsTicket reusable = findReusableTerminalTicket(fingerprint);
        if (reusable != null) {
            log.info("手动诊断命中近期终态同指纹工单，合并复用: projectKey={}, fingerprint={}, ticketNo={}",
                    profile.projectKey(), fingerprint, reusable.getTicketNo());
            return toResult(reusable, true, profile);
        }

        FaultDomain inferredDomain = inferPrimaryDomain(snapshot);
        Severity effectiveSeverity = severity != null
                ? severity
                : ("DOWN".equals(snapshot.overallStatus()) ? Severity.P0 : Severity.P1);

        String payloadJson = buildTriggerPayload("MANUAL_INSPECT", profile, snapshot, reason);
        boolean dispatchViaMq = !sync && autoInvestigate && mqConsumersEnabled;

        CreateTicketResult created = alertIngestService.ingestAlert(
                profile.displayName(),
                fingerprint,
                inferredDomain,
                effectiveSeverity,
                payloadJson,
                dispatchViaMq,
                profile.id()
        );

        OpsTicket ticket = created.ticket();
        TraceContext.bindTicket(ticket.getId(), ticket.getTicketNo());

        if (!created.deduplicated()) {
            if (sync) {
                ticket = orchestrator.investigateSync(ticket.getId());
            } else if (autoInvestigate && !mqConsumersEnabled) {
                orchestrator.investigateAsync(ticket.getId());
            }
        }

        return toResult(ticket, created.deduplicated(), profile);
    }

    /**
     * 入口三：后台定时巡检发现异常时触发建单（确定性指纹 patrol:{projectKey}:{rootCauseHash} 防刷屏收敛）
     */
    public CreateTicketResult triggerPatrolDiagnosis(
            ProjectProfileDto profile,
            ProjectStatusSnapshot snapshot,
            boolean triggerInvestigateMq) {
        String rootCauseHash = computeRootCauseHash(snapshot);
        String fingerprint = "patrol:" + profile.projectKey() + ":" + rootCauseHash;
        OpsTicket reusable = findReusableTerminalTicket(fingerprint);
        if (reusable != null) {
            log.info("定时巡检命中近期终态同指纹工单，合并复用: projectKey={}, fingerprint={}, ticketNo={}",
                    profile.projectKey(), fingerprint, reusable.getTicketNo());
            return new CreateTicketResult(reusable, true);
        }
        FaultDomain inferredDomain = inferPrimaryDomain(snapshot);
        Severity severity = "DOWN".equals(snapshot.overallStatus()) ? Severity.P0 : Severity.P1;
        String payloadJson = buildTriggerPayload("SCHEDULED_PATROL", profile, snapshot,
                "后台定时巡检探测到项目异常（" + snapshot.overallStatus() + "）");

        boolean dispatchViaMq = triggerInvestigateMq && mqConsumersEnabled;
        CreateTicketResult created = alertIngestService.ingestAlert(
                profile.displayName(),
                fingerprint,
                inferredDomain,
                severity,
                payloadJson,
                dispatchViaMq,
                profile.id()
        );

        if (!created.deduplicated() && triggerInvestigateMq && !mqConsumersEnabled) {
            orchestrator.investigateAsync(created.ticket().getId());
        }

        log.info("定时巡检建单/收敛完成: projectKey={}, fingerprint={}, ticketNo={}, deduplicated={}, alertCount={}",
                profile.projectKey(), fingerprint, created.ticket().getTicketNo(),
                created.deduplicated(), created.ticket().getAlertCount());
        return created;
    }

    /**
     * 确定性计算一级根因集合短哈希（纳入节点 ID + 归一化 /health 异常组件/active_faults/状态摘要，
     * 保证同一故障持续期间收敛、同节点不同故障绝不合并回旧终态单）
     */
    public static String computeRootCauseHash(ProjectStatusSnapshot snapshot) {
        if (snapshot == null) {
            return "unknown";
        }
        List<String> rootKeys = snapshot.rootCauseCandidates() != null
                ? snapshot.rootCauseCandidates().stream()
                        .filter(c -> c.id() != null && !c.id().isBlank())
                        .map(c -> c.id().trim() + "|" + normalizeFaultDetailForHash(c.detail()))
                        .sorted()
                        .toList()
                : List.of();
        String canonical = !rootKeys.isEmpty()
                ? String.join(";", rootKeys)
                : (snapshot.overallStatus() != null ? snapshot.overallStatus().toLowerCase(Locale.ROOT) : "healthy");
        return sha256Short(canonical, 12);
    }

    static String normalizeFaultDetailForHash(String detail) {
        if (detail == null || detail.isBlank()) {
            return "";
        }
        return detail.trim()
                .replaceAll("\\d{4}-\\d{2}-\\d{2}T\\S+", "<ts>")
                .replaceAll("\\b\\d+(?:\\.\\d+)?ms\\b", "<ms>")
                .replaceAll("\\bage=\\d+(?:\\.\\d+)?s\\b", "age=<s>")
                .replaceAll("\\b(?:queue_)?depth=-?\\d+(?:\\.\\d+)?\\b", "depth=<n>")
                .replaceAll("\\bworker_heartbeat_age_seconds=\\d+(?:\\.\\d+)?s\\b", "worker_heartbeat_age_seconds=<s>")
                .replaceAll("\\bbatch_last_success_age_seconds=\\d+(?:\\.\\d+)?s\\b", "batch_last_success_age_seconds=<s>")
                .replaceAll("\\bbatch_consecutive_failures=\\d+\\b", "batch_consecutive_failures=<n>")
                .replaceAll("\\s+", " ")
                .toLowerCase(Locale.ROOT);
    }

    /**
     * 查找同一故障指纹最近进入终态的工单：在复用窗口内直接合并，避免“诊断→终态→再诊断”生成重复工单。
     * 活跃态工单仍交由 AlertIngestService 现有活跃指纹去重路径处理。
     */
    private OpsTicket findReusableTerminalTicket(String fingerprint) {
        if (fingerprint == null || fingerprint.isBlank() || opsTicketMapper == null) {
            return null;
        }
        try {
            OpsTicket latest = opsTicketMapper.selectLatestByAlertFingerprint(fingerprint);
            if (latest == null || latest.getStatus() == null) {
                return null;
            }
            if (!TicketStatus.valueOf(latest.getStatus()).isTerminal()) {
                return null;
            }
            LocalDateTime ts = latest.getUpdateTime() != null ? latest.getUpdateTime() : latest.getCreateTime();
            if (ts == null || ts.isBefore(LocalDateTime.now().minusMinutes(TERMINAL_TICKET_REUSE_WINDOW_MINUTES))) {
                return null;
            }
            return latest;
        } catch (Exception ex) {
            log.debug("查找近期终态同指纹工单跳过: fingerprint={}, err={}", fingerprint, ex.getMessage());
            return null;
        }
    }

    private FaultDomain inferPrimaryDomain(ProjectStatusSnapshot snapshot) {
        if (snapshot != null && snapshot.rootCauseCandidates() != null && !snapshot.rootCauseCandidates().isEmpty()) {
            String raw = snapshot.rootCauseCandidates().get(0).domain();
            if (raw != null && !raw.isBlank()) {
                try {
                    return FaultDomain.valueOf(raw.trim().toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException ignored) {
                    // fall through
                }
            }
        }
        return FaultDomain.APP;
    }

    private String buildTriggerPayload(
            String triggerSource,
            ProjectProfileDto profile,
            ProjectStatusSnapshot snapshot,
            String reason) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("triggerSource", triggerSource);
        payload.put("targetProjectId", profile.id());
        payload.put("projectKey", profile.projectKey());
        payload.put("displayName", profile.displayName());
        payload.put("projectType", profile.projectType());
        payload.put("sourceMode", profile.sourceMode());
        if (profile.basePackage() != null) {
            payload.put("basePackage", profile.basePackage());
        }
        if (reason != null && !reason.isBlank()) {
            payload.put("reason", reason.trim());
        }
        if (snapshot != null) {
            payload.put("overallStatus", snapshot.overallStatus());
            payload.put("upCount", snapshot.upCount());
            payload.put("totalCount", snapshot.totalCount());
            List<String> rootNames = snapshot.rootCauseCandidates().stream()
                    .map(ComponentHealthStatus::name)
                    .toList();
            List<String> cascadingNames = snapshot.cascadingNodes().stream()
                    .map(ComponentHealthStatus::name)
                    .toList();
            payload.put("rootCauseCandidates", rootNames);
            payload.put("cascadingNodes", cascadingNames);
            boolean allReachableHealthDown = !snapshot.rootCauseCandidates().isEmpty()
                    && snapshot.rootCauseCandidates().stream()
                    .allMatch(c -> c.detail() != null
                            && (c.detail().contains("服务在线但健康检查返回")
                            || c.detail().contains("服务在线但健康检查语义断言异常")
                            || c.detail().contains("服务进程在线但健康检查超时")));
            String issueSuffix = allReachableHealthDown ? " 健康检查异常" : " 不可达";
            String summary = rootNames.isEmpty()
                    ? profile.displayName() + " 深度巡检诊断（在线 " + snapshot.upCount() + "/" + snapshot.totalCount() + "）"
                    : profile.displayName() + " 故障锁定：" + String.join("、", rootNames) + issueSuffix;
            payload.put("summary", summary);
        } else {
            payload.put("summary", profile.displayName() + " 深度故障诊断");
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private ProjectDiagnoseResult toResult(OpsTicket ticket, boolean deduplicated, ProjectProfileDto profile) {
        RcaVerdict verdict = null;
        if (ticket.getRcaVerdictJson() != null && !ticket.getRcaVerdictJson().isBlank()) {
            try {
                verdict = objectMapper.readValue(ticket.getRcaVerdictJson(), RcaVerdict.class);
            } catch (Exception ignored) {
                // ignore malformed verdict json
            }
        }
        return new ProjectDiagnoseResult(
                ticket.getId(),
                ticket.getTicketNo(),
                ticket.getStatus(),
                ticket.getDiagnosisMode(),
                deduplicated,
                ticket.getAlertCount() != null ? ticket.getAlertCount() : 1,
                ticket.getTargetProjectId(),
                profile.projectKey(),
                profile.displayName(),
                "/api/tickets/" + ticket.getId() + "/stream",
                ticket.getRcaSummary(),
                verdict
        );
    }

    private static String sha256Short(String input, int hexLen) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
                if (sb.length() >= hexLen) {
                    break;
                }
            }
            return sb.substring(0, Math.min(hexLen, sb.length()));
        } catch (Exception ex) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
