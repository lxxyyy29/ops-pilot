package com.opspilot.controller;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.opspilot.agent.hitl.HitlActionService;
import com.opspilot.agent.hitl.HitlActionService.HitlDecisionResult;
import com.opspilot.alert.entity.OpsTicketAction;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.common.model.Result;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * HITL 零信任高危审批 REST 接口（严格对齐设计基线 §10.1）：
 * - 前端只允许提交 decision(APPROVE/REJECT) 与 reason；
 * - 即使攻击者在请求体中伪造 toolName / toolParams，也会被服务端彻底忽略，
 *   真正执行的工具与参数 100% 来自 MySQL ops_ticket_action 固化记录！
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
    public Result<HitlDecisionResult> decide(
            @PathVariable("id") Long ticketId,
            @PathVariable("actionId") Long actionId,
            @RequestHeader(value = "X-Operator", required = false, defaultValue = "oncall-sre") String operator,
            @Valid @RequestBody HitlDecisionRequest request) {
        HitlDecisionResult result = hitlActionService.decide(
                ticketId,
                actionId,
                request.decision(),
                operator,
                request.reason()
        );
        return Result.ok(result);
    }
}
