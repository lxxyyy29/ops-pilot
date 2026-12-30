package com.opspilot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.orchestrator.InvestigationOrchestrator;
import com.opspilot.alert.entity.OpsTargetProject;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.mapper.OpsTargetProjectMapper;
import com.opspilot.alert.mapper.OpsTicketMapper;
import com.opspilot.alert.service.AlertIngestService;
import com.opspilot.alert.service.TicketStateMachineService.CreateTicketResult;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.project.ProjectDiagnosisTriggerService;
import com.opspilot.project.TargetProjectModels.ComponentHealthStatus;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.ProjectStatusSnapshot;
import com.opspilot.project.TargetProjectService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class StandaloneDefaultsAndPatrolTest {

    @Test
    void standaloneConfigEnablesPatrolSchedulerByDefault() throws Exception {
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("application-standalone.yml")) {
            assertNotNull(in, "application-standalone.yml should be on classpath");
            String yml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(yml.contains("enabled: ${OPSPILOT_PATROL_ENABLED:true}"),
                    "standalone patrol scheduler must default to true: " + yml);
            assertTrue(yml.contains("enabled: true"), "standalone.enabled must stay true");
        }
    }

    @Test
    void targetProjectServiceSkipsAuthorPresetWhenStandaloneEnabled() {
        OpsTargetProjectMapper mapper = mock(OpsTargetProjectMapper.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), anyString(), anyString())).thenReturn(1);

        TargetProjectService standaloneSvc = new TargetProjectService(
                mapper, jdbc, null, null, new ObjectMapper(), null, null, "", true);
        standaloneSvc.initializeSchemaAndDefaultProfiles();

        verify(mapper, never()).selectByProjectKey(anyString());
        verify(mapper, never()).insert(any(OpsTargetProject.class));

        TargetProjectService dockerSvc = new TargetProjectService(
                mapper, jdbc, null, null, new ObjectMapper(), null, null, "", false);
        dockerSvc.initializeSchemaAndDefaultProfiles();

        verify(mapper, atLeastOnce()).selectByProjectKey("ragent-local");
        verify(mapper, times(1)).insert(any(OpsTargetProject.class));
    }

    @Test
    void patrolDispatchesAsyncInvestigationWhenMqDisabledAndNewTicketCreated() {
        AlertIngestService ingest = mock(AlertIngestService.class);
        OpsTicketMapper ticketMapper = mock(OpsTicketMapper.class);
        InvestigationOrchestrator orchestrator = mock(InvestigationOrchestrator.class);

        OpsTicket newTicket = new OpsTicket();
        newTicket.setId(42L);
        newTicket.setTicketNo("OPS-PATROL-42");
        newTicket.setAlertCount(1);

        when(ingest.ingestAlert(anyString(), anyString(), any(FaultDomain.class), any(Severity.class),
                anyString(), eq(false), eq(7L)))
                .thenReturn(new CreateTicketResult(newTicket, false))
                .thenReturn(new CreateTicketResult(newTicket, true));

        ProjectDiagnosisTriggerService svc = new ProjectDiagnosisTriggerService(
                null, ingest, ticketMapper, orchestrator, new ObjectMapper(), false);

        ProjectProfileDto profile = new ProjectProfileDto(
                7L, "demo-local", "本地服务", "PYTHON", "NONE", null, null, "main", null,
                List.of(), List.of(), null, true, 60, List.of(), true, false, null, null, null);
        ComponentHealthStatus downNode = new ComponentHealthStatus(
                "primary", "本地服务", "APP", "HTTP", "http://127.0.0.1:9999/health",
                null, false, 100L, "连接被拒绝", List.of(), "ROOT_CAUSE_CANDIDATE", List.of(), null);
        ProjectStatusSnapshot snapshot = new ProjectStatusSnapshot(
                7L, "demo-local", "本地服务", "PYTHON", "NONE", "DOWN", 0, 1, null,
                List.of(downNode), List.of(downNode), List.of());

        svc.triggerPatrolDiagnosis(profile, snapshot, true);
        verify(orchestrator, times(1)).investigateAsync(42L);

        // 去重命中的重复巡检不重复触发异步排障
        svc.triggerPatrolDiagnosis(profile, snapshot, true);
        verify(orchestrator, times(1)).investigateAsync(42L);

        // triggerInvestigateMq=false（如集成测试）时不自动派发
        svc.triggerPatrolDiagnosis(profile, snapshot, false);
        verify(orchestrator, times(1)).investigateAsync(42L);
    }
}
