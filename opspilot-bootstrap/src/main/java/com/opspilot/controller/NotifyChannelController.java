package com.opspilot.controller;

import com.opspilot.common.model.Result;
import com.opspilot.notify.NotificationDispatchService;
import com.opspilot.notify.NotifyChannelModels.ChannelTypeInfo;
import com.opspilot.notify.NotifyChannelModels.ChannelUpsertRequest;
import com.opspilot.notify.NotifyChannelModels.ChannelView;
import com.opspilot.notify.NotifyChannelModels.DeliveryRecord;
import com.opspilot.notify.NotifyChannelModels.DeliveryResult;
import com.opspilot.notify.NotifyChannelService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 多渠道通知管理与投递审计接口（仅 ADMIN）。
 * 用户可自由选择飞书 / 钉钉 / 企业微信 / Slack / 通用 Webhook，任意组合增删启停。
 */
@RestController
@RequestMapping("/api/admin/notify-channels")
@PreAuthorize("hasRole('ADMIN')")
public class NotifyChannelController {

    private final NotifyChannelService channelService;
    private final NotificationDispatchService dispatchService;

    public NotifyChannelController(
            NotifyChannelService channelService,
            NotificationDispatchService dispatchService) {
        this.channelService = channelService;
        this.dispatchService = dispatchService;
    }

    @GetMapping("/types")
    public Result<List<ChannelTypeInfo>> types() {
        return Result.ok(channelService.listSupportedTypes());
    }

    @GetMapping
    public Result<List<ChannelView>> list() {
        return Result.ok(channelService.listChannels());
    }

    @PostMapping
    public Result<ChannelView> create(@RequestBody ChannelUpsertRequest req) {
        return Result.ok(channelService.createChannel(req));
    }

    @PutMapping("/{id}")
    public Result<ChannelView> update(@PathVariable Long id, @RequestBody ChannelUpsertRequest req) {
        return Result.ok(channelService.updateChannel(id, req));
    }

    @PutMapping("/{id}/enabled")
    public Result<Map<String, Object>> setEnabled(
            @PathVariable Long id,
            @RequestParam("enabled") boolean enabled) {
        channelService.setEnabled(id, enabled);
        return Result.ok(Map.of("id", id, "enabled", enabled));
    }

    @DeleteMapping("/{id}")
    public Result<Map<String, Object>> delete(@PathVariable Long id) {
        channelService.deleteChannel(id);
        return Result.ok(Map.of("deleted", true, "id", id));
    }

    @PostMapping("/{id}/test")
    public Result<DeliveryResult> sendTest(@PathVariable Long id) {
        return Result.ok(dispatchService.sendTest(id));
    }

    @GetMapping("/deliveries")
    public Result<List<DeliveryRecord>> deliveries(
            @RequestParam(value = "channelId", required = false) Long channelId,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        return Result.ok(channelService.listDeliveries(channelId, limit));
    }
}
