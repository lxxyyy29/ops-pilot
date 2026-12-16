package com.opspilot.controller;

import com.opspilot.common.model.Result;
import com.opspilot.integration.ragent.RagentMonitorService;
import com.opspilot.integration.ragent.RagentMonitorService.RagentDiagnosisResult;
import com.opspilot.integration.ragent.RagentMonitorService.RagentStatusSnapshot;
import com.opspilot.rag.ingest.SopIngestService.IngestResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 本地 Ragent 真实业务项目接入监控与一键巡检排障接口
 */
@RestController
@RequestMapping("/api/targets/ragent")
public class RagentMonitorController {

    private final RagentMonitorService ragentMonitorService;

    public RagentMonitorController(RagentMonitorService ragentMonitorService) {
        this.ragentMonitorService = ragentMonitorService;
    }

    @GetMapping("/status")
    public Result<RagentStatusSnapshot> status() {
        return Result.ok(ragentMonitorService.inspectStatus());
    }

    @PostMapping("/sops/seed")
    public Result<List<IngestResult>> seedSops() {
        return Result.ok(ragentMonitorService.seedRagentSops());
    }

    @PostMapping("/diagnose")
    public Result<RagentDiagnosisResult> diagnose() {
        return Result.ok(ragentMonitorService.diagnoseNow());
    }
}
