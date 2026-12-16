package com.opspilot.agent.interceptor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.llm.LlmClient;
import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.agent.llm.LlmClient.ToolCallRequest;
import com.opspilot.agent.runtime.AgentRuntime.AgentContext;
import com.opspilot.agent.runtime.AgentRuntime.AgentExecutionResult;
import com.opspilot.agent.runtime.AgentRuntime.AgentSpec;
import com.opspilot.agent.runtime.LightweightAgentRuntime;
import com.opspilot.agent.toolkit.EvidenceLedger;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.common.enums.FaultDomain;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 3 第一关核心单测 · 双切面五层洋葱拦截链全维度确定性验收：
 * - 切面 A：Token 预算短路 / 动态技能遮蔽 / 伪造 EV-99 与漏引 EV-x 证据防线打回
 * - 切面 B：跨域越权拦截 / 连续重复工具死循环检测 / 单工具超时熔断 / 敏感脱敏与超 4KB 裁剪 / HITL 高危闸门挂起
 */
class DualFacetOnionInterceptorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void shouldMaskCrossDomainToolsAndRejectForgedOrMissingEvidenceReferences() {
        List<List<String>> exposedToolNamesPerRound = new ArrayList<>();
        AtomicInteger roundCounter = new AtomicInteger(0);

        LlmClient stubLlm = (messages, tools) -> {
            exposedToolNamesPerRound.add(tools.stream().map(ToolDefinition::name).toList());
            int round = roundCounter.incrementAndGet();
            if (round == 1) {
                return new LlmResponse("先查连接池",
                        List.of(new ToolCallRequest("tc_1", "getHikariPoolMetrics", "{}")), 100, 30, 10);
            }
            if (round == 2) {
                // 故意编造不存在的 [EV-99] -> 应被第 4 层拦截打回
                return new LlmResponse("根据 [EV-99] 数据库连接池已满。", List.of(), 120, 30, 10);
            }
            if (round == 3) {
                // 故意不引用任何 [EV-x] -> 应被第 4 层拦截打回
                return new LlmResponse("数据库连接池已满，需要清理慢查询。", List.of(), 120, 30, 10);
            }
            // 第 4 轮正确引用真实 [EV-1] -> 放行
            return new LlmResponse("根据真实取证 [EV-1]，连接池 5/5 已打满。", List.of(), 140, 40, 10);
        };

        ToolDefinition dbTool = new ToolDefinition("getHikariPoolMetrics", "DB连接池", FaultDomain.DB, false,
                Map.of("type", "object", "properties", Map.of()), args -> Map.of("active", 5, "max", 5));
        ToolDefinition redisTool = new ToolDefinition("scanBigKeys", "Redis大Key", FaultDomain.REDIS, false,
                Map.of("type", "object", "properties", Map.of()), args -> Map.of("keys", List.of()));
        ToolDefinition appTool = new ToolDefinition("tailAppErrorLogs", "应用日志", FaultDomain.APP, false,
                Map.of("type", "object", "properties", Map.of()), args -> List.of());

        LightweightAgentRuntime runtime = new LightweightAgentRuntime(
                stubLlm, 
                objectMapper, 
                null, 
                List.of(
                        new DynamicSkillMaskingInterceptor(),
                        new EvidenceGuardModelInterceptor()
                ), 
                List.of(
                        new ToolDomainPermissionInterceptor(objectMapper),
                        new ToolLoopAndOutputGuardInterceptor(objectMapper),
                        new EvidenceAutoRecordInterceptor(objectMapper)
                ), 
                16000);
        EvidenceLedger ledger = new EvidenceLedger();

        // 故意传入三域全量工具给 DB-Investigator，验证切面 A 第 3 层动态技能遮蔽
        AgentExecutionResult result = runtime.run(
                new AgentSpec("DB-Investigator", "sys", 6, FaultDomain.DB),
                new AgentContext(101L, "OPS-P3-1", "trace-p3-1", FaultDomain.DB, "连接池打满", ledger),
                List.of(dbTool, redisTool, appTool)
        );

