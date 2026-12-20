package com.opspilot.controller;

import com.opspilot.agent.hitl.HitlActionService;
import com.opspilot.agent.hitl.HitlActionService.HitlDecisionResult;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.model.Result;
import com.opspilot.common.spi.NotificationChannel;
import com.opspilot.common.spi.NotificationChannel.NotificationChannelConfig;
import com.opspilot.common.spi.NotificationChannel.NotifyCallbackResult;
import com.opspilot.common.trace.TraceContext;
import com.opspilot.notify.NotifyChannelModels.StoredChannel;
import com.opspilot.notify.NotifyChannelService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * IM 卡片内零信任审批回调入口（五道防线，fail-closed）：
 * 1. 校验渠道存在、已启用、开启 interactive_enabled 且渠道类型与路径一致；
 * 2. 调用适配器执行密码学验签 + ±5 分钟时间戳防重放；
 * 3. 校验审批人外部用户 ID 显式在 channel.approver_allowlist 白名单内（空白名单一律拒绝）；
 * 4. 仅接受 ticketId / actionId / decision（忽略任何伪造 toolName / toolParams）；
 * 5. 复用 HitlActionService 双表短事务 CAS 仲裁（重复点击 / 过期 / IDOR 越权 100% 拦截）。
 */
@RestController
@RequestMapping("/api/notify/callbacks")
public class NotifyCallbackController {

    private static final Logger log = LoggerFactory.getLogger(NotifyCallbackController.class);

    private final NotifyChannelService channelService;
    private final HitlActionService hitlActionService;

    public NotifyCallbackController(
            NotifyChannelService channelService,
            HitlActionService hitlActionService) {
        this.channelService = channelService;
        this.hitlActionService = hitlActionService;
    }

    @PostMapping(value = "/{type}/{channelId}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> handleCallback(
            @PathVariable String type,
            @PathVariable Long channelId,
            @RequestBody(required = false) String rawBody,
            HttpServletRequest request) {
        StoredChannel ch;
        try {
            ch = channelService.requireStoredChannel(channelId);
        } catch (BizException ex) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(err(40400, "通知渠道不存在"));
        }

        if (!ch.enabled() || !ch.interactiveEnabled() || !ch.channelType().equalsIgnoreCase(type)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(err(40300, "该渠道未启用卡片内审批或类型不匹配"));
        }

        NotificationChannel adapter = channelService.requireAdapter(ch.channelType());
        NotificationChannelConfig config = channelService.toRuntimeConfig(ch);
        Map<String, String> headers = extractLowerHeaders(request);

        NotifyCallbackResult parsed = adapter.parseAndVerifyCallback(
                rawBody == null ? "" : rawBody, headers, config, System.currentTimeMillis());
        if (!parsed.verified()) {
            log.warn("IM 卡片审批回调验签拦截: channelId={}, type={}, reason={}", channelId, type, parsed.reason());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(err(40100, parsed.reason()));
        }

        if (parsed.challengeOnly()) {
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(parsed.challengeResponseJson());
        }

        if (!channelService.isApproverAllowed(ch, parsed.externalUserId())) {
            log.warn("IM 卡片审批越权拦截（非白名单成员）: channelId={}, type={}, user={}",
                    channelId, type, parsed.externalUserId());
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(err(40300, "当前账号不在该渠道审批人白名单内，已拒绝"));
        }

        String approver = "im:" + ch.channelType() + ":" + parsed.externalUserId();
        try {
            HitlDecisionResult result = hitlActionService.decide(
                    parsed.ticketId(), parsed.actionId(), parsed.decision(), approver, parsed.comment());
            return ResponseEntity.ok(Result.ok(result));
        } catch (BizException ex) {
            if (ex.getErrorCode() == ErrorCode.HITL_ACTION_CONFLICT) {
                return ResponseEntity.status(HttpStatus.CONFLICT)
                        .body(Result.fail(ex.getErrorCode(), ex.getMessage()));
            }
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Result.fail(ex.getErrorCode(), ex.getMessage()));
        }
    }

    private static Result<Void> err(int code, String message) {
        return new Result<>(code, message, null, TraceContext.getTraceId(), System.currentTimeMillis());
    }

    private static Map<String, String> extractLowerHeaders(HttpServletRequest req) {
        Map<String, String> map = new LinkedHashMap<>();
        Enumeration<String> names = req.getHeaderNames();
        if (names != null) {
            while (names.hasMoreElements()) {
                String n = names.nextElement();
                map.put(n.toLowerCase(Locale.ROOT), req.getHeader(n));
            }
        }
        return map;
    }
}
