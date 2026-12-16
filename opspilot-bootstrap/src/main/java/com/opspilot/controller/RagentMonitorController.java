package com.opspilot.controller;

import com.opspilot.common.enums.Severity;
import com.opspilot.common.model.Result;
import com.opspilot.project.ProjectDiagnosisTriggerService;
import com.opspilot.project.ProjectDiagnosisTriggerService.ProjectDiagnoseResult;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.ProjectStatusSnapshot;
import com.opspilot.project.TargetProjectService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 历史兼容薄代理接口（原硬编码 RagentMonitorService 已下线清理）：
 * 全部请求统一委托至通用接入项目引擎的默认预置档案 {@code ragent-local}。
 */
@RestController
@RequestMapping("/api/targets/ragent")
public class RagentMonitorController {

    private static final String DEFAULT_RAGENT_KEY = "ragent-local";

    private final TargetProjectService targetProjectService;
    private final ProjectDiagnosisTriggerService diagnosisTriggerService;

    public RagentMonitorController(
            TargetProjectService targetProjectService,
            ProjectDiagnosisTriggerService diagnosisTriggerService) {
        this.targetProjectService = targetProjectService;
        this.diagnosisTriggerService = diagnosisTriggerService;
    }

    @GetMapping("/status")
    public Result<ProjectStatusSnapshot> status() {
        ProjectProfileDto ragent = targetProjectService.getProjectByKey(DEFAULT_RAGENT_KEY);
        return Result.ok(targetProjectService.inspectProjectStatus(ragent.id()));
    }

    @PostMapping("/diagnose")
    public Result<ProjectDiagnoseResult> diagnose() {
        ProjectProfileDto ragent = targetProjectService.getProjectByKey(DEFAULT_RAGENT_KEY);
        return Result.ok(diagnosisTriggerService.triggerManualDiagnosis(
                ragent.id(), Severity.P1, "通过旧兼容接口触发 ragent-local 深度诊断", false, true));
    }
}
