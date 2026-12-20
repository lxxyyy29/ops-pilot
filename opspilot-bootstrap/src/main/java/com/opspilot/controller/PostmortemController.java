package com.opspilot.controller;

import com.opspilot.common.model.Result;
import com.opspilot.notify.NotificationDispatchService;
import com.opspilot.notify.NotifyChannelModels.DeliveryResult;
import com.opspilot.service.PostmortemService;
import com.opspilot.service.PostmortemService.PostmortemReport;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * P1-1 一键复盘报告接口：
 * - GET /api/evidence/tickets/{ticketNo}/postmortem（VIEWER+ 只读，供前端下载与 MCP generate_postmortem 使用）
 * - POST /api/tickets/{ticketNo}/postmortem/push（ONCALL_SRE/ADMIN，将复盘摘要推送到已启用的 IM 通知渠道）
 */
@RestController
public class PostmortemController {

    private final PostmortemService postmortemService;
    private final NotificationDispatchService notificationDispatchService;

    public PostmortemController(
            PostmortemService postmortemService,
            NotificationDispatchService notificationDispatchService) {
        this.postmortemService = postmortemService;
        this.notificationDispatchService = notificationDispatchService;
    }

    @GetMapping("/api/evidence/tickets/{ticketNo}/postmortem")
    public Result<PostmortemReport> getPostmortem(@PathVariable String ticketNo) {
        return Result.ok(postmortemService.generate(ticketNo));
    }

    @PostMapping("/api/tickets/{ticketNo}/postmortem/push")
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<List<DeliveryResult>> pushPostmortem(@PathVariable String ticketNo) {
        PostmortemReport report = postmortemService.generate(ticketNo);
        return Result.ok(notificationDispatchService.pushPostmortem(report));
    }
}
