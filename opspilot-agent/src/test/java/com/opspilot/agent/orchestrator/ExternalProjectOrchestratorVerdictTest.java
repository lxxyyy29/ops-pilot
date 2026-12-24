package com.opspilot.agent.orchestrator;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.governance.DeterministicRuleFallbackEngine;
import com.opspilot.agent.llm.LlmClient;
import com.opspilot.agent.runtime.LightweightAgentRuntime;
import com.opspilot.agent.toolkit.ReadOnlyToolkitRegistry;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.alert.service.TicketStateMachineService;
import com.opspilot.alert.service.TicketStateMachineService.TransitionPatch;
import com.opspilot.common.enums.DiagnosisMode;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.enums.TicketStatus;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.model.RcaVerdict;
import com.opspilot.common.spi.ProjectProbePort;
import com.opspilot.common.spi.TargetProbePort;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 工单 03 核心编排单测：
 * 1. 验证外部项目进入 InvestigationOrchestrator 后受完整洋葱拦截链与 [EV-x] 证据防线保护（拦截无证据猜测与伪造 EV-99），
 *    并持久化结构化 RcaVerdict。
 * 2. 验证 LLM 熔断（OPEN）与未配置 API Key 时，确定性规则引擎基于拓扑/容器/4 语言根异常/脱敏源码优雅降级产出 DEGRADED_DONE + RcaVerdict。
 */
class ExternalProjectOrchestratorVerdictTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void shouldEnforceEvidenceGuardAndPersistStructuredVerdictOnAiPath() throws Exception {
        TicketStateMachineService ticketService = mock(TicketStateMachineService.class);
        TargetProbePort simProbePort = mock(TargetProbePort.class);
        ProjectProbePort projectProbePort = mockProjectProbePort();

        OpsTicket ticket = buildExternalTicket(101L, 9L, "demo-shop");
        when(ticketService.getById(101L)).thenReturn(ticket);
        when(ticketService.transition(eq(101L), eq(TicketStatus.PENDING), eq(TicketStatus.INVESTIGATING), any()))
                .thenReturn(ticket);
        when(ticketService.transition(eq(101L), eq(TicketStatus.INVESTIGATING), eq(TicketStatus.RESOLVED), any()))
                .thenAnswer(inv -> {
                    TransitionPatch patch = inv.getArgument(3);
                    ticket.setStatus(TicketStatus.RESOLVED.name());
                    ticket.setRcaSummary(patch.rcaSummary());
                    ticket.setRcaVerdictJson(patch.rcaVerdictJson());
                    ticket.setEvidenceSnapshot(patch.evidenceSnapshot());
                    return ticket;
                });

        AtomicInteger callSeq = new AtomicInteger(0);
        LlmClient scriptedLlm = (messages, tools) -> switch (callSeq.incrementAndGet()) {
            // Step 1: 故意在未调用任何工具时盲猜 -> 必被 EvidenceGuard 拦截打回
            case 1 -> new LlmClient.LlmResponse("我猜是数据库挂了。", List.of(), 50, 20, 12);
            // Step 2: 乖乖调用 3 个通用只读深度探针
            case 2 -> new LlmClient.LlmResponse("开始下钻取证", List.of(
                    new LlmClient.ToolCallRequest("tc1", "probeProjectTopology", "{\"projectId\":9}"),
                    new LlmClient.ToolCallRequest("tc2", "extractProjectRootExceptions", "{\"projectId\":9,\"maxBlocks\":5}"),
                    new LlmClient.ToolCallRequest("tc3", "readProjectSourceOrConfig",
                            "{\"projectId\":9,\"relativePath\":\"com/acme/OrderService.java\",\"focusLine\":42,\"radiusLines\":25}")
            ), 80, 40, 15);
            // Step 3: 故意伪造不存在的 [EV-99] -> 必被 EvidenceGuard 拦截打回
            case 3 -> new LlmClient.LlmResponse("根据 [EV-99] 判定是代码空指针。", List.of(), 90, 30, 11);
            // Step 4: 引用真实 [EV-1][EV-2][EV-3] 并输出标准 RcaVerdict JSON
            default -> new LlmClient.LlmResponse("""
                    【故障锁定分析报告】
                    经现场拓扑 [EV-1]、根异常栈 [EV-2] 与脱敏源码 [EV-3] 核查，已锁定 OrderService.java:42 空指针缺陷。
                    ```json
                    {
                      "lockLevel": "CODE_LINE",
                      "confidence": "HIGH",
                      "primaryRootCause": {
                        "target": "com/acme/OrderService.java:42",
                        "summary": "订单创建未校验空对象导致 NullPointerException，依据 [EV-2] 与 [EV-3]。",
                        "evidenceIds": ["EV-2", "EV-3", "EV-99"]
                      },
                      "cascadingImpacts": ["网关订单接口 500 报错"],
                      "codeOrConfigLocation": {
                        "language": "JAVA",
                        "file": "com/acme/OrderService.java",
                        "line": 42,
                        "snippet": null
                      },
                      "recommendedAction": {
                        "type": "CODE_FIX",
                        "summary": "在 OrderService.java:42 前增加空对象判空与兜底返回。"
                      }
                    }
                    ```
                    """, List.of(), 120, 90, 18);
        };

