package com.opspilot.controller;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.opspilot.agent.hitl.HitlActionService;
import com.opspilot.agent.hitl.HitlActionService.HitlDecisionResult;
import com.opspilot.alert.entity.OpsTicketAction;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.common.model.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * HITL 零信任高危审批 REST 接口（Phase 1 安全加固）：
 * - 审批人身份 100% 取自已验签 JWT 的 SecurityContext，不再信任请求头 X-Operator；
 * - 仅允许 ONCALL_SRE / ADMIN 执行决策；
 * - 前端只允许提交 decision(APPROVE/REJECT) 与 reason，忽略任何伪造的工具与参数字段。
 */
@RestController
@RequestMapping("/api/tickets/{id}/actions")
public class HitlApprovalController {

    private final HitlActionService hitlActionService;
    private final TicketStateMachineService ticketService;

    public HitlApprovalController(
            HitlActionService hitlActionService,
            TicketStateMachineService ticketService) {
        this.hitlActionService = hitlActionService;
        this.ticketService = ticketService;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record HitlDecisionRequest(
            @NotBlank(message = "decision 不能为空（APPROVE 或 REJECT）") String decision,
            String reason
    ) {
    }

    @GetMapping
    public Result<List<OpsTicketAction>> listActions(@PathVariable("id") Long ticketId) {
        ticketService.getById(ticketId);
        return Result.ok(hitlActionService.listActionsByTicket(ticketId));
    }

    @PostMapping("/{actionId}/decision")
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<HitlDecisionResult> decide(
            @PathVariable("id") Long ticketId,
            @PathVariable("actionId") Long actionId,
            Authentication authentication,
            @Valid @RequestBody HitlDecisionRequest request) {
        String verifiedOperator = authentication.getName();
        HitlDecisionResult result = hitlActionService.decide(
                ticketId,
                actionId,
                request.decision(),
                verifiedOperator,
                request.reason()
        );
        return Result.ok(result);
    }
}
