package com.opspilot.project;

import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.ProjectStatusSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 通用接入项目后台定时巡检调度器：
 * - 仅对 enabled=true 且 patrol_enabled=true 且到达 patrol_interval_sec 周期的项目执行轻探针
 * - 发现异常（overallStatus != HEALTHY）时生成确定性指纹 patrol:{projectKey}:{rootCauseHash}
 *   交由 Redis Lua + MySQL uk_active_fingerprint 收敛，同一持续故障只建 1 张工单绝不刷屏
 */
@Component
public class ProjectPatrolScheduler {

    private static final Logger log = LoggerFactory.getLogger(ProjectPatrolScheduler.class);

    private final TargetProjectService targetProjectService;
    private final ProjectDiagnosisTriggerService triggerService;
    private final boolean patrolSchedulerEnabled;
    private final ConcurrentHashMap<Long, Instant> lastPatrolAt = new ConcurrentHashMap<>();

    public ProjectPatrolScheduler(
            TargetProjectService targetProjectService,
            ProjectDiagnosisTriggerService triggerService,
            @Value("${opspilot.patrol.enabled:true}") boolean patrolSchedulerEnabled) {
        this.targetProjectService = targetProjectService;
        this.triggerService = triggerService;
        this.patrolSchedulerEnabled = patrolSchedulerEnabled;
    }

    public record PatrolOutcome(
            Long projectId,
            String projectKey,
            String overallStatus,
            boolean triggered,
            Long ticketId,
            String ticketNo,
            boolean deduplicated,
            int alertCount
    ) {
    }

    @Scheduled(fixedDelayString = "${opspilot.patrol.tick-ms:15000}")
    public void scheduledTick() {
        if (!patrolSchedulerEnabled) {
            return;
        }
        patrolDueProjects(true);
    }

    /**
     * 扫描所有开启定时巡检且已到期的项目并执行轻量探活与收敛建单
     */
    public List<PatrolOutcome> patrolDueProjects(boolean triggerInvestigateMq) {
        Instant now = Instant.now();
        List<ProjectProfileDto> projects;
        try {
            projects = targetProjectService.listProjects();
        } catch (Exception ex) {
            log.warn("定时巡检加载项目列表失败: {}", ex.getMessage());
            return List.of();
        }

        List<PatrolOutcome> outcomes = new ArrayList<>();
        for (ProjectProfileDto project : projects) {
            if (!project.enabled() || !project.patrolEnabled()) {
                continue;
            }
            int intervalSec = Math.max(15, project.patrolIntervalSec());
            Instant prev = lastPatrolAt.get(project.id());
            if (prev != null && Duration.between(prev, now).getSeconds() < intervalSec) {
                continue;
            }
            lastPatrolAt.put(project.id(), now);
            outcomes.add(patrolProjectInternal(project, triggerInvestigateMq));
        }
        return outcomes;
    }

    /**
     * 对指定项目立即执行一次定时巡检周期（便于集成测试与运维手动验证）
     */
    public PatrolOutcome patrolSingleProject(Long projectId, boolean triggerInvestigateMq) {
        ProjectProfileDto project = targetProjectService.getProject(projectId);
        if (!project.enabled() || !project.patrolEnabled()) {
            return new PatrolOutcome(project.id(), project.projectKey(), "SKIPPED_DISABLED", false, null, null, false, 0);
        }
        lastPatrolAt.put(project.id(), Instant.now());
        return patrolProjectInternal(project, triggerInvestigateMq);
    }

    public void resetPatrolClock(Long projectId) {
        if (projectId == null) {
            lastPatrolAt.clear();
        } else {
            lastPatrolAt.remove(projectId);
        }
    }

    private PatrolOutcome patrolProjectInternal(ProjectProfileDto project, boolean triggerInvestigateMq) {
        try {
            ProjectStatusSnapshot snapshot = targetProjectService.inspectProjectStatus(project.id());
            if ("HEALTHY".equalsIgnoreCase(snapshot.overallStatus()) || snapshot.totalCount() == 0) {
                return new PatrolOutcome(
                        project.id(), project.projectKey(), snapshot.overallStatus(),
                        false, null, null, false, 0);
            }

            CreateTicketResult created = triggerService.triggerPatrolDiagnosis(project, snapshot, triggerInvestigateMq);
            return new PatrolOutcome(
                    project.id(),
                    project.projectKey(),
                    snapshot.overallStatus(),
                    true,
                    created.ticket().getId(),
                    created.ticket().getTicketNo(),
                    created.deduplicated(),
                    created.ticket().getAlertCount() != null ? created.ticket().getAlertCount() : 1
            );
        } catch (Exception ex) {
            log.warn("后台定时巡检执行异常: projectKey={}, err={}", project.projectKey(), ex.getMessage());
            return new PatrolOutcome(project.id(), project.projectKey(), "ERROR", false, null, null, false, 0);
        }
    }
}
