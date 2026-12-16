package com.opspilot.project.probe;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.interceptor.EvidenceAutoRecordInterceptor;
import com.opspilot.agent.interceptor.ToolCallChain;
import com.opspilot.agent.interceptor.ToolCallContext;
import com.opspilot.agent.interceptor.ToolDomainPermissionInterceptor;
import com.opspilot.agent.interceptor.ToolExecutionOutcome;
import com.opspilot.agent.interceptor.ToolLoopDetector;
import com.opspilot.agent.llm.LlmClient.ToolCallRequest;
import com.opspilot.agent.runtime.AgentRuntime.AgentContext;
import com.opspilot.agent.runtime.AgentRuntime.AgentSpec;
import com.opspilot.agent.toolkit.EvidenceLedger;
import com.opspilot.agent.toolkit.ReadOnlyToolkitRegistry;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.Severity;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工单 02 集成测试：
 * 验证 6 大通用深度探针已注册进 ReadOnlyToolkitRegistry，并通过双切面洋葱拦截链自动写入 EvidenceLedger ([EV-1])。
 */
@SpringBootTest(properties = "opspilot.mq.consumers.enabled=false")
class ProjectToolsOnionIntegrationTest {

    @Autowired
    private ReadOnlyToolkitRegistry toolkitRegistry;

    @Autowired
    private TargetProjectService targetProjectService;

    @Autowired
    private ToolDomainPermissionInterceptor permissionInterceptor;

    @Autowired
    private EvidenceAutoRecordInterceptor evidenceInterceptor;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void shouldRegisterAllSixProjectProbesAndRecordEvidenceViaOnionInterceptors() throws Exception {
        List<ToolDefinition> projectTools = toolkitRegistry.projectTools();
        assertThat(projectTools).extracting(ToolDefinition::name)
                .contains(
                        "probeProjectTopology",
                        "inspectProjectContainers",
                        "extractProjectRootExceptions",
                        "readProjectSourceOrConfig",
                        "inspectProjectRecentGitChanges",
                        "probeProjectRuntimeMetrics"
                );

        ProjectProfileDto ragent = targetProjectService.getProjectByKey("ragent-local");
        ToolDefinition topoTool = projectTools.stream()
                .filter(t -> "probeProjectTopology".equals(t.name()))
                .findFirst()
                .orElseThrow();

        Map<String, ToolDefinition> allowedMap = projectTools.stream()
                .collect(Collectors.toMap(ToolDefinition::name, t -> t, (a, b) -> a));

        EvidenceLedger ledger = new EvidenceLedger();
        AgentSpec spec = new AgentSpec("Project-Investigator", "sys", 4, FaultDomain.UNKNOWN);
        AgentContext agentContext = new AgentContext(1L, "OPS-TEST-02", "trace-02",
                FaultDomain.UNKNOWN, Severity.P1, "diagnose project", ledger);

        String argsJson = "{\"projectId\":" + ragent.id() + "}";
        JsonNode parsedArgs = objectMapper.readTree(argsJson);
        ToolCallRequest request = new ToolCallRequest("tc_proj_1", topoTool.name(), argsJson);

        ToolCallContext toolContext = new ToolCallContext(
                spec,
                agentContext,
                1,
                request,
                allowedMap,
                topoTool,
                parsedArgs,
                new ToolLoopDetector()
        );

        ToolCallChain terminal = ctx -> {
            Object res = ctx.getToolDefinition().executor().apply(ctx.getParsedArguments());
            try {
                return ToolExecutionOutcome.ok(ctx.getToolDefinition().name(), null, res, objectMapper.writeValueAsString(res));
            } catch (Exception ex) {
                return ToolExecutionOutcome.error(ctx.getToolDefinition().name(), ex.getMessage(), "{}");
            }
        };
        ToolCallChain chain = ctx -> permissionInterceptor.intercept(ctx,
                c2 -> evidenceInterceptor.intercept(c2, terminal));

        ToolExecutionOutcome outcome = chain.proceed(toolContext);
        assertThat(outcome.success()).isTrue();
        assertThat(outcome.evidenceId()).isEqualTo("EV-1");
        assertThat(ledger.size()).isEqualTo(1);
        assertThat(ledger.allIds()).containsExactly("EV-1");
    }
}
