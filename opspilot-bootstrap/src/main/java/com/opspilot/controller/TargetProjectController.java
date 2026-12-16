package com.opspilot.controller;

import com.opspilot.common.model.Result;
import com.opspilot.project.ProjectAutoDiscoveryService;
import com.opspilot.project.TargetProjectModels.DiscoverDraftResponse;
import com.opspilot.project.TargetProjectModels.DiscoverRequest;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.ProjectStatusSnapshot;
import com.opspilot.project.TargetProjectModels.ProjectUpsertRequest;
import com.opspilot.project.TargetProjectService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 通用接入项目档案管理、目录自动发现与依赖拓扑探活 REST 接口
 */
@RestController
@RequestMapping("/api/projects")
public class TargetProjectController {

    private final TargetProjectService targetProjectService;
    private final ProjectAutoDiscoveryService autoDiscoveryService;

    public TargetProjectController(
            TargetProjectService targetProjectService,
            ProjectAutoDiscoveryService autoDiscoveryService) {
        this.targetProjectService = targetProjectService;
        this.autoDiscoveryService = autoDiscoveryService;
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
    public Result<DiscoverDraftResponse> discover(@Valid @RequestBody DiscoverRequest request) {
        return Result.ok(autoDiscoveryService.discover(request.repoRoot()));
    }

    @PostMapping
    public Result<ProjectProfileDto> create(@Valid @RequestBody ProjectUpsertRequest request) {
        return Result.ok(targetProjectService.createProject(request));
    }

    @PutMapping("/{id}")
    public Result<ProjectProfileDto> update(
            @PathVariable Long id,
            @Valid @RequestBody ProjectUpsertRequest request) {
        return Result.ok(targetProjectService.updateProject(id, request));
    }

    @DeleteMapping("/{id}")
    public Result<Map<String, Object>> delete(@PathVariable Long id) {
        targetProjectService.deleteProject(id);
        return Result.ok(Map.of("deleted", true, "id", id));
    }

    @GetMapping("/{id}/status")
    public Result<ProjectStatusSnapshot> status(@PathVariable Long id) {
        return Result.ok(targetProjectService.inspectProjectStatus(id));
    }
}
