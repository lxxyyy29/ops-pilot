package com.opspilot.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.model.Result;
import com.opspilot.service.ActionItemService;
import com.opspilot.service.ActionItemService.ActionItemView;
import com.opspilot.service.ActionItemService.FromPostmortemResult;
import com.opspilot.service.ActionItemService.PatchActionItemCommand;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * 复盘行动项跟踪接口（v1.15.0）：
 * - GET /api/tickets/{ticketNo}/action-items（VIEWER+）
 * - POST /api/tickets/{ticketNo}/action-items（ONCALL_SRE/ADMIN）
 * - POST /api/tickets/{ticketNo}/action-items/from-postmortem（ONCALL_SRE/ADMIN）
 * - PATCH /api/action-items/{id}（ONCALL_SRE/ADMIN）
 */
@RestController
public class ActionItemController {

    private final ActionItemService actionItemService;

    public ActionItemController(ActionItemService actionItemService) {
        this.actionItemService = actionItemService;
    }

    @GetMapping("/api/tickets/{ticketNo}/action-items")
    public Result<List<ActionItemView>> listActionItems(@PathVariable String ticketNo) {
        return Result.ok(actionItemService.listByTicketNo(ticketNo));
    }

    @PostMapping("/api/tickets/{ticketNo}/action-items")
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<ActionItemView> createActionItem(
            @PathVariable String ticketNo,
            @RequestBody(required = false) JsonNode body) {
        String title = readOptionalText(body, "title");
        String owner = readOptionalText(body, "owner");
        LocalDate dueDate = parseOptionalDate(body, "dueDate");
        return Result.ok(actionItemService.createManual(ticketNo, title, owner, dueDate));
    }

    @PostMapping("/api/tickets/{ticketNo}/action-items/from-postmortem")
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<FromPostmortemResult> generateFromPostmortem(@PathVariable String ticketNo) {
        return Result.ok(actionItemService.importFromPostmortem(ticketNo));
    }

    @PatchMapping("/api/action-items/{id}")
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<ActionItemView> patchActionItem(
            @PathVariable Long id,
            @RequestBody(required = false) JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "请求体必须是 JSON 对象");
        }
        String status = body.has("status") && !body.get("status").isNull()
                ? readRequiredTextNode(body.get("status"), "状态格式不合法")
                : null;
        boolean ownerPresent = body.has("owner");
        String owner = ownerPresent && !body.get("owner").isNull()
                ? readRequiredTextNode(body.get("owner"), "负责人格式不合法")
                : null;
        boolean dueDatePresent = body.has("dueDate");
        LocalDate dueDate = dueDatePresent ? parseOptionalDate(body, "dueDate") : null;
        return Result.ok(actionItemService.updateItem(
                id, new PatchActionItemCommand(status, ownerPresent, owner, dueDatePresent, dueDate)));
    }

    private static String readOptionalText(JsonNode body, String field) {
        if (body == null || !body.has(field) || body.get(field).isNull()) {
            return null;
        }
        return readRequiredTextNode(body.get(field), field + " 格式不合法");
    }

    private static String readRequiredTextNode(JsonNode node, String errorMsg) {
        if (!node.isTextual()) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, errorMsg);
        }
        return node.asText();
    }

    private static LocalDate parseOptionalDate(JsonNode body, String field) {
        if (body == null || !body.has(field) || body.get(field).isNull()) {
            return null;
        }
        JsonNode node = body.get(field);
        if (!node.isTextual()) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "期限格式应为 YYYY-MM-DD");
        }
        String raw = node.asText().trim();
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException ex) {
            throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD, "期限格式应为 YYYY-MM-DD");
        }
    }
}