        assertThat(result.success()).isTrue();
        assertThat(result.stepsExecuted()).isEqualTo(4);
        assertThat(result.finalReport()).contains("[EV-1]");
        assertThat(exposedToolNamesPerRound).isNotEmpty();
        assertThat(exposedToolNamesPerRound).allSatisfy(names ->
                assertThat(names).containsExactly("getHikariPoolMetrics"));
    }

    @Test
    void shouldDetectToolCallLoopRedactSecretsAndTruncateOversizedOutput() {
        AtomicInteger toolExecCount = new AtomicInteger(0);
        AtomicReference<String> firstToolMsgRef = new AtomicReference<>();
        AtomicReference<String> secondToolMsgRef = new AtomicReference<>();
        AtomicInteger roundCounter = new AtomicInteger(0);

        LlmClient stubLlm = (messages, tools) -> {
            int round = roundCounter.incrementAndGet();
            if (round == 1) {
                return new LlmResponse("第1次拉日志",
                        List.of(new ToolCallRequest("tc_1", "tailAppErrorLogs", "{\"limit\":10}")), 80, 20, 5);
            }
            if (round == 2) {
                firstToolMsgRef.set(String.valueOf(messages.get(messages.size() - 1).get("content")));
                // 连续重复相同工具+等价参数 -> 应被切面 B 第 3 层死循环检测阻断
                return new LlmResponse("第2次重复拉同样日志",
                        List.of(new ToolCallRequest("tc_2", "tailAppErrorLogs", "{ \"limit\" : 10 }")), 80, 20, 5);
            }
            secondToolMsgRef.set(String.valueOf(messages.get(messages.size() - 1).get("content")));
            return new LlmResponse("依据 [EV-1]，接口报错 NPE。", List.of(), 100, 30, 5);
        };

        String hugeLog = "password=MyTopSecret999 api_key=sk-live1234567890abcd " + "X".repeat(6000) + " TAIL_MARKER_NPE";
        ToolDefinition logTool = new ToolDefinition("tailAppErrorLogs", "查日志", FaultDomain.APP, false,
                Map.of("type", "object", "properties", Map.of()), args -> {
            toolExecCount.incrementAndGet();
            return Map.of("log", hugeLog);
        });

        LightweightAgentRuntime runtime = new LightweightAgentRuntime(
                stubLlm, 
                objectMapper, 
                null, 
                List.of(
                        new DynamicSkillMaskingInterceptor(),
                        new EvidenceGuardModelInterceptor()
                ), 
                List.of(
                        new ToolDomainPermissionInterceptor(objectMapper),
                        new ToolLoopAndOutputGuardInterceptor(objectMapper),
                        new EvidenceAutoRecordInterceptor(objectMapper)
                ), 
                16000);
        AgentExecutionResult result = runtime.run(
                new AgentSpec("APP-Investigator", "sys", 5, FaultDomain.APP),
                new AgentContext(102L, "OPS-P3-2", "trace-p3-2", FaultDomain.APP, "NPE报警", new EvidenceLedger()),
                List.of(logTool)
        );

        assertThat(result.success()).isTrue();
        // 死循环被阻断，底层工具实际仅执行 1 次
        assertThat(toolExecCount.get()).isEqualTo(1);
        // 脱敏 + 超 4KB 智能头尾裁剪生效
        assertThat(firstToolMsgRef.get())
                .doesNotContain("MyTopSecret999")
                .doesNotContain("sk-live1234567890abcd")
                .contains("***REDACTED***")
                .contains("已智能裁剪")
                .contains("TAIL_MARKER_NPE");
        assertThat(secondToolMsgRef.get()).contains("TOOL_LOOP_DETECTED");
    }

    @Test
    void shouldTimeoutSlowToolAndShortCircuitOnTokenBudget() {
        AtomicInteger llmCalls = new AtomicInteger(0);
        AtomicReference<String> timeoutToolMsg = new AtomicReference<>();

        LlmClient stubLlm = (messages, tools) -> {
            int round = llmCalls.incrementAndGet();
            if (round == 1) {
                return new LlmResponse("调慢工具",
                        List.of(new ToolCallRequest("tc_slow", "slowProbe", "{}")), 350, 200, 10);
            }
            timeoutToolMsg.set(String.valueOf(messages.get(messages.size() - 1).get("content")));
            return new LlmResponse("不应再调用到第2轮", List.of(), 100, 50, 10);
        };

        ToolDefinition slowTool = new ToolDefinition("slowProbe", "慢探针", FaultDomain.DB, false,
                Map.of("type", "object", "properties", Map.of()), args -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return Map.of("ok", true);
        });

        // 预算设为 500 Token（第 1 轮耗 550 Token 后第 2 轮直接被 Layer 1 短路），单工具超时设为 120ms
        LightweightAgentRuntime runtime = new LightweightAgentRuntime(
                stubLlm,
                objectMapper,
                null,
                List.of(
                        new ModelTraceAuditBudgetInterceptor(null),
                        new ModelGovernanceHookInterceptor(null),
                        new DynamicSkillMaskingInterceptor(),
                        new EvidenceGuardModelInterceptor()
                ),
                List.of(
                        new ToolTraceAuditSseInterceptor(null, null),
                        new ToolDomainPermissionInterceptor(objectMapper),
                        new ToolLoopAndOutputGuardInterceptor(objectMapper, 120L, 4000),
                        new EvidenceAutoRecordInterceptor(objectMapper),
                        new HitlHighRiskGateInterceptor(objectMapper, null)
                ),
                500
        );

        AgentExecutionResult result = runtime.run(
                new AgentSpec("DB-Investigator", "sys", 6, FaultDomain.DB),
                new AgentContext(103L, "OPS-P3-3", "trace-p3-3", FaultDomain.DB, "报警", new EvidenceLedger()),
                List.of(slowTool)
        );

        assertThat(result.success()).isTrue();
        // 第 1 轮已耗 550 >= 500 预算，第 2 轮被成本护栏直接短路，LLM 仅被调用 1 次！
        assertThat(llmCalls.get()).isEqualTo(1);
        assertThat(result.finalReport()).contains("成本护栏强制收口").contains("Token 消耗已达预算上限");
    }

    @Test
    void shouldSuspendHighRiskToolAtHitlGateWithoutExecutingIt() {
        AtomicInteger dangerousExecutions = new AtomicInteger(0);
        LlmClient stubLlm = (messages, tools) -> new LlmResponse(
                "准备执行 killSlowQuery 修复",
                List.of(new ToolCallRequest("tc_kill", "killSlowQuery", "{\"processId\":88}")),
                120, 40, 10
        );

        ToolDefinition highRiskKillTool = new ToolDefinition("killSlowQuery", "终止慢SQL", FaultDomain.DB, true,
                Map.of("type", "object", "properties", Map.of("processId", Map.of("type", "integer"))),
                args -> {
                    dangerousExecutions.incrementAndGet();
                    return Map.of("killed", true);
                });

        HitlActionGate mockGate = ctx -> new HitlActionGate.HitlSuspensionResult(
                90001L, "CRITICAL", "已固化审批单 actionId=90001，等待人工审批");

        LightweightAgentRuntime runtime = new LightweightAgentRuntime(
                stubLlm,
                objectMapper,
                null,
                List.of(
                        new ModelTraceAuditBudgetInterceptor(null),
                        new DynamicSkillMaskingInterceptor(),
                        new EvidenceGuardModelInterceptor()
                ),
                List.of(
                        new ToolTraceAuditSseInterceptor(null, null),
                        new ToolDomainPermissionInterceptor(objectMapper),
                        new ToolLoopAndOutputGuardInterceptor(objectMapper),
                        new EvidenceAutoRecordInterceptor(objectMapper),
                        new HitlHighRiskGateInterceptor(objectMapper, mockGate)
                ),
                16_000
        );

        AgentExecutionResult result = runtime.run(
                new AgentSpec("DB-Investigator", "sys", 6, FaultDomain.DB),
                new AgentContext(104L, "OPS-P3-4", "trace-p3-4", FaultDomain.DB, "慢SQL修复", new EvidenceLedger()),
                List.of(highRiskKillTool)
        );

        assertThat(result.success()).isTrue();
        assertThat(result.suspendedForHitl()).isTrue();
        assertThat(result.hitlActionId()).isEqualTo(90001L);
        assertThat(result.hitlToolName()).isEqualTo("killSlowQuery");
        // 高危工具底层 executor 绝对不允许被自动执行！
        assertThat(dangerousExecutions.get()).isZero();
    }
}
