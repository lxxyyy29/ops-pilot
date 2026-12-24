package com.opspilot.agent.toolkit;

import com.opspilot.common.enums.FaultDomain;
import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.ProjectProbePort;
import com.opspilot.common.trace.TraceContext;
import com.opspilot.common.spi.TargetProbePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 四域只读取证工具注册表（DB / APP / REDIS / MQ 共 8 个探针工具 + 通用 SearchSop + 通用外部项目 6 大深度探针）：
 * 严格面向 TargetProbePort / ProjectProbePort SPI 编程，零耦合 opspilot-bootstrap。
 */
@Component
public class ReadOnlyToolkitRegistry {

    private static final Logger log = LoggerFactory.getLogger(ReadOnlyToolkitRegistry.class);

    private final List<ToolDefinition> allReadOnlyTools;
    private final List<ToolDefinition> projectReadOnlyTools;

    public ReadOnlyToolkitRegistry(
            TargetProbePort probePort,
            @Autowired(required = false) SearchSopTool searchSopTool) {
        this(probePort, searchSopTool, null);
    }

    @Autowired
    public ReadOnlyToolkitRegistry(
            TargetProbePort probePort,
            @Autowired(required = false) SearchSopTool searchSopTool,
            @Autowired(required = false) ProjectProbePort projectProbePort) {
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
        this.projectReadOnlyTools = List.copyOf(buildProjectTools(searchSopTool, projectProbePort));
    }

    private List<ToolDefinition> buildProjectTools(SearchSopTool searchSopTool, ProjectProbePort projectProbePort) {
        List<ToolDefinition> pTools = new ArrayList<>();
        if (searchSopTool != null) {
            pTools.add(searchSopTool.definition());
        }
        if (projectProbePort == null) {
            return pTools;
        }

        pTools.add(new ToolDefinition(
                "probeProjectTopology",
                "并发探测接入项目的全部服务拓扑连通性，并按 dependsOn 依赖图归约出「一级根因候选」与「连带受影响节点」",
                FaultDomain.UNKNOWN,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "projectId", Map.of("type", "integer", "description", "目标接入项目档案 ID")
                        ),
                        "required", List.of("projectId")
                ),
                args -> projectProbePort.probeProjectTopology(resolveProjectId(args, "probeProjectTopology"))
        ));

        pTools.add(new ToolDefinition(
                "inspectProjectContainers",
                "只读探查项目白名单内 Docker 容器的真实运行态（Status / ExitCode / OOMKilled / 重启次数与尾部日志）",
                FaultDomain.UNKNOWN,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "projectId", Map.of("type", "integer", "description", "目标接入项目档案 ID"),
                                "logTailLines", Map.of("type", "integer", "description", "离线容器尾部日志行数，默认 20")
                        ),
                        "required", List.of("projectId")
                ),
                args -> projectProbePort.inspectProjectContainers(
                        resolveProjectId(args, "inspectProjectContainers"),
                        args.path("logTailLines").asInt(20)
                )
        ));

        pTools.add(new ToolDefinition(
                "extractProjectRootExceptions",
                "拉取项目配置的多源日志（本地文件 / Docker 容器 / 远端 HTTP），经 4 语言堆栈解析器去噪后提取最底层根异常与业务代码 文件:行号",
                FaultDomain.UNKNOWN,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "projectId", Map.of("type", "integer", "description", "目标接入项目档案 ID"),
                                "maxBlocks", Map.of("type", "integer", "description", "最多返回的去重根异常块数，默认 6")
                        ),
                        "required", List.of("projectId")
                ),
                args -> projectProbePort.extractProjectRootExceptions(
                        resolveProjectId(args, "extractProjectRootExceptions"),
                        args.path("maxBlocks").asInt(6)
                )
        ));

        pTools.add(new ToolDefinition(
                "readProjectSourceOrConfig",
                "只读截取目标项目源码或配置最小上下文窗口（目标行前后 25 行），强制校验路径白名单、敏感文件黑名单并统一脱敏密钥",
                FaultDomain.UNKNOWN,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "projectId", Map.of("type", "integer", "description", "目标接入项目档案 ID"),
                                "relativePath", Map.of("type", "string", "description", "项目内相对文件路径（如 com/acme/OrderService.java 或 application.yml）；REMOTE_GIT 模式下也兼容容器内堆栈绝对路径"),
                                "focusLine", Map.of("type", "integer", "description", "报错定位行号（1-based）"),
                                "radiusLines", Map.of("type", "integer", "description", "上下文半径行数（上限 25）")
                        ),
                        "required", List.of("projectId", "relativePath")
                ),
                args -> projectProbePort.readProjectSourceOrConfig(
                        resolveProjectId(args, "readProjectSourceOrConfig"),
                        args.path("relativePath").asText(""),
                        args.hasNonNull("focusLine") ? args.path("focusLine").asInt() : null,
                        args.path("radiusLines").asInt(25)
                )
        ));

        pTools.add(new ToolDefinition(
                "inspectProjectRecentGitChanges",
                "查询目标项目 Git 仓库近期提交记录与变更文件列表，辅助排查最近一次回归改动",
                FaultDomain.UNKNOWN,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "projectId", Map.of("type", "integer", "description", "目标接入项目档案 ID"),
                                "limit", Map.of("type", "integer", "description", "返回最近提交条数，默认 5")
                        ),
                        "required", List.of("projectId")
                ),
                args -> projectProbePort.inspectProjectRecentGitChanges(
                        resolveProjectId(args, "inspectProjectRecentGitChanges"),
                        args.path("limit").asInt(5)
                )
        ));

        pTools.add(new ToolDefinition(
                "probeProjectRuntimeMetrics",
                "可选探查目标项目配置的 Spring Actuator 健康端点与 Prometheus 关键运行态指标",
                FaultDomain.UNKNOWN,
                false,
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "projectId", Map.of("type", "integer", "description", "目标接入项目档案 ID")
                        ),
                        "required", List.of("projectId")
                ),
                args -> projectProbePort.probeProjectRuntimeMetrics(resolveProjectId(args, "probeProjectRuntimeMetrics"))
        ));

        return pTools;
    }

    static Long resolveProjectId(com.fasterxml.jackson.databind.JsonNode args, String toolName) {
        if (args != null && args.hasNonNull("projectId")) {
            long explicit = args.path("projectId").asLong(0L);
            if (explicit > 0L) {
                return explicit;
            }
        }
        Long bound = TraceContext.getProjectId();
        if (bound != null && bound > 0L) {
            log.warn("工具 {} 漏传或传入非法 projectId，已安全回退至当前工单绑定 projectId={}", toolName, bound);
            return bound;
        }
        throw new BizException(ErrorCode.INVALID_ALERT_PAYLOAD,
                toolName + " 缺少必填参数 projectId（须为正整数）");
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

    /**
     * 通用外部项目深度只读取证工具集（包含 6 大通用深度探针 + SearchSop）
     */
    public List<ToolDefinition> projectTools() {
        return projectReadOnlyTools;
    }

    public List<ToolDefinition> allTools() {
        return allReadOnlyTools;
    }
}