        ReadOnlyToolkitRegistry registry = new ReadOnlyToolkitRegistry(simProbePort, null, projectProbePort);
        LightweightAgentRuntime runtime = new LightweightAgentRuntime(scriptedLlm, objectMapper, null);
        RcaVerdictSynthesizer synthesizer = new RcaVerdictSynthesizer(objectMapper);
        DeterministicRuleFallbackEngine fallback = new DeterministicRuleFallbackEngine(
                simProbePort, objectMapper, null, null, projectProbePort, synthesizer);

        InvestigationOrchestrator orchestrator = new InvestigationOrchestrator(
                ticketService, runtime, registry, null, null, fallback, null, null, null, null,
                synthesizer, Runnable::run, 5000L);

        OpsTicket resolved = orchestrator.investigateSync(101L);

        assertThat(callSeq.get()).isEqualTo(4); // 两次违规均被证据防线打回，最终第 4 步合规通过
        assertThat(resolved.getStatus()).isEqualTo(TicketStatus.RESOLVED.name());
        assertThat(resolved.getRcaVerdictJson()).isNotBlank();

        RcaVerdict verdict = objectMapper.readValue(resolved.getRcaVerdictJson(), RcaVerdict.class);
        assertThat(verdict.lockLevel()).isEqualTo(RcaVerdict.LEVEL_CODE_LINE);
        assertThat(verdict.confidence()).isEqualTo(RcaVerdict.CONF_HIGH);
        assertThat(verdict.primaryRootCause().target()).isEqualTo("com/acme/OrderService.java:42");
        // 伪造的 EV-99 必须被 RcaVerdictSynthesizer 过滤掉，只留真实台账 ID
        assertThat(verdict.primaryRootCause().evidenceIds()).containsExactly("EV-2", "EV-3");
        // snippet 为 null 时应自动从 EV-3 脱敏代码窗口补全
        assertThat(verdict.codeOrConfigLocation()).isNotNull();
        assertThat(verdict.codeOrConfigLocation().snippet()).contains("***REDACTED***");
        assertThat(verdict.recommendedAction().type()).isEqualTo(RcaVerdict.ACTION_CODE_FIX);
    }

    @Test
    void shouldGracefullyDegradeToStructuredVerdictWhenApiKeyMissingOrCircuitOpen() throws Exception {
        verifyDegradedFallback(new BizException(ErrorCode.LLM_CALL_FAILED, "OPSPILOT_LLM_API_KEY 未配置，无法调用大模型"));
        verifyDegradedFallback(new BizException(ErrorCode.LLM_CALL_FAILED, "LLM 返回非 200 状态码: HTTP 401"));
        verifyDegradedFallback(new BizException(ErrorCode.LLM_CIRCUIT_OPEN, "LLM 熔断器处于 OPEN 态"));
    }

    private void verifyDegradedFallback(BizException llmError) throws Exception {
        TicketStateMachineService ticketService = mock(TicketStateMachineService.class);
        TargetProbePort simProbePort = mock(TargetProbePort.class);
        ProjectProbePort projectProbePort = mockProjectProbePort();

        OpsTicket ticket = buildExternalTicket(202L, 12L, "ragent-local");
        when(ticketService.getById(202L)).thenReturn(ticket);
        when(ticketService.transition(eq(202L), eq(TicketStatus.PENDING), eq(TicketStatus.INVESTIGATING), any()))
                .thenReturn(ticket);
        when(ticketService.transition(eq(202L), eq(TicketStatus.INVESTIGATING), eq(TicketStatus.DEGRADED_DONE), any()))
                .thenAnswer(inv -> {
                    TransitionPatch patch = inv.getArgument(3);
                    ticket.setStatus(TicketStatus.DEGRADED_DONE.name());
                    ticket.setDiagnosisMode(patch.diagnosisMode().name());
                    ticket.setRcaSummary(patch.rcaSummary());
                    ticket.setRcaVerdictJson(patch.rcaVerdictJson());
                    ticket.setEvidenceSnapshot(patch.evidenceSnapshot());
                    return ticket;
                });

        LlmClient failingLlm = (messages, tools) -> {
            throw llmError;
        };

        ReadOnlyToolkitRegistry registry = new ReadOnlyToolkitRegistry(simProbePort, null, projectProbePort);
        LightweightAgentRuntime runtime = new LightweightAgentRuntime(failingLlm, objectMapper, null);
        RcaVerdictSynthesizer synthesizer = new RcaVerdictSynthesizer(objectMapper);
        DeterministicRuleFallbackEngine fallback = new DeterministicRuleFallbackEngine(
                simProbePort, objectMapper, null, null, projectProbePort, synthesizer);

        InvestigationOrchestrator orchestrator = new InvestigationOrchestrator(
                ticketService, runtime, registry, null, null, fallback, null, null, null, null,
                synthesizer, Runnable::run, 5000L);

        OpsTicket result = orchestrator.investigateSync(202L);

        ArgumentCaptor<TransitionPatch> patchCaptor = ArgumentCaptor.forClass(TransitionPatch.class);
        verify(ticketService).transition(eq(202L), eq(TicketStatus.INVESTIGATING), eq(TicketStatus.DEGRADED_DONE),
                patchCaptor.capture());

        assertThat(result.getStatus()).isEqualTo(TicketStatus.DEGRADED_DONE.name());
        assertThat(patchCaptor.getValue().diagnosisMode()).isEqualTo(DiagnosisMode.RULE_DEGRADED);
        assertThat(result.getRcaVerdictJson()).isNotBlank();

        RcaVerdict verdict = objectMapper.readValue(result.getRcaVerdictJson(), RcaVerdict.class);
        assertThat(verdict.lockLevel()).isEqualTo(RcaVerdict.LEVEL_INFRA_CONTAINER);
        assertThat(verdict.confidence()).isEqualTo(RcaVerdict.CONF_HIGH);
        assertThat(verdict.primaryRootCause().target()).contains("ragent-postgres");
        assertThat(verdict.primaryRootCause().summary()).contains("[EV-1]").contains("[EV-2]");
        assertThat(verdict.primaryRootCause().evidenceIds()).contains("EV-1", "EV-2", "EV-3", "EV-4");
        assertThat(verdict.cascadingImpacts()).anyMatch(s -> s.contains("Ragent 主服务"));
        assertThat(verdict.codeOrConfigLocation()).isNotNull();
        assertThat(verdict.codeOrConfigLocation().file()).isEqualTo("com/acme/OrderService.java");
        assertThat(verdict.codeOrConfigLocation().line()).isEqualTo(42);
        assertThat(verdict.codeOrConfigLocation().snippet()).contains("***REDACTED***");
        assertThat(verdict.recommendedAction().type()).isEqualTo(RcaVerdict.ACTION_HITL_CONTAINER_START);
    }

    @Test
    void shouldFallbackMissingProjectIdFromTraceContextAndRejectWhenUnbound() {
        ProjectProbePort projectProbePort = mockProjectProbePort();
        TargetProbePort simProbePort = mock(TargetProbePort.class);
        ReadOnlyToolkitRegistry registry = new ReadOnlyToolkitRegistry(simProbePort, null, projectProbePort);
        var readSourceTool = registry.projectTools().stream()
                .filter(t -> "readProjectSourceOrConfig".equals(t.name()))
                .findFirst().orElseThrow();

        com.opspilot.common.trace.TraceContext.clearProjectId();
        try {
            // 未传 projectId 且未绑定上下文时，给出明确参数错误而非查询 id=0
            com.fasterxml.jackson.databind.JsonNode missingArgs = objectMapper.readTree(
                    "{\"relativePath\":\"com/acme/OrderService.java\",\"focusLine\":42}");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> readSourceTool.executor().apply(missingArgs))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("projectId");

            // 绑定当前工单 projectId 后，即使 LLM 漏传也能安全回退至当前工单 projectId
            com.opspilot.common.trace.TraceContext.bindProjectId(9L);
            Object res = readSourceTool.executor().apply(missingArgs);
            assertThat(res).isNotNull();
            verify(projectProbePort).readProjectSourceOrConfig(eq(9L), eq("com/acme/OrderService.java"), eq(42), eq(25));
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        } finally {
            com.opspilot.common.trace.TraceContext.clearProjectId();
        }
    }

    @Test
    void shouldSuppressVectorOnlyRagHitsWhenUsingPlaceholderEmbeddingOnExternalProject() throws Exception {
        TicketStateMachineService ticketService = mock(TicketStateMachineService.class);
        TargetProbePort simProbePort = mock(TargetProbePort.class);
        ProjectProbePort projectProbePort = mockProjectProbePort();
        com.opspilot.rag.retrieval.HybridSearchService rag = mock(com.opspilot.rag.retrieval.HybridSearchService.class);

        var vecOnlyHit = new com.opspilot.rag.retrieval.HybridSearchService.SearchHit(
                1L, 1L, "SOP-RAGENT-01", "REDIS", "1.1", "Ragent content", 1, 0.42, null, null, 0.0, 0.016);
        when(rag.hybridSearch(any(), any(), eq(3))).thenReturn(
                new com.opspilot.rag.retrieval.HybridSearchService.SearchResponse(
                        "q", "q", "UNKNOWN", "LOCAL_DETERMINISTIC_1024", 1, 0, List.of(vecOnlyHit)));

        OpsTicket ticket = buildExternalTicket(303L, 37L, "cloud-full-matrix");
        when(ticketService.getById(303L)).thenReturn(ticket);
        when(ticketService.transition(eq(303L), eq(TicketStatus.PENDING), eq(TicketStatus.INVESTIGATING), any()))
                .thenReturn(ticket);
        when(ticketService.transition(eq(303L), eq(TicketStatus.INVESTIGATING), eq(TicketStatus.RESOLVED), any()))
                .thenReturn(ticket);

        java.util.concurrent.atomic.AtomicReference<String> seenUserPrompt = new java.util.concurrent.atomic.AtomicReference<>("");
        AtomicInteger callSeq = new AtomicInteger(0);
        LlmClient llm = (messages, tools) -> {
            if (callSeq.incrementAndGet() == 1) {
                seenUserPrompt.set(messages.stream()
                        .filter(m -> "user".equals(m.get("role")))
                        .map(m -> m.get("content") != null ? String.valueOf(m.get("content")) : "")
                        .reduce("", String::concat));
                return new LlmClient.LlmResponse("probe", List.of(
                        new LlmClient.ToolCallRequest("tc1", "probeProjectTopology", "{\"projectId\":37}")
                ), 10, 10, 5);
            }
            return new LlmClient.LlmResponse("报告 [EV-1]", List.of(), 10, 10, 5);
        };

        ReadOnlyToolkitRegistry registry = new ReadOnlyToolkitRegistry(simProbePort, null, projectProbePort);
        LightweightAgentRuntime runtime = new LightweightAgentRuntime(llm, objectMapper, null);
        InvestigationOrchestrator orchestrator = new InvestigationOrchestrator(
                ticketService, runtime, registry, null, null, null, null, null, rag, null,
                new RcaVerdictSynthesizer(objectMapper), Runnable::run, 5000L);

        orchestrator.investigateSync(303L);
        assertThat(seenUserPrompt.get()).doesNotContain("SOP-RAGENT-01");
    }

    @Test
    void shouldExposeWebhookSummariesAndSuspendForHitlWithoutAutoExecuting() throws Exception {
        TicketStateMachineService ticketService = mock(TicketStateMachineService.class);
        TargetProbePort simProbePort = mock(TargetProbePort.class);
        ProjectProbePort projectProbePort = mock(ProjectProbePort.class);
        com.opspilot.common.spi.ProjectRemediationPort remPort = mock(com.opspilot.common.spi.ProjectRemediationPort.class);

        when(projectProbePort.probeProjectTopology(37L)).thenReturn(new ProjectProbePort.ProjectTopologyEvidence(
                37L, "cloud-full-matrix", "Matrix", "DOWN", 0, 1,
                List.of("cfm-app"), List.of("Matrix API"), List.of(), "2026-12-24T06:00:00Z",
                Map.of(),
                List.of(new ProjectProbePort.RemediationWebhookSummary("wh-redis-restart", "重启 cloud-full-matrix-redis", "cfm-app", "POST"))
        ));

        OpsTicket ticket = buildExternalTicket(404L, 37L, "cloud-full-matrix");
        when(ticketService.getById(404L)).thenReturn(ticket);
        when(ticketService.transition(eq(404L), eq(TicketStatus.PENDING), eq(TicketStatus.INVESTIGATING), any()))
                .thenReturn(ticket);
        when(ticketService.transition(eq(404L), eq(TicketStatus.INVESTIGATING), eq(TicketStatus.PENDING_APPROVAL), any()))
                .thenAnswer(inv -> {
                    TransitionPatch patch = inv.getArgument(3);
                    ticket.setStatus(TicketStatus.PENDING_APPROVAL.name());
                    ticket.setRcaSummary(patch.rcaSummary());
                    ticket.setRcaVerdictJson(patch.rcaVerdictJson());
                    return ticket;
                });

        AtomicInteger step = new AtomicInteger(0);
        java.util.concurrent.atomic.AtomicReference<String> seenToolMsg = new java.util.concurrent.atomic.AtomicReference<>("");
        LlmClient llm = (messages, tools) -> {
            if (step.incrementAndGet() == 1) {
                return new LlmClient.LlmResponse("probe topology", List.of(
                        new LlmClient.ToolCallRequest("tc1", "probeProjectTopology", "{\"projectId\":37}")
                ), 10, 10, 5);
            }
            seenToolMsg.set(messages.stream()
                    .filter(m -> "tool".equals(m.get("role")))
                    .map(m -> String.valueOf(m.get("content")))
                    .reduce("", String::concat));
            return new LlmClient.LlmResponse("propose webhook", List.of(
                    new LlmClient.ToolCallRequest("tc2",
                            com.opspilot.agent.toolkit.RemediationToolRegistry.TOOL_PROJECT_REMEDIATION_WEBHOOK,
                            "{\"projectId\":37,\"webhookId\":\"wh-redis-restart\"}")
            ), 10, 10, 5);
        };

        com.opspilot.agent.interceptor.HitlActionGate gate = ctx ->
                new com.opspilot.agent.interceptor.HitlActionGate.HitlSuspensionResult(777L, "HIGH", "suspended");
        ReadOnlyToolkitRegistry roRegistry = new ReadOnlyToolkitRegistry(simProbePort, null, projectProbePort);
        com.opspilot.agent.toolkit.RemediationToolRegistry remRegistry =
                new com.opspilot.agent.toolkit.RemediationToolRegistry(null, remPort, objectMapper);
        LightweightAgentRuntime runtime = new LightweightAgentRuntime(
                llm, objectMapper, null, List.of(),
                List.of(
                        new com.opspilot.agent.interceptor.ToolTraceAuditSseInterceptor(null, null),
                        new com.opspilot.agent.interceptor.ToolDomainPermissionInterceptor(objectMapper),
                        new com.opspilot.agent.interceptor.ToolLoopAndOutputGuardInterceptor(objectMapper),
                        new com.opspilot.agent.interceptor.EvidenceAutoRecordInterceptor(objectMapper),
                        new com.opspilot.agent.interceptor.HitlHighRiskGateInterceptor(objectMapper, gate)
                ),
                16_000
        );
        InvestigationOrchestrator orchestrator = new InvestigationOrchestrator(
                ticketService, runtime, roRegistry, remRegistry, null, null, null, null, null, null,
                new RcaVerdictSynthesizer(objectMapper), Runnable::run, 5000L);

        OpsTicket suspended = orchestrator.investigateSync(404L);
        assertThat(seenToolMsg.get()).contains("wh-redis-restart").contains("重启 cloud-full-matrix-redis");
        assertThat(suspended.getStatus()).isEqualTo(TicketStatus.PENDING_APPROVAL.name());
        org.mockito.Mockito.verifyNoInteractions(remPort); // 未经人工审批严禁自动调用 Webhook！
        RcaVerdict verdict = objectMapper.readValue(suspended.getRcaVerdictJson(), RcaVerdict.class);
        assertThat(verdict.recommendedAction().type()).isEqualTo(RcaVerdict.ACTION_HITL_REMOTE_WEBHOOK);
    }

    private OpsTicket buildExternalTicket(Long id, Long projectId, String serviceName) {
        OpsTicket t = new OpsTicket();
        t.setId(id);
        t.setTicketNo("OPS-UT-EXT-" + id);
        t.setServiceName(serviceName);
        t.setAlertFingerprint("manual:" + serviceName + ":abc123");
        t.setActiveFingerprint(t.getAlertFingerprint());
        t.setFaultDomain(FaultDomain.APP.name());
        t.setSeverity("P1");
        t.setStatus(TicketStatus.PENDING.name());
        t.setAlertCount(1);
        t.setAlertPayload("{\"summary\":\"external project fault\"}");
        t.setTargetProjectId(projectId);
        return t;
    }

    private ProjectProbePort mockProjectProbePort() {
        ProjectProbePort port = mock(ProjectProbePort.class);
        when(port.probeProjectTopology(any())).thenReturn(new ProjectProbePort.ProjectTopologyEvidence(
                9L, "ragent-local", "Ragent AI", "DEGRADED", 1, 2,
                List.of("ragent-postgres"),
                List.of("PostgreSQL (:5432)"),
                List.of("Ragent 主服务 (:9090)（受上游阻塞：PostgreSQL (:5432)）"),
                "2026-12-16T08:00:00Z",
                Map.of("ragent-postgres", "ragent-postgres")
        ));
        when(port.inspectProjectContainers(any(), eq(15))).thenReturn(List.of(
                new ProjectProbePort.ContainerRuntimeInfo(
                        "ragent-postgres", true, "exited", false, 137, true, 1,
                        "", "", "OOM_OR_SIGKILL (ExitCode 137)", List.of("Killed")
                )
        ));
        when(port.extractProjectRootExceptions(any(), any(Integer.class))).thenReturn(List.of(
                new ProjectProbePort.RootExceptionEvidence(
                        "backend.log", "LOCAL_FILE", "JAVA",
                        "java.lang.NullPointerException",
                        "Cannot invoke Order.getId() because order is null",
                        "com.acme.OrderService.create",
                        "com/acme/OrderService.java",
                        42,
                        List.of("com.acme.OrderService.create(OrderService.java:42)"),
                        "Caused by: java.lang.NullPointerException"
                )
        ));
        when(port.readProjectSourceOrConfig(any(), eq("com/acme/OrderService.java"), eq(42), eq(25)))
                .thenReturn(new ProjectProbePort.SourceSnippetEvidence(
                        "ragent-local", "com/acme/OrderService.java", 17, 67, 42, 100, true,
                        "     41 | String pwd = \"***REDACTED***\";\n>>   42 | return order.getId();"
                ));
        return port;
    }
}
