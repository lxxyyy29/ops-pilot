package com.opspilot.agent.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.llm.LlmClient;
import com.opspilot.agent.llm.LlmClient.LlmResponse;
import com.opspilot.agent.llm.LlmClient.ToolCallRequest;
import com.opspilot.agent.runtime.AgentRuntime.AgentContext;
import com.opspilot.agent.runtime.AgentRuntime.AgentExecutionResult;
import com.opspilot.agent.runtime.AgentRuntime.AgentSpec;
import com.opspilot.agent.toolkit.EvidenceLedger;
import com.opspilot.agent.toolkit.ToolDefinition;
import com.opspilot.common.enums.FaultDomain;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LightweightAgentRuntime 离线确定性护栏单测：
 * 1. 无证据直接下结论 -> 被系统护栏拦截打回，迫使先调工具取证再产出结论
 * 2. 幻觉调用不在白名单内的越权工具 -> 服务端二次拦截拒绝
 * 3. 持续反复调工具 -> 达到 maxSteps 步数硬上限强制收口，绝不死循环
 */
class LightweightAgentRuntimeTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void shouldRejectGuessWithoutEvidenceThenSucceedAfterToolCall() {
        AtomicInteger callSeq = new AtomicInteger(0);
        LlmClient stubLlm = (messages, tools) -> {
            int round = callSeq.incrementAndGet();
            if (round == 1) {
                // 第 1 轮：试图不调工具直接瞎猜结论
                return new LlmResponse("我猜可能是网络抖动导致的", List.of(), 100, 30, 10);
            }
            if (round == 2) {
                // 被护栏打回后，第 2 轮老实调用白名单只读工具
                return new LlmResponse("先检查连接池水位",
                        List.of(new ToolCallRequest("call_1", "getHikariPoolMetrics", "{}")), 150, 40, 12);
            }
            // 第 3 轮基于 EV-1 输出根因
            return new LlmResponse("根据 [EV-1]，连接池 5/5 已打满。", List.of(), 220, 50, 15);
        };

        ToolDefinition poolTool = new ToolDefinition(
                "getHikariPoolMetrics", "查连接池", FaultDomain.DB, false,
                Map.of("type", "object", "properties", Map.of()),
                args -> Map.of("active", 5, "max", 5)
        );

        LightweightAgentRuntime runtime = new LightweightAgentRuntime(stubLlm, objectMapper, null);
        EvidenceLedger ledger = new EvidenceLedger();
        AgentExecutionResult result = runtime.run(
                new AgentSpec("DB-Investigator", "sys", 6, FaultDomain.DB),
                new AgentContext(1L, "OPS-TEST-1", "trace-1", FaultDomain.DB, "报警", ledger),
                List.of(poolTool)
        );

        assertThat(result.success()).isTrue();
        assertThat(result.stepsExecuted()).isEqualTo(3);
        assertThat(result.finalReport()).contains("[EV-1]");
        assertThat(ledger.size()).isEqualTo(1);
    }

    @Test
    void shouldBlockUnauthorizedToolAndStopAtMaxSteps() {
        AtomicInteger toolExecutions = new AtomicInteger(0);
        LlmClient loopingLlm = (messages, tools) -> new LlmResponse(
                "",
                List.of(new ToolCallRequest("call_bad", "killSlowQuery", "{\"processId\":1}")),
                50, 20, 5
        );

        ToolDefinition onlyReadTool = new ToolDefinition(
                "getHikariPoolMetrics", "查连接池", FaultDomain.DB, false,
                Map.of("type", "object", "properties", Map.of()),
                args -> {
                    toolExecutions.incrementAndGet();
                    return Map.of("active", 1);
                }
        );

        LightweightAgentRuntime runtime = new LightweightAgentRuntime(loopingLlm, objectMapper, null);
        AgentExecutionResult result = runtime.run(
                new AgentSpec("DB-Investigator", "sys", 3, FaultDomain.DB),
                new AgentContext(2L, "OPS-TEST-2", "trace-2", FaultDomain.DB, "报警", new EvidenceLedger()),
                List.of(onlyReadTool)
        );

        assertThat(result.stepsExecuted()).isEqualTo(3);
        assertThat(result.finalReport()).contains("最大推理步数上限");
        assertThat(toolExecutions.get()).isZero();
    }
}
