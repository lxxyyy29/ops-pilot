package com.opspilot.controller;

import com.opspilot.common.enums.Severity;
import com.opspilot.common.model.Result;
import com.opspilot.common.spi.ProjectProbePort;
import com.opspilot.common.spi.ProjectProbePort.ContainerRuntimeInfo;
import com.opspilot.common.spi.ProjectProbePort.GitCommitSummary;
import com.opspilot.common.spi.ProjectProbePort.RootExceptionEvidence;
import com.opspilot.common.spi.ProjectProbePort.RuntimeMetricsEvidence;
import com.opspilot.common.spi.ProjectProbePort.SourceSnippetEvidence;
import com.opspilot.project.ProjectAutoDiscoveryService;
import com.opspilot.project.ProjectDiagnosisTriggerService;
import com.opspilot.project.ProjectDiagnosisTriggerService.ProjectDiagnoseResult;
import com.opspilot.project.ProjectOnboardingService;
import com.opspilot.project.TargetProjectModels.DiscoverDraftResponse;
import com.opspilot.project.TargetProjectModels.DiscoverRequest;
import com.opspilot.project.TargetProjectModels.LocalDiscoveryResponse;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.ProjectStatusSnapshot;
import com.opspilot.project.TargetProjectModels.ProjectUpsertRequest;
import com.opspilot.project.TargetProjectModels.UrlProbeRequest;
import com.opspilot.project.TargetProjectModels.UrlProbeResponse;
import com.opspilot.project.TargetProjectService;
import jakarta.validation.Valid;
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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用接入项目档案管理、目录自动发现、依赖拓扑探活与深度只读下钻 REST 接口
 */
@RestController
@RequestMapping("/api/projects")
public class TargetProjectController {

    private final TargetProjectService targetProjectService;
    private final ProjectAutoDiscoveryService autoDiscoveryService;
    private final ProjectOnboardingService onboardingService;
    private final ProjectProbePort projectProbePort;
    private final ProjectDiagnosisTriggerService diagnosisTriggerService;

    public TargetProjectController(
            TargetProjectService targetProjectService,
            ProjectAutoDiscoveryService autoDiscoveryService,
            ProjectOnboardingService onboardingService,
            ProjectProbePort projectProbePort,
            ProjectDiagnosisTriggerService diagnosisTriggerService) {
        this.targetProjectService = targetProjectService;
        this.autoDiscoveryService = autoDiscoveryService;
        this.onboardingService = onboardingService;
        this.projectProbePort = projectProbePort;
        this.diagnosisTriggerService = diagnosisTriggerService;
    }

    public record ProjectDiagnoseRequest(
            Severity severity,
            String reason,
            Boolean sync,
            Boolean autoInvestigate
    ) {
    }

    @GetMapping
    public Result<List<ProjectProfileDto>> list() {
        return Result.ok(targetProjectService.listProjects());
    }

    @GetMapping("/{id}")
    public Result<ProjectProfileDto> getById(@PathVariable Long id) {
        return Result.ok(targetProjectService.getProject(id));
    }

    @PostMapping("/discover")
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<DiscoverDraftResponse> discover(@Valid @RequestBody DiscoverRequest request) {
        return Result.ok(autoDiscoveryService.discover(request.repoRoot()));
    }

    @GetMapping("/discover-local")
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<LocalDiscoveryResponse> discoverLocal() {
        return Result.ok(onboardingService.discoverLocal());
    }

    @PostMapping("/probe-url")
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<UrlProbeResponse> probeUrl(@Valid @RequestBody UrlProbeRequest request) {
        return Result.ok(onboardingService.probeUrl(request.url()));
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<ProjectProfileDto> create(@Valid @RequestBody ProjectUpsertRequest request) {
        return Result.ok(targetProjectService.createProject(request));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<ProjectProfileDto> update(
            @PathVariable Long id,
            @Valid @RequestBody ProjectUpsertRequest request) {
        return Result.ok(targetProjectService.updateProject(id, request));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Map<String, Object>> delete(@PathVariable Long id) {
        targetProjectService.deleteProject(id);
        return Result.ok(Map.of("deleted", true, "id", id));
    }

    @GetMapping("/{id}/status")
    public Result<ProjectStatusSnapshot> status(@PathVariable Long id) {
        return Result.ok(targetProjectService.inspectProjectStatus(id));
    }

    /**
     * 深度只读下钻视图：一次性返回拓扑归约 + Docker 容器退出码/OOM 状态 + 去噪后的多语言根异常 + 近期 Git 提交 + 运行态指标
     */
    @GetMapping("/{id}/deep-status")
    public Result<Map<String, Object>> deepStatus(@PathVariable Long id) {
        ProjectStatusSnapshot topology = targetProjectService.inspectProjectStatus(id);
        List<ContainerRuntimeInfo> containers = projectProbePort.inspectProjectContainers(id, 15);
        List<RootExceptionEvidence> rootExceptions = projectProbePort.extractProjectRootExceptions(id, 8);
        List<GitCommitSummary> recentCommits = projectProbePort.inspectProjectRecentGitChanges(id, 5);
        RuntimeMetricsEvidence metrics = projectProbePort.probeProjectRuntimeMetrics(id);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("topology", topology);
        payload.put("containers", containers);
        payload.put("rootExceptions", rootExceptions);
        payload.put("recentCommits", recentCommits);
        payload.put("runtimeMetrics", metrics);
        return Result.ok(payload);
    }

    /**
     * 控制台一键深度诊断：创建关联 target_project_id 的真实 OpsTicket 并交由 InvestigationOrchestrator 执行深度故障锁定
     */
    @PostMapping("/{id}/diagnose")
    @PreAuthorize("hasAnyRole('ONCALL_SRE', 'ADMIN')")
    public Result<ProjectDiagnoseResult> diagnose(
            @PathVariable Long id,
            @RequestBody(required = false) ProjectDiagnoseRequest request) {
        Severity severity = request != null ? request.severity() : null;
        String reason = request != null ? request.reason() : null;
        boolean sync = request != null && Boolean.TRUE.equals(request.sync());
        boolean autoInvestigate = request == null || !Boolean.FALSE.equals(request.autoInvestigate());
        return Result.ok(diagnosisTriggerService.triggerManualDiagnosis(id, severity, reason, sync, autoInvestigate));
    }

    /**
     * 按需只读查看脱敏后的源码/配置最小窗口（目标行前后 25 行）
     */
    @GetMapping("/{id}/source")
    public Result<SourceSnippetEvidence> readSourceSnippet(
            @PathVariable Long id,
            @RequestParam("path") String relativePath,
            @RequestParam(value = "line", required = false) Integer focusLine,
            @RequestParam(value = "radius", defaultValue = "25") int radiusLines) {
        return Result.ok(projectProbePort.readProjectSourceOrConfig(id, relativePath, focusLine, radiusLines));
    }
}
