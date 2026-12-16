package com.opspilot.agent.toolkit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.TargetRemediationPort;
import com.opspilot.common.spi.TargetRemediationPort.RemediationResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 高危修复工具注册表（全部标记 highRisk = true）：
 * 1. 当暴露给 Agent 时，切面 B 第 5 层 HitlHighRiskGateInterceptor 会 100% 拦截挂起，绝不允许 LLM 自动执行！
 * 2. 只有当人工在控制面批准后，HitlActionService 从 MySQL 读出服务端固化的 tool_name + tool_params_json，
 *    再经本类零信任调度 TargetRemediationPort（并触发纵深安全白名单校验）真正执行修复。
 */
@Component
public class RemediationToolRegistry {

    private final List<ToolDefinition> highRiskTools;
    private final Map<String, ToolDefinition> toolMap;
    private final ObjectMapper objectMapper;

    public RemediationToolRegistry(
            @Autowired(required = false) TargetRemediationPort remediationPort,
            ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        List<ToolDefinition> tools = new ArrayList<>();
        Map<String, ToolDefinition> map = new LinkedHashMap<>();

        if (remediationPort != null) {
            add(tools, map, new ToolDefinition(
                    "killSlowQuery",
                    "【高危修复·需人工审批】终止靶场 MySQL 中阻塞连接池的慢 SQL 会话（仅允许 opspilot_sim 靶场标记会话）",
                    FaultDomain.DB,
                    true,
                    Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "processId", Map.of(
                                            "type", "integer",
                                            "description", "待终止慢 SQL 的 MySQL PROCESSLIST ID"
                                    )
                            ),
                            "required", List.of("processId")
                    ),
                    args -> remediationPort.killSlowQuery(args.path("processId").asLong(-1L))
            ));

            add(tools, map, new ToolDefinition(
                    "toggleDegradeSwitch",
                    "【高危修复·需人工审批】开启或关闭靶场应用接口降级开关（仅允许白名单注册端点）",
                    FaultDomain.APP,
                    true,
                    Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "endpoint", Map.of(
                                            "type", "string",
                                            "description", "靶场接口路径，如 /api/simulator/order"
                                    ),
                                    "enabled", Map.of(
                                            "type", "boolean",
                                            "description", "true 开启降级，false 关闭降级"
                                    )
                            ),
                            "required", List.of("endpoint", "enabled")
                    ),
                    args -> remediationPort.toggleDegradeSwitch(
                            args.path("endpoint").asText(""),
                            args.path("enabled").asBoolean(true)
                    )
            ));

            add(tools, map, new ToolDefinition(
                    "deleteOrExpireKey",
                    "【高危修复·需人工审批】清理靶场 Redis 大 Key（白名单强制限定 sim:biz:* 前缀）",
                    FaultDomain.REDIS,
                    true,
                    Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "key", Map.of(
                                            "type", "string",
                                            "description", "待清理的 Redis Key（必须以 sim:biz: 开头）"
                                    )
                            ),
                            "required", List.of("key")
                    ),
                    args -> remediationPort.deleteOrExpireKey(args.path("key").asText(""))
            ));

            add(tools, map, new ToolDefinition(
                    "resumeOrResetConsumer",
                    "【高危修复·需人工审批】恢复或重置靶场 RocketMQ 消费组（白名单强制限定 SIM_* 前缀）",
                    FaultDomain.MQ,
                    true,
                    Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "group", Map.of(
                                            "type", "string",
                                            "description", "靶场消费组名称（必须以 SIM_ 开头）"
                                    ),
                                    "topic", Map.of(
                                            "type", "string",
                                            "description", "目标 Topic 名称"
                                    )
                            ),
                            "required", List.of("group", "topic")
                    ),
                    args -> remediationPort.resumeOrResetConsumer(
                            args.path("group").asText(""),
                            args.path("topic").asText("")
                    )
            ));
        }

        this.highRiskTools = List.copyOf(tools);
        this.toolMap = Map.copyOf(map);
    }

    public List<ToolDefinition> highRiskToolsForDomain(FaultDomain domain) {
        if (domain == null || domain == FaultDomain.UNKNOWN) {
            return highRiskTools;
        }
        return highRiskTools.stream()
                .filter(t -> t.domain() == domain)
                .toList();
    }

    public boolean isRegisteredHighRiskTool(String toolName) {
        return toolName != null && toolMap.containsKey(toolName);
    }

    /**
     * 服务端零信任执行：只允许执行已注册的高危工具，参数严格取自 MySQL 固化记录
     */
    public RemediationResult executeFrozenTool(String toolName, String frozenParamsJson) {
        ToolDefinition tool = toolMap.get(toolName);
        if (tool == null) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                    "未注册的修复工具，拒绝执行: " + toolName);
        }
        try {
            JsonNode argsNode = (frozenParamsJson == null || frozenParamsJson.isBlank())
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(frozenParamsJson);
            Object raw = tool.executor().apply(argsNode);
            if (raw instanceof RemediationResult res) {
                return res;
            }
            return RemediationResult.ok("执行完成", String.valueOf(raw));
        } catch (BizException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BizException(ErrorCode.INTERNAL_ERROR, "修复工具执行失败: " + ex.getMessage());
        }
    }

    private static void add(List<ToolDefinition> list, Map<String, ToolDefinition> map, ToolDefinition tool) {
        list.add(tool);
        map.put(tool.name(), tool);
    }
}
