package com.opspilot.agent.toolkit;

import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.spi.TargetProbePort;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 只读取证工具注册表（Phase 1：DB + APP 两域共 4 个只读工具）
 * 严格面向 TargetProbePort SPI 编程，零耦合 opspilot-bootstrap。
 */
@Component
public class ReadOnlyToolkitRegistry {

    private final List<ToolDefinition> allReadOnlyTools;

    public ReadOnlyToolkitRegistry(TargetProbePort probePort, @org.springframework.beans.factory.annotation.Autowired(required = false) SearchSopTool searchSopTool) {
        List<ToolDefinition> tools = new ArrayList<>();
        if (searchSopTool != null) {
            tools.add(searchSopTool.definition());
        }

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

        this.allReadOnlyTools = List.copyOf(tools);
    }

    /**
     * 按故障域动态过滤可见工具（技能动态遮蔽雏形）；UNKNOWN 时开放 Phase 1 全部只读工具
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
