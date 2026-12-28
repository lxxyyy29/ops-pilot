package com.opspilot.controller;

import com.opspilot.alert.entity.OpsSignal;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.model.Result;
import com.opspilot.common.spi.SignalAdapter;
import com.opspilot.common.spi.UniversalSignal;
import com.opspilot.service.SignalIngestService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 通用接入：POST /api/ingest/{source} 归一并落库进证据链，返回信号 ID、指纹与关联工单 ID。 */
@RestController
@RequestMapping("/api/ingest")
public class GenericIngestController {

    private final Map<String, SignalAdapter> adapters;
    private final SignalIngestService service;

    public GenericIngestController(List<SignalAdapter> adapters, SignalIngestService service) {
        this.adapters = adapters.stream()
                .collect(Collectors.toMap(SignalAdapter::source, Function.identity()));
        this.service = service;
    }

    public record IngestResult(int accepted, List<Long> signalIds, List<String> fingerprints, List<Long> ticketIds) {}

    /** 列出当前已注册的语言无关接入适配器标识。 */
    @GetMapping("/sources")
    public Result<List<String>> sources() {
        return Result.ok(adapters.keySet().stream().sorted().toList());
    }

    public Result<IngestResult> ingest(String source, String payload) {
        return ingest(source, null, payload);
    }

    @PostMapping("/{source}")
    public Result<IngestResult> ingest(
            @PathVariable String source,
            @RequestParam(value = "service", required = false) String defaultService,
            @RequestBody String payload) {
        SignalAdapter a = adapters.get(source);
        if (a == null) {
            throw new BizException(
                    ErrorCode.INVALID_ALERT_PAYLOAD,
                    "不支持的接入格式: " + source + "，可用: " + adapters.keySet().stream().sorted().toList());
        }
        String fallback = (defaultService != null && !defaultService.isBlank()) ? defaultService.trim() : null;
        List<UniversalSignal> parsed = a.parse(payload).stream()
                .map(s -> (fallback != null && (s.serviceName() == null || s.serviceName().isBlank() || "unknown".equals(s.serviceName())))
                        ? new UniversalSignal(s.source(), fallback, s.severity(), s.message(), s.timestamp(), s.attributes())
                        : s)
                .toList();
        List<OpsSignal> saved = service.persist(parsed);
        return Result.ok(new IngestResult(
                saved.size(),
                saved.stream().map(OpsSignal::getId).toList(),
                saved.stream().map(OpsSignal::getFingerprint).distinct().toList(),
                saved.stream().map(OpsSignal::getTicketId).filter(Objects::nonNull).distinct().toList()));
    }

    /** 历史未关联 ERROR/FATAL 信号回填（同服务唯一活跃工单才挂）。精确路径优先于 /{source}。 */
    @PostMapping("/backfill")
    public Result<SignalIngestService.BackfillResult> backfill(@RequestParam(defaultValue = "100") int limit) {
        return Result.ok(service.backfillUnlinked(limit));
    }

    @GetMapping("/signals")
    public Result<List<OpsSignal>> recent(
            @RequestParam(value = "service", required = false) String serviceName,
            @RequestParam(value = "unlinkedOnly", defaultValue = "false") boolean unlinkedOnly,
            @RequestParam(value = "includeDemo", defaultValue = "false") boolean includeDemo,
            @RequestParam(defaultValue = "50") int limit) {
        return Result.ok(service.recent(serviceName, unlinkedOnly, includeDemo, limit));
    }
}
