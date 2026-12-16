package com.opspilot.agent.toolkit;

import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.spi.TargetProbePort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 四域只读取证工具注册表（DB / APP / REDIS / MQ 共 8 个探针工具 + 通用 SearchSop 工具）：
 * 严格面向 TargetProbePort SPI 编程，零耦合 opspilot-bootstrap。
 */
@Component
public class ReadOnlyToolkitRegistry {

    private final List<ToolDefinition> allReadOnlyTools;

    public ReadOnlyToolkitRegistry(
            TargetProbePort probePort,
            @Autowired(required = false) SearchSopTool searchSopTool) {
        List<ToolDefinition> tools = new ArrayList<>();
        if (searchSopTool != null) {
            tools.add(searchSopTool.definition());
        }

        // ==================== DB 域只读探针 ====================
        tools.add(new ToolDefinition(
                "queryActiveSlowSql",
                "查询靶场 MySQL 数据库中正在执行的活跃慢 SQL（返回 processId、耗时、状态和 SQL 语句）",
                FaultDomain.DB,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "minDurationSec", Map.of(
                                        "type", "integer",
                                        "description", "最小执行耗时阈值（秒），建议传 1"
                                )
                        ),
                        "required", List.of("minDurationSec")
                ),
                args -> probePort.queryActiveSlowSql(args.path("minDurationSec").asInt(1))
        ));

        tools.add(new ToolDefinition(
                "getHikariPoolMetrics",
                "查询靶场数据库连接池 HikariCP 的实时水位指标（活跃连接数、空闲数、等待线程数、最大池上限）",
                FaultDomain.DB,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(),
                        "required", List.of()
                ),
                args -> probePort.getHikariPoolMetrics()
        ));

        // ==================== APP 域只读探针 ====================
        tools.add(new ToolDefinition(
                "tailAppErrorLogs",
                "拉取靶场应用最近的异常错误日志（包含时间戳、traceId、接口端点、异常类型和报错详情）",
                FaultDomain.APP,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "traceId", Map.of(
                                        "type", "string",
                                        "description", "可选的 traceId 过滤条件，留空则返回全部最新错误日志"
                                ),
                                "limit", Map.of(
                                        "type", "integer",
                                        "description", "返回日志条数，默认 10"
                                )
                        ),
                        "required", List.of()
                ),
                args -> {
                    String traceId = args.path("traceId").asText("");
                    int limit = args.path("limit").asInt(10);
                    return probePort.tailAppErrorLogs(traceId.isBlank() ? null : traceId, limit);
                }
        ));

        tools.add(new ToolDefinition(
                "getJvmThreadPoolMetrics",
                "查询靶场业务线程池实时水位（活跃线程数、当前池大小、队列积压数、队列容量和历史拒绝次数）",
                FaultDomain.APP,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(),
                        "required", List.of()
                ),
                args -> probePort.getJvmThreadPoolMetrics()
        ));

        // ==================== REDIS 域只读探针 ====================
        tools.add(new ToolDefinition(
                "scanBigKeys",
                "非阻塞 SCAN 扫描靶场 Redis 中的大 Key（严格限定 sim:biz:* 前缀，返回 Key 名、类型、字节大小与 TTL）",
                FaultDomain.REDIS,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "prefix", Map.of(
                                        "type", "string",
                                        "description", "Key 前缀，默认 sim:biz:"
                                ),
                                "limit", Map.of(
                                        "type", "integer",
                                        "description", "返回 Top N 大 Key，默认 10"
                                )
                        ),
                        "required", List.of()
                ),
                args -> probePort.scanBigKeys(
                        args.path("prefix").asText("sim:biz:"),
                        args.path("limit").asInt(10)
                )
        ));

        tools.add(new ToolDefinition(
                "getRedisSlowLog",
                "查询 Redis 近期慢查询日志与大 Key 读取延迟记录",
                FaultDomain.REDIS,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "limit", Map.of(
                                        "type", "integer",
                                        "description", "返回慢日志条数，默认 10"
                                )
                        ),
                        "required", List.of()
                ),
                args -> probePort.getRedisSlowLog(args.path("limit").asInt(10))
        ));

        // ==================== MQ 域只读探针 ====================
        tools.add(new ToolDefinition(
                "getMqConsumerLag",
                "查询靶场 RocketMQ 消费组的实时积压量（consumerLag）、消费暂停状态与死信数量",
                FaultDomain.MQ,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "topic", Map.of(
                                        "type", "string",
                                        "description", "目标 Topic，默认 SIM_ORDER_EVENT_TOPIC"
                                ),
                                "consumerGroup", Map.of(
                                        "type", "string",
                                        "description", "目标消费组，默认 SIM_ORDER_CONSUMER_GROUP"
                                )
                        ),
                        "required", List.of()
                ),
                args -> probePort.getMqConsumerLag(
                        args.path("topic").asText("SIM_ORDER_EVENT_TOPIC"),
                        args.path("consumerGroup").asText("SIM_ORDER_CONSUMER_GROUP")
                )
        ));

        tools.add(new ToolDefinition(
                "inspectDeadLetterMsg",
                "抽样检查靶场 RocketMQ 死信队列（DLQ）中的失败消息与异常原因",
                FaultDomain.MQ,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "topic", Map.of(
                                        "type", "string",
                                        "description", "目标 Topic，默认 SIM_ORDER_EVENT_TOPIC"
                                ),
                                "consumerGroup", Map.of(
                                        "type", "string",
                                        "description", "目标消费组，默认 SIM_ORDER_CONSUMER_GROUP"
                                ),
                                "limit", Map.of(
                                        "type", "integer",
                                        "description", "返回样本数，默认 5"
                                )
                        ),
                        "required", List.of()
                ),
                args -> probePort.inspectDeadLetterMsg(
                        args.path("topic").asText("SIM_ORDER_EVENT_TOPIC"),
                        args.path("consumerGroup").asText("SIM_ORDER_CONSUMER_GROUP"),
                        args.path("limit").asInt(5)
                )
        ));

        this.allReadOnlyTools = List.copyOf(tools);
    }

    /**
     * 按故障域动态过滤可见工具（仅保留本域探针 + 通用 UNKNOWN 工具）
     */
    public List<ToolDefinition> toolsForDomain(FaultDomain domain) {
        if (domain == null || domain == FaultDomain.UNKNOWN) {
            return allReadOnlyTools;
        }
        List<ToolDefinition> filtered = allReadOnlyTools.stream()
                .filter(tool -> tool.domain() == domain || tool.domain() == FaultDomain.UNKNOWN)
                .toList();
        return filtered.isEmpty() ? allReadOnlyTools : filtered;
    }

    public List<ToolDefinition> allTools() {
        return allReadOnlyTools;
    }
}
