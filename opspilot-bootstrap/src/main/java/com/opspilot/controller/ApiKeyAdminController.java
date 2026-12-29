package com.opspilot.controller;

import com.opspilot.alert.entity.OpsApiAudit;
import com.opspilot.common.model.Result;
import com.opspilot.service.ApiKeyService;
import com.opspilot.service.ApiKeyService.ApiKeyView;
import com.opspilot.service.ApiKeyService.CreatedApiKeyView;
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
 * API Key 管理与调用审计查询（仅 ADMIN）。
 * 用于为外部 AI agent（MCP / 只读证据）或监控采集器签发可撤销凭证。
 */
@RestController
@RequestMapping("/api/admin/api-keys")
@PreAuthorize("hasRole('ADMIN')")
public class ApiKeyAdminController {

    private final ApiKeyService apiKeyService;

    public ApiKeyAdminController(ApiKeyService apiKeyService) {
        this.apiKeyService = apiKeyService;
    }

    public record CreateApiKeyRequest(String keyName, String role, Integer dailyQuota) {}

    public record UpdateQuotaRequest(Integer dailyQuota) {}

    @GetMapping
    public Result<List<ApiKeyView>> list() {
        return Result.ok(apiKeyService.listKeys());
    }

    @PostMapping
    public Result<CreatedApiKeyView> create(@RequestBody CreateApiKeyRequest req) {
        return Result.ok(apiKeyService.createKey(req.keyName(), req.role(), req.dailyQuota()));
    }

    @PutMapping("/{id}/quota")
    public Result<Map<String, Object>> updateQuota(
            @PathVariable Long id,
            @RequestBody UpdateQuotaRequest req) {
        int dailyQuota = apiKeyService.updateDailyQuota(id, req == null ? null : req.dailyQuota());
        return Result.ok(Map.of("id", id, "dailyQuota", dailyQuota));
    }

    @PutMapping("/{id}/enabled")
    public Result<Map<String, Object>> setEnabled(
            @PathVariable Long id,
            @RequestParam("enabled") boolean enabled) {
        apiKeyService.setEnabled(id, enabled);
        return Result.ok(Map.of("id", id, "enabled", enabled));
    }

    @DeleteMapping("/{id}")
    public Result<Map<String, Object>> delete(@PathVariable Long id) {
        apiKeyService.deleteKey(id);
        return Result.ok(Map.of("deleted", true, "id", id));
    }

    @GetMapping("/audit")
    public Result<List<OpsApiAudit>> audit(@RequestParam(defaultValue = "50") int limit) {
        return Result.ok(apiKeyService.recentAudit(limit));
    }
}
