package com.opspilot.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.service.AlertIngestService;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.model.Result;
import com.opspilot.common.trace.TraceContext;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectService;
import com.opspilot.security.WebhookSignatureVerifier;
import com.opspilot.service.TopologyAlertAggregator;
import com.opspilot.service.TopologyAlertAggregator.AggregationMatch;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 告警接入入口（Phase 1 安全升级）：
 * 支持两种可信来源：
 * 1) 外部告警 Webhook：校验请求头 X-OpsPilot-Signature（HMAC-SHA256）；
 * 2) 控制台/前端已登录用户：携带有效 JWT 且角色为 ONCALL_SRE / ADMIN。
 * 通过后再走 Redis Lua 活跃收敛 -> RocketMQ 事务建单。
 */
@RestController
@RequestMapping("/api/alerts")
public class AlertController {

    private final AlertIngestService alertIngestService;
    private final ObjectMapper objectMapper;
    private final TargetProjectService targetProjectService;
    private final WebhookSignatureVerifier signatureVerifier;
    private final Validator validator;
    private final TopologyAlertAggregator topologyAlertAggregator;

    public AlertController(
            AlertIngestService alertIngestService,
            ObjectMapper objectMapper,
            @Autowired(required = false) TargetProjectService targetProjectService,
            WebhookSignatureVerifier signatureVerifier,
            Validator validator) {
        this(alertIngestService, objectMapper, targetProjectService, signatureVerifier, validator, null);
    }

    @Autowired
    public AlertController(
            AlertIngestService alertIngestService,
            ObjectMapper objectMapper,
            @Autowired(required = false) TargetProjectService targetProjectService,
            WebhookSignatureVerifier signatureVerifier,
            Validator validator,
            @Autowired(required = false) TopologyAlertAggregator topologyAlertAggregator) {
        this.alertIngestService = alertIngestService;
        this.objectMapper = objectMapper;
        this.targetProjectService = targetProjectService;
        this.signatureVerifier = signatureVerifier;
        this.validator = validator;
        this.topologyAlertAggregator = topologyAlertAggregator;
    }

    public record AlertIngestRequest(
            @NotBlank(message = "serviceName 不能为空") String serviceName,
            @NotBlank(message = "alertFingerprint 不能为空") String alertFingerprint,
            FaultDomain faultDomain,
            Severity severity,
            Map<String, Object> payload,
            Boolean autoInvestigate,
            String projectKey
    ) {
        public AlertIngestRequest(
                String serviceName,
                String alertFingerprint,
                FaultDomain faultDomain,
                Severity severity,
                Map<String, Object> payload,
                Boolean autoInvestigate) {
            this(serviceName, alertFingerprint, faultDomain, severity, payload, autoInvestigate, null);
        }
    }

    @PostMapping("/ingest")
    public Result<Map<String, Object>> ingest(
            @RequestHeader(value = WebhookSignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
            @RequestBody byte[] rawBody,
            Authentication authentication) {
        if (!signatureVerifier.isValid(rawBody, signature) && !isPrivilegedConsoleUser(authentication)) {
            throw new BizException(ErrorCode.TOOL_PERMISSION_DENIED,
                    "告警接入鉴权失败：外部 Webhook 需携带合法的 X-OpsPilot-Signature 签名，控制台注入需 ONCALL_SRE/ADMIN 登录态");
        }

        AlertIngestRequest request;
        try {
            request = objectMapper.readValue(rawBody, AlertIngestRequest.class);
        } catch (Exception ex) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "告警报文 JSON 解析失败");
        }
        Set<ConstraintViolation<AlertIngestRequest>> violations = validator.validate(request);
        if (!violations.isEmpty()) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, violations.iterator().next().getMessage());
        }

        TraceContext.ensureTraceId();
        try {
            Long targetProjectId = null;
            String resolvedProjectKey = null;
            Map<String, Object> enrichedPayload = new LinkedHashMap<>();
            if (request.payload() != null) {
                enrichedPayload.putAll(request.payload());
            }

            if (request.projectKey() != null && !request.projectKey().isBlank() && targetProjectService != null) {
                ProjectProfileDto profile = targetProjectService.getProjectByKey(request.projectKey().trim());
                targetProjectId = profile.id();
                resolvedProjectKey = profile.projectKey();
                enrichedPayload.putIfAbsent("triggerSource", "ALERT_WEBHOOK");
                enrichedPayload.putIfAbsent("targetProjectId", profile.id());
                enrichedPayload.putIfAbsent("projectKey", profile.projectKey());
                enrichedPayload.putIfAbsent("displayName", profile.displayName());
                enrichedPayload.putIfAbsent("projectType", profile.projectType());

                // P1-3 拓扑感知告警聚合：上游根因节点已有活跃工单时，将下游连带告警并入同一工单
                if (topologyAlertAggregator != null) {
                    AggregationMatch agg = topologyAlertAggregator.tryAggregate(profile, request.serviceName());
                    if (agg != null) {
                        TraceContext.bindTicket(agg.rootTicketId(), agg.rootTicketNo());
                        Map<String, Object> data = new LinkedHashMap<>();
                        data.put("ticketId", agg.rootTicketId());
                        data.put("ticketNo", agg.rootTicketNo());
                        data.put("deduplicated", true);
                        data.put("aggregatedBy", "TOPOLOGY_CASCADE");
                        data.put("rootCauseService", agg.rootServiceName());
                        data.put("cascadingService", agg.cascadingServiceName());
                        data.put("alertCount", agg.updatedAlertCount());
                        data.put("targetProjectId", profile.id());
                        data.put("projectKey", profile.projectKey());
                        data.put("streamUrl", "/api/tickets/" + agg.rootTicketId() + "/stream");
                        return Result.ok(data);
                    }
                }
            }

            String payloadJson = serializePayload(enrichedPayload);
            boolean triggerInvestigateMq = !Boolean.FALSE.equals(request.autoInvestigate());

            CreateTicketResult created = alertIngestService.ingestAlert(
                    request.serviceName(),
                    request.alertFingerprint(),
                    request.faultDomain() != null ? request.faultDomain() : FaultDomain.UNKNOWN,
                    request.severity() != null ? request.severity() : Severity.P1,
                    payloadJson,
                    triggerInvestigateMq,
                    targetProjectId
            );

            OpsTicket ticket = created.ticket();
            TraceContext.bindTicket(ticket.getId(), ticket.getTicketNo());

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("ticketId", ticket.getId());
            data.put("ticketNo", ticket.getTicketNo());
            data.put("status", ticket.getStatus());
            data.put("deduplicated", created.deduplicated());
            data.put("alertCount", ticket.getAlertCount());
            data.put("targetProjectId", ticket.getTargetProjectId());
            if (resolvedProjectKey != null) {
                data.put("projectKey", resolvedProjectKey);
            }
            data.put("streamUrl", "/api/tickets/" + ticket.getId() + "/stream");
            return Result.ok(data);
        } finally {
            TraceContext.clear();
        }
    }

    /**
     * 控制台派发告警通道：仅接受已通过 JWT 验签的 ONCALL_SRE / ADMIN。
     * 匿名请求的 AnonymousAuthenticationToken 不在白名单内，必须走 HMAC 签名通道。
     */
    private boolean isPrivilegedConsoleUser(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return false;
        }
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            String role = authority.getAuthority();
            if ("ROLE_ONCALL_SRE".equals(role) || "ROLE_ADMIN".equals(role)) {
                return true;
            }
        }
        return false;
    }

    private String serializePayload(Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            return "{}";
        }
    }
}
