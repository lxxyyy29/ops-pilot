package com.opspilot.agent.orchestrator;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.opspilot.agent.toolkit.EvidenceLedger;
import com.opspilot.agent.toolkit.EvidenceLedger.EvidenceEntry;
import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.common.model.RcaVerdict;
import com.opspilot.common.model.RcaVerdict.CodeOrConfigLocation;
import com.opspilot.common.model.RcaVerdict.PrimaryRootCause;
import com.opspilot.common.model.RcaVerdict.RecommendedAction;
import com.opspilot.common.spi.ProjectProbePort.ContainerRuntimeInfo;
import com.opspilot.common.spi.ProjectProbePort.ProjectTopologyEvidence;
import com.opspilot.common.spi.ProjectProbePort.RootExceptionEvidence;
import com.opspilot.common.spi.ProjectProbePort.RuntimeMetricsEvidence;
import com.opspilot.common.spi.ProjectProbePort.SourceSnippetEvidence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 结构化「故障锁定结论卡（RcaVerdict）」解析、防幻觉校验与确定性合成器：
 * 1. AI 正常路径：优先解析模型输出中的 JSON 块，严格过滤伪造的 evidenceIds，并归一化枚举字段；
 *    若模型未附带 JSON 块，自动从本次真实采集的 EvidenceLedger 证据确定性合成 RcaVerdict。
 * 2. 规则降级路径：直接基于拓扑归约、容器退出码/OOM、4 语言根异常与脱敏源码窗口确定性产出 RcaVerdict + 可读摘要。
 */
@Component
public class RcaVerdictSynthesizer {

    private static final Logger log = LoggerFactory.getLogger(RcaVerdictSynthesizer.class);

    private static final Pattern JSON_FENCE_PATTERN = Pattern.compile(
            "```(?:json)?\\s*(\\{[\\s\\S]*?\"lockLevel\"[\\s\\S]*?})\\s*```",
            Pattern.CASE_INSENSITIVE
    );

    private static final Set<String> VALID_LOCK_LEVELS = Set.of(
            RcaVerdict.LEVEL_INFRA_CONTAINER,
            RcaVerdict.LEVEL_CONFIG,
            RcaVerdict.LEVEL_CODE_LINE,
            RcaVerdict.LEVEL_RESOURCE,
            RcaVerdict.LEVEL_EXTERNAL_DEP,
            RcaVerdict.LEVEL_INCONCLUSIVE
    );

    private static final Set<String> VALID_CONFIDENCES = Set.of(
            RcaVerdict.CONF_HIGH,
            RcaVerdict.CONF_MEDIUM,
            RcaVerdict.CONF_LOW
    );

    private static final Set<String> VALID_ACTION_TYPES = Set.of(
            RcaVerdict.ACTION_HITL_CONTAINER_START,
            RcaVerdict.ACTION_HITL_REMOTE_WEBHOOK,
            RcaVerdict.ACTION_CODE_FIX,
            RcaVerdict.ACTION_CONFIG_FIX,
            RcaVerdict.ACTION_MANUAL_CHECK
    );

    private final ObjectMapper objectMapper;

    public RcaVerdictSynthesizer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public record DeterministicProjectDiagnosis(
            RcaVerdict verdict,
            String verdictJson,
            String summaryText
    ) {
    }

    /**
     * 从 AI 最终报告 + EvidenceLedger 中提取或确定性合成结构化 RcaVerdict
     */
    public RcaVerdict extractOrSynthesize(String finalReport, EvidenceLedger ledger, OpsTicket ticket) {
        Set<String> validIds = ledger != null ? ledger.allIds() : Set.of();

        // 1. 优先尝试解析 LLM 产出的 JSON 块
        RcaVerdict parsed = tryParseFromReport(finalReport, validIds);
        if (parsed != null) {
            return enrichFromLedgerIfIncomplete(parsed, ledger);
        }

        // 2. 兜底：基于 EvidenceLedger 中已采集的通用项目探针证据确定性合成
        if (ledger != null && !ledger.isEmpty()) {
            DeterministicProjectDiagnosis synthesized = synthesizeFromLedger(ledger, finalReport, ticket);
            if (synthesized != null) {
                return synthesized.verdict();
            }
        }

        // 3. 最终兜底：包装为 INCONCLUSIVE
        List<String> evIds = new ArrayList<>(validIds);
        String summary = finalReport != null && !finalReport.isBlank()
                ? truncate(finalReport.trim(), 280)
                : "暂未采集到足以锁定单一故障层的现场证据，建议人工复查。";
        return new RcaVerdict(
                RcaVerdict.LEVEL_INCONCLUSIVE,
                RcaVerdict.CONF_LOW,
                new PrimaryRootCause(
                        ticket != null && ticket.getServiceName() != null ? ticket.getServiceName() : "unknown-service",
                        summary,
                        evIds
                ),
                List.of(),
                null,
                new RecommendedAction(RcaVerdict.ACTION_MANUAL_CHECK, "请查看时间线原始探针证据并结合业务日志进一步排查。")
        );
    }

    /**
     * 去除报告中附带的 ```json { "lockLevel": ... } ``` 原始块，使 rcaSummary 保持简洁可读
     */
    public String stripVerdictJsonBlock(String finalReport) {
        if (finalReport == null || finalReport.isBlank()) {
            return "";
        }
        String cleaned = JSON_FENCE_PATTERN.matcher(finalReport).replaceAll("").trim();
        return cleaned.isBlank() ? finalReport.trim() : cleaned;
    }

    public String toJson(RcaVerdict verdict) {
        if (verdict == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(verdict);
        } catch (Exception ex) {
            log.warn("RcaVerdict 序列化失败: {}", ex.getMessage());
            return null;
        }
    }

    /**
     * 确定性构建外部项目的结构化 RcaVerdict 与中文摘要（供规则降级引擎与 AI 兜底共用）
     */
    public DeterministicProjectDiagnosis buildDeterministicProjectVerdict(
            String projectLabel,
            ProjectTopologyEvidence topology,
            String topologyEvId,
            List<ContainerRuntimeInfo> containers,
            String containerEvId,
            List<RootExceptionEvidence> exceptions,
            String exceptionEvId,
            SourceSnippetEvidence snippet,
            String snippetEvId,
            String triggerReason) {
        return buildDeterministicProjectVerdict(
                projectLabel, topology, topologyEvId, containers, containerEvId,
                exceptions, exceptionEvId, snippet, snippetEvId, null, null, triggerReason);
    }

    public DeterministicProjectDiagnosis buildDeterministicProjectVerdict(
            String projectLabel,
            ProjectTopologyEvidence topology,
            String topologyEvId,
            List<ContainerRuntimeInfo> containers,
            String containerEvId,
            List<RootExceptionEvidence> exceptions,
            String exceptionEvId,
            SourceSnippetEvidence snippet,
            String snippetEvId,
            RuntimeMetricsEvidence metrics,
            String metricsEvId,
            String triggerReason) {

        List<String> evidenceIds = new ArrayList<>();
        if (topologyEvId != null) evidenceIds.add(topologyEvId);
        if (containerEvId != null) evidenceIds.add(containerEvId);
        if (exceptionEvId != null) evidenceIds.add(exceptionEvId);
        if (snippetEvId != null) evidenceIds.add(snippetEvId);
        if (metricsEvId != null) evidenceIds.add(metricsEvId);

        List<ContainerRuntimeInfo> safeContainers = containers != null ? containers : List.of();
        List<RootExceptionEvidence> safeExceptions = exceptions != null ? exceptions : List.of();
        List<String> cascading = topology != null && topology.cascadingNodeSummaries() != null
                ? topology.cascadingNodeSummaries()
                : List.of();

        // 只允许把「拓扑归约出的一级根因节点所绑定的容器」当作根因容器证据，
        // 防止未参与拓扑或已废弃的离线容器（如长期 Exited 的 ragent-redis）抢占根因。
        java.util.Set<String> rootCandidateContainerNames = new java.util.LinkedHashSet<>();
        if (topology != null && topology.rootCauseNodeIds() != null) {
            java.util.Map<String, String> containerMap = topology.containerNamesByNodeId() != null
                    ? topology.containerNamesByNodeId()
                    : java.util.Map.of();
            for (String rootId : topology.rootCauseNodeIds()) {
                String mapped = containerMap.get(rootId);
                if (mapped != null && !mapped.isBlank()) {
                    rootCandidateContainerNames.add(mapped.trim());
                }
                // 兼容未携带映射的旧拓扑证据：仅当容器名与根因节点 ID 完全一致时才允许对齐
                rootCandidateContainerNames.add(rootId);
            }
        }
        List<ContainerRuntimeInfo> relatedDownContainers = safeContainers.stream()
                .filter(c -> c.found() && !c.running() && rootCandidateContainerNames.contains(c.containerName()))
                .toList();

        // 仅 OOMKilled=true 才判定为 OOM；ExitCode=137 只说明收到 SIGKILL（可能为 docker stop 超时/人工强杀）
        // paused 容器在 Docker 中 Running 仍可能为 true，但进程已冻结，需要优先识别为暂停而不是“正常停止”
        ContainerRuntimeInfo pausedContainer = relatedDownContainers.stream()
                .filter(c -> (c.diagnosisTag() != null && c.diagnosisTag().toUpperCase(Locale.ROOT).contains("PAUSED"))
                        || "paused".equalsIgnoreCase(c.status()))
                .findFirst().orElse(null);
        ContainerRuntimeInfo oomContainer = relatedDownContainers.stream()
                .filter(ContainerRuntimeInfo::oomKilled)
                .findFirst().orElse(null);
        ContainerRuntimeInfo sigkillContainer = relatedDownContainers.stream()
                .filter(c -> !c.oomKilled() && c.exitCode() == 137)
                .findFirst().orElse(null);
        ContainerRuntimeInfo crashedContainer = relatedDownContainers.stream()
                .filter(c -> !c.oomKilled() && c.exitCode() != 0 && c.exitCode() != 137)
                .findFirst().orElse(null);
        ContainerRuntimeInfo stoppedContainer = relatedDownContainers.stream()
                .filter(c -> !c.oomKilled() && c.exitCode() == 0)
                .findFirst().orElse(null);
        ContainerRuntimeInfo primaryDownContainer = pausedContainer != null
                ? pausedContainer
                : (oomContainer != null
                ? oomContainer
                : (sigkillContainer != null ? sigkillContainer
                : (crashedContainer != null ? crashedContainer : stoppedContainer)));

        RootExceptionEvidence topException = safeExceptions.isEmpty() ? null : safeExceptions.get(0);
        boolean topExceptionCorroborated = topException != null
                && topException.sourceFile() != null && !topException.sourceFile().isBlank()
                && snippet != null && snippet.relativePath() != null
                && topException.sourceFile().equals(snippet.relativePath());
        CodeOrConfigLocation codeLoc = buildCodeLocation(topException, snippet);

        boolean hasDownRootNodes = topology != null
                && topology.rootCauseNodeNames() != null
                && !topology.rootCauseNodeNames().isEmpty();

        String lockLevel;
        String confidence;
        String target;
        String summary;
        String actionType;
        String actionSummary;

        boolean healthReachableButDown = primaryDownContainer == null
                && hasDownRootNodes
                && metrics != null
                && metrics.actuatorReachable();
        String rootProbeDetail = joinRootNodeDetails(topology);
        boolean topologyShowsHttpError = primaryDownContainer == null
                && hasDownRootNodes
                && looksLikeReachableHttpError(rootProbeDetail);
        boolean faultFlagOn = metrics != null && metrics.keyMetrics() != null
                && metrics.keyMetrics().entrySet().stream()
                .anyMatch(e -> (e.getKey().equals("fault_enabled") || e.getKey().endsWith("_fault_enabled"))
                        && "1".equals(e.getValue() != null ? e.getValue().trim() : ""));

        if (healthReachableButDown || topologyShowsHttpError) {
            String probeHttpLabel = extractHttpErrorLabel(rootProbeDetail);
            String httpErrorStatus;
            if (metrics != null && metrics.actuatorReachable() && metrics.actuatorStatus() != null) {
                httpErrorStatus = !"异常".equals(probeHttpLabel) && !metrics.actuatorStatus().contains(probeHttpLabel.replace("HTTP ", ""))
                        ? probeHttpLabel + "（" + metrics.actuatorStatus() + "）"
                        : metrics.actuatorStatus();
            } else {
                httpErrorStatus = probeHttpLabel;
            }
            if (topException != null) {
                if (isLikelyConfigError(topException)) {
                    lockLevel = RcaVerdict.LEVEL_CONFIG;
                    actionType = RcaVerdict.ACTION_CONFIG_FIX;
                } else if (isLikelyResourceError(topException)) {
                    lockLevel = RcaVerdict.LEVEL_RESOURCE;
                    actionType = RcaVerdict.ACTION_MANUAL_CHECK;
                } else if (isLikelyExternalDepError(topException)) {
                    lockLevel = RcaVerdict.LEVEL_EXTERNAL_DEP;
                    actionType = RcaVerdict.ACTION_MANUAL_CHECK;
                } else if (topException.sourceFile() != null && !topException.sourceFile().isBlank()) {
                    lockLevel = RcaVerdict.LEVEL_CODE_LINE;
                    actionType = RcaVerdict.ACTION_CODE_FIX;
                } else {
                    lockLevel = faultFlagOn ? RcaVerdict.LEVEL_CONFIG : RcaVerdict.LEVEL_RESOURCE;
                    actionType = RcaVerdict.ACTION_MANUAL_CHECK;
                }
                confidence = (topException.sourceFile() != null && topException.lineNumber() != null)
                        ? RcaVerdict.CONF_HIGH
                        : RcaVerdict.CONF_MEDIUM;
                target = topException.sourceFile() != null && !topException.sourceFile().isBlank()
                        ? topException.sourceFile() + (topException.lineNumber() != null ? ":" + topException.lineNumber() : "")
                        : String.join("、", topology.rootCauseNodeNames()) + "（" + topException.exceptionType() + "）";
                StringBuilder s = new StringBuilder();
                s.append("服务端口可达，但健康检查返回 ").append(httpErrorStatus)
                        .append("（非容器停止或端口不可达");
                if (!rootProbeDetail.isBlank() && metricsEvId == null) {
                    s.append("：").append(truncate(rootProbeDetail, 120));
                }
                String primaryEv = metricsEvId != null ? metricsEvId : topologyEvId;
                if (primaryEv != null) s.append("，依据 [").append(primaryEv).append("]");
                s.append("）");
                if (faultFlagOn) {
                    s.append("，且检测到 fault_enabled=1");
                }
                s.append("；日志中捕获报错 ").append(topException.exceptionType());
                if (topException.rootMessage() != null && !topException.rootMessage().isBlank()) {
                    s.append("：").append(truncate(topException.rootMessage(), 140));
                }
                if (exceptionEvId != null) s.append("（依据 [").append(exceptionEvId).append("]）");
                if (codeLoc != null && codeLoc.file() != null) {
                    s.append("，定位到 ").append(codeLoc.file())
                            .append(codeLoc.line() != null ? ":" + codeLoc.line() : "");
                }
                s.append("。");
                summary = s.toString();
                actionSummary = switch (actionType) {
                    case RcaVerdict.ACTION_CODE_FIX ->
                            "请核查 " + target + " 处理报错 " + topException.exceptionType() + "（系统只读定位，不会自动修改代码）。";
                    case RcaVerdict.ACTION_CONFIG_FIX ->
                            "请检查相关配置项，修复或复位后重新检查是否恢复。";
                    default ->
                            "服务进程还在运行但返回异常，请优先排查上述报错涉及的数据库、超时或依赖问题"
                                    + (faultFlagOn ? "，并确认故障开关是否已复位" : "") + "。";
                };
            } else {
                lockLevel = faultFlagOn ? RcaVerdict.LEVEL_CONFIG : RcaVerdict.LEVEL_RESOURCE;
                confidence = RcaVerdict.CONF_MEDIUM;
                target = String.join("、", topology.rootCauseNodeNames());
                StringBuilder s = new StringBuilder();
                s.append("服务端口可达，但健康检查返回 ").append(httpErrorStatus)
                        .append("（在线 ").append(topology.upCount()).append("/").append(topology.totalCount());
                if (!rootProbeDetail.isBlank()) {
                    s.append("，").append(truncate(rootProbeDetail, 140));
                }
                if (topologyEvId != null) s.append("，依据 [").append(topologyEvId).append("]");
                if (metricsEvId != null) s.append("、[").append(metricsEvId).append("]");
                s.append("）");
                if (faultFlagOn) s.append("，且检测到 fault_enabled=1");
                s.append("，非端口不可达或容器停止。");
                summary = s.toString();
                actionType = faultFlagOn ? RcaVerdict.ACTION_CONFIG_FIX : RcaVerdict.ACTION_MANUAL_CHECK;
                actionSummary = "服务进程在线但自检报错，请结合上方返回内容排查依赖或配置"
                        + (faultFlagOn ? "并确认故障开关是否已复位" : "") + "，修复后复查。";
                codeLoc = null;
            }
        } else if (primaryDownContainer != null || hasDownRootNodes) {
            lockLevel = RcaVerdict.LEVEL_INFRA_CONTAINER;
            confidence = (primaryDownContainer != null && primaryDownContainer.found())
                    ? RcaVerdict.CONF_HIGH
                    : RcaVerdict.CONF_MEDIUM;
            // 拓扑/容器级结论已足够明确时，只引用能对齐到项目源码窗口的根异常，
            // 避免把日志尾部遗留的第三方库历史异常（如 Redisson/Netty）误当作本次根因证据。
            RootExceptionEvidence supportingException = topExceptionCorroborated ? topException : null;
            if (supportingException == null) {
                codeLoc = null;
            }

            if (pausedContainer != null && primaryDownContainer == pausedContainer) {
                target = pausedContainer.containerName()
                        + (hasDownRootNodes ? " / " + String.join("、", topology.rootCauseNodeNames()) : "");
                StringBuilder s = new StringBuilder();
                s.append("一级根因锁定为底层容器/节点 ").append(pausedContainer.containerName())
                        .append(" 处于 docker pause 暂停状态（进程被冻结，端口可能仍可连接但无法响应请求）");
                if (containerEvId != null) s.append("（依据 [").append(containerEvId).append("]）");
                if (topologyEvId != null && hasDownRootNodes) {
                    s.append("，拓扑归约确认一级根因节点为 ")
                            .append(String.join("、", topology.rootCauseNodeNames()))
                            .append("（依据 [").append(topologyEvId).append("]）");
                }
                if (supportingException != null && exceptionEvId != null) {
                    s.append("；业务日志同步捕获底层根异常 ")
                            .append(supportingException.exceptionType())
                            .append("（依据 [").append(exceptionEvId).append("]）");
                }
                s.append("。");
                summary = s.toString();
                actionType = RcaVerdict.ACTION_MANUAL_CHECK;
                actionSummary = "确认暂停原因后对容器 `" + pausedContainer.containerName()
                        + "` 执行 docker unpause 解除冻结（或经 HITL 人工审批恢复），再复查上游服务是否恢复。";
            } else if (primaryDownContainer != null) {
                target = primaryDownContainer.containerName()
                        + (hasDownRootNodes ? " / " + String.join("、", topology.rootCauseNodeNames()) : "");
                boolean oomKilled = primaryDownContainer.oomKilled();
                boolean sigkillUnconfirmed = !oomKilled && primaryDownContainer.exitCode() == 137;
                String containerReason;
                if (oomKilled) {
                    containerReason = "发生 OOM 内存溢出被系统强杀（ExitCode=" + primaryDownContainer.exitCode() + "）";
                } else if (sigkillUnconfirmed) {
                    containerReason = "被 SIGKILL 强制终止（ExitCode=137，OOMKilled=false，常见于 docker stop 超时或人工强杀）";
                } else if (primaryDownContainer.exitCode() != 0) {
                    containerReason = "进程异常崩溃退出（ExitCode=" + primaryDownContainer.exitCode() + "）";
                } else {
                    containerReason = "处于人工停止/正常退出状态（ExitCode=0）";
                }
                StringBuilder s = new StringBuilder();
                s.append("一级根因锁定为底层容器/节点 ").append(primaryDownContainer.containerName())
                        .append(" ").append(containerReason);
                if (containerEvId != null) s.append("（依据 [").append(containerEvId).append("]）");
                if (topologyEvId != null && hasDownRootNodes) {
                    s.append("，拓扑归约确认一级根因节点为 ")
                            .append(String.join("、", topology.rootCauseNodeNames()))
                            .append("（依据 [").append(topologyEvId).append("]）");
                }
                if (supportingException != null && exceptionEvId != null) {
                    s.append("；业务日志同步捕获底层根异常 ")
                            .append(supportingException.exceptionType())
                            .append("（依据 [").append(exceptionEvId).append("]）");
                }
                s.append("。");
                summary = s.toString();
                actionType = RcaVerdict.ACTION_HITL_CONTAINER_START;
                actionSummary = oomKilled
                        ? "建议调大容器 " + primaryDownContainer.containerName() + " 内存限额后通过 HITL 审批重启容器并复查上游恢复。"
                        : (sigkillUnconfirmed
                                ? "ExitCode=137 但 OOMKilled=false，建议先核对容器退出日志与是否人工停止/超时强杀，再通过 HITL 审批重启容器 `"
                                        + primaryDownContainer.containerName() + "` 并复查上游恢复。"
                                : "建议核对容器退出日志后，通过 HITL 审批启动容器 `" + primaryDownContainer.containerName() + "` 并由 VerifierAgent 复查翻绿。");
            } else {
                target = String.join("、", topology.rootCauseNodeNames());
                RootExceptionEvidence fallbackEx = supportingException != null ? supportingException : topException;
                boolean exShowsHttpOrTimeout = fallbackEx != null && exceptionShowsServiceResponded(fallbackEx);
                if (exShowsHttpOrTimeout) {
                    if (isLikelyConfigError(fallbackEx)) {
                        lockLevel = RcaVerdict.LEVEL_CONFIG;
                        actionType = RcaVerdict.ACTION_CONFIG_FIX;
                    } else if (isLikelyResourceError(fallbackEx)) {
                        lockLevel = RcaVerdict.LEVEL_RESOURCE;
                        actionType = RcaVerdict.ACTION_MANUAL_CHECK;
                    } else {
                        lockLevel = RcaVerdict.LEVEL_EXTERNAL_DEP;
                        actionType = RcaVerdict.ACTION_MANUAL_CHECK;
                    }
                    StringBuilder s = new StringBuilder();
                    s.append(target).append(" 状态异常（在线 ").append(topology.upCount()).append("/").append(topology.totalCount())
                            .append("，依据 [").append(topologyEvId).append("]），日志捕获报错 ")
                            .append(fallbackEx.exceptionType());
                    if (fallbackEx.rootMessage() != null && !fallbackEx.rootMessage().isBlank()) {
                        s.append("：").append(truncate(fallbackEx.rootMessage(), 140));
                    }
                    if (exceptionEvId != null) {
                        s.append("（依据 [").append(exceptionEvId).append("]）");
                    }
                    s.append("，请优先排查该报错原因（非单纯端口未启动）。");
                    summary = s.toString();
                    actionSummary = "请根据日志报错优先检查对应的数据库、超时或依赖问题，修复后重新检查。";
                } else {
                    StringBuilder s = new StringBuilder();
                    s.append("排查确认主要异常节点为 ").append(target);
                    if (!rootProbeDetail.isBlank()) {
                        s.append("（").append(truncate(rootProbeDetail, 120)).append("，");
                    } else {
                        s.append(" 不可达（");
                    }
                    s.append("在线 ").append(topology.upCount()).append("/").append(topology.totalCount())
                            .append("，依据 [").append(topologyEvId).append("]）");
                    if (supportingException != null && exceptionEvId != null) {
                        s.append("，同时捕获报错 ").append(supportingException.exceptionType());
                        if (supportingException.rootMessage() != null && !supportingException.rootMessage().isBlank()) {
                            s.append("：").append(truncate(supportingException.rootMessage(), 120));
                        }
                        s.append("（依据 [").append(exceptionEvId).append("]）");
                    }
                    s.append("。");
                    summary = s.toString();
                    actionType = RcaVerdict.ACTION_MANUAL_CHECK;
                    actionSummary = "优先检查并恢复 " + target + " 的进程或端口监听，再复查受影响的上游服务。";
                }
            }
        } else if (topException != null) {
            boolean isConfigError = isLikelyConfigError(topException);
            boolean isExternalDep = isLikelyExternalDepError(topException);
            boolean isResourceError = isLikelyResourceError(topException);

            if (isConfigError) {
                lockLevel = RcaVerdict.LEVEL_CONFIG;
                actionType = RcaVerdict.ACTION_CONFIG_FIX;
            } else if (isResourceError) {
                lockLevel = RcaVerdict.LEVEL_RESOURCE;
                actionType = RcaVerdict.ACTION_MANUAL_CHECK;
            } else if (isExternalDep) {
                lockLevel = RcaVerdict.LEVEL_EXTERNAL_DEP;
                actionType = RcaVerdict.ACTION_MANUAL_CHECK;
            } else if (topException.sourceFile() != null && !topException.sourceFile().isBlank()) {
                lockLevel = RcaVerdict.LEVEL_CODE_LINE;
                actionType = RcaVerdict.ACTION_CODE_FIX;
            } else {
                lockLevel = RcaVerdict.LEVEL_EXTERNAL_DEP;
                actionType = RcaVerdict.ACTION_MANUAL_CHECK;
            }

            confidence = (topException.sourceFile() != null && topException.lineNumber() != null)
                    ? RcaVerdict.CONF_HIGH
                    : RcaVerdict.CONF_MEDIUM;

            target = topException.sourceFile() != null && !topException.sourceFile().isBlank()
                    ? topException.sourceFile() + (topException.lineNumber() != null ? ":" + topException.lineNumber() : "")
                    : topException.exceptionType();

            StringBuilder s = new StringBuilder();
            s.append("从日志源 ").append(topException.sourceName())
                    .append("（").append(topException.language()).append("）锁定底层根异常 ")
                    .append(topException.exceptionType());
            if (topException.rootMessage() != null && !topException.rootMessage().isBlank()) {
                s.append("：").append(truncate(topException.rootMessage(), 140));
            }
            if (exceptionEvId != null) {
                s.append("（依据 [").append(exceptionEvId).append("]）");
            }
            if (codeLoc != null && codeLoc.file() != null) {
                s.append("，精准定位到 ").append(codeLoc.file())
                        .append(codeLoc.line() != null ? ":" + codeLoc.line() : "");
                if (snippetEvId != null) {
                    s.append("（脱敏上下文见 [").append(snippetEvId).append("]）");
                }
            }
            s.append("。");
            summary = s.toString();

            actionSummary = switch (actionType) {
                case RcaVerdict.ACTION_CODE_FIX ->
                        "请定位至 " + target + " 修复根异常 `" + topException.exceptionType() + "`（系统严禁自动改盘，仅提供只读定位建议）。";
                case RcaVerdict.ACTION_CONFIG_FIX ->
                        "请核对目标项目配置文件（如数据源/Redis/认证项）并修正错误配置后重启服务。";
                default ->
                        "请检查异常涉及的外部依赖连通性或资源配额，处理完成后重新执行项目巡检复查。";
            };
        } else {
            lockLevel = RcaVerdict.LEVEL_INCONCLUSIVE;
            confidence = RcaVerdict.CONF_LOW;
            target = topology != null ? topology.displayName() : projectLabel;
            summary = topology != null
                    ? "当前项目拓扑在线 " + topology.upCount() + "/" + topology.totalCount()
                    + "（依据 [" + topologyEvId + "]），日志源中未捕获结构化异常栈，暂未发现明确硬故障。"
                    : "当前未采集到足以锁定根因的故障证据，请人工结合监控与日志复查。";
            actionType = RcaVerdict.ACTION_MANUAL_CHECK;
            actionSummary = "当前巡检未发现离线节点或明显根异常，建议确认告警触发条件或补充业务日志源后再诊断。";
        }

        RcaVerdict verdict = new RcaVerdict(
                lockLevel,
                confidence,
                new PrimaryRootCause(target, summary, evidenceIds),
                cascading,
                codeLoc,
                new RecommendedAction(actionType, actionSummary)
        );

        StringBuilder report = new StringBuilder();
        if (triggerReason != null && !triggerReason.isBlank()) {
            report.append("【规则排查结论（未用 AI）】\n");
            report.append("- 说明：").append(humanizeTriggerReason(triggerReason)).append("\n");
        } else {
            report.append("【项目排查结论】\n");
        }
        report.append("- 问题类型：").append(humanizeLockLevel(lockLevel))
                .append("（把握程度：").append(humanizeConfidence(confidence)).append("）\n");
        report.append("- 主要故障对象：").append(target).append("\n");
        report.append("- 核心结论：").append(summary).append("\n");
        if (!cascading.isEmpty()) {
            report.append("- 受连带影响的服务（").append(cascading.size()).append(" 个）：")
                    .append(String.join("；", cascading)).append("\n");
        }
        if (codeLoc != null && codeLoc.file() != null) {
            report.append("- 代码/配置位置：").append(codeLoc.file())
                    .append(codeLoc.line() != null ? ":" + codeLoc.line() : "")
                    .append("（").append(codeLoc.language()).append("）\n");
        }
        report.append("- 建议操作：").append(humanizeActionType(actionType)).append(" · ").append(actionSummary);

        return new DeterministicProjectDiagnosis(verdict, toJson(verdict), report.toString());
    }

    private RcaVerdict tryParseFromReport(String finalReport, Set<String> validIds) {
        if (finalReport == null || finalReport.isBlank()) {
            return null;
        }
        String jsonCandidate = null;
        Matcher fenceMatcher = JSON_FENCE_PATTERN.matcher(finalReport);
        if (fenceMatcher.find()) {
            jsonCandidate = fenceMatcher.group(1);
        } else {
            int lockIdx = finalReport.indexOf("\"lockLevel\"");
            if (lockIdx >= 0) {
                int start = finalReport.lastIndexOf('{', lockIdx);
                int end = finalReport.lastIndexOf('}');
                if (start >= 0 && end > start) {
                    jsonCandidate = finalReport.substring(start, end + 1);
                }
            }
        }
        if (jsonCandidate == null || jsonCandidate.isBlank()) {
            return null;
        }

        try {
            JsonNode root = objectMapper.readTree(jsonCandidate);
            if (!root.isObject() || !root.has("lockLevel")) {
                return null;
            }

            String lockLevel = normalizeEnum(root.path("lockLevel").asText(""), VALID_LOCK_LEVELS, RcaVerdict.LEVEL_INCONCLUSIVE);
            String confidence = normalizeEnum(root.path("confidence").asText(""), VALID_CONFIDENCES, RcaVerdict.CONF_MEDIUM);

            JsonNode primaryNode = root.path("primaryRootCause");
            String target = primaryNode.path("target").asText("").trim();
            String summary = primaryNode.path("summary").asText("").trim();
            if (target.isBlank()) {
                target = "待进一步确认的目标组件";
            }
            if (summary.isBlank()) {
                summary = truncate(stripVerdictJsonBlock(finalReport), 240);
            }

            // 严格防幻觉：只允许保留 EvidenceLedger 中真实存在的 EV-x 编号
            LinkedHashSet<String> checkedEvIds = new LinkedHashSet<>();
            JsonNode evArr = primaryNode.path("evidenceIds");
            if (evArr.isArray()) {
                for (JsonNode n : evArr) {
                    String raw = n.asText("").trim().replace("[", "").replace("]", "");
                    if (!raw.isBlank() && (validIds.isEmpty() || validIds.contains(raw))) {
                        checkedEvIds.add(raw);
                    }
                }
            }
            if (checkedEvIds.isEmpty()) {
                for (String ref : EvidenceLedger.extractReferencedIds(summary + "\n" + finalReport)) {
                    if (validIds.isEmpty() || validIds.contains(ref)) {
                        checkedEvIds.add(ref);
                    }
                }
            }
            if (checkedEvIds.isEmpty() && !validIds.isEmpty()) {
                checkedEvIds.addAll(validIds);
            }

            List<String> cascading = new ArrayList<>();
            JsonNode cascNode = root.path("cascadingImpacts");
            if (cascNode.isArray()) {
                for (JsonNode n : cascNode) {
                    String item = n.asText("").trim();
                    if (!item.isBlank()) {
                        cascading.add(item);
                    }
                }
            }

            CodeOrConfigLocation codeLoc = null;
            JsonNode locNode = root.path("codeOrConfigLocation");
            if (locNode.isObject() && !locNode.isEmpty()) {
                String lang = locNode.path("language").asText("").trim();
                String file = locNode.path("file").isNull() ? null : blankToNull(locNode.path("file").asText(""));
                Integer line = locNode.hasNonNull("line") && locNode.path("line").isInt()
                        ? locNode.path("line").asInt()
                        : null;
                String snippet = locNode.path("snippet").isNull() ? null : blankToNull(locNode.path("snippet").asText(""));
                if (file != null || snippet != null) {
                    codeLoc = new CodeOrConfigLocation(
                            lang.isBlank() ? "CONFIG" : lang.toUpperCase(Locale.ROOT),
                            file,
                            line,
                            snippet
                    );
                }
            }

            JsonNode actNode = root.path("recommendedAction");
            String actType = normalizeEnum(actNode.path("type").asText(""), VALID_ACTION_TYPES, RcaVerdict.ACTION_MANUAL_CHECK);
            String actSummary = actNode.path("summary").asText("").trim();
            if (actSummary.isBlank()) {
                actSummary = "请结合上方证据与定位结果进行针对性处置。";
            }

            return new RcaVerdict(
                    lockLevel,
                    confidence,
                    new PrimaryRootCause(target, summary, List.copyOf(checkedEvIds)),
                    List.copyOf(cascading),
                    codeLoc,
                    new RecommendedAction(actType, actSummary)
            );
        } catch (Exception ex) {
            log.warn("解析 LLM 输出中的 RcaVerdict JSON 失败，将自动走证据台账确定性兜底合成: {}", ex.getMessage());
            return null;
        }
    }

    /**
     * 若模型返回的 codeOrConfigLocation 缺少源码片段，但证据台账里已实际读取到脱敏代码窗口，则自动补全
     */
    private RcaVerdict enrichFromLedgerIfIncomplete(RcaVerdict verdict, EvidenceLedger ledger) {
        if (ledger == null || ledger.isEmpty()) {
            return verdict;
        }
        if (verdict.codeOrConfigLocation() != null && verdict.codeOrConfigLocation().snippet() != null) {
            return verdict;
        }
        SourceSnippetEvidence snippet = findLatestSnippet(ledger);
        if (snippet == null || snippet.content() == null || snippet.content().isBlank()) {
            return verdict;
        }
        CodeOrConfigLocation existing = verdict.codeOrConfigLocation();
        String lang = existing != null && existing.language() != null
                ? existing.language()
                : guessLanguageFromFile(snippet.relativePath());
        String file = existing != null && existing.file() != null ? existing.file() : snippet.relativePath();
        Integer line = existing != null && existing.line() != null ? existing.line() : snippet.focusLine();
        CodeOrConfigLocation merged = new CodeOrConfigLocation(lang, file, line, snippet.content());
        return new RcaVerdict(
                verdict.lockLevel(),
                verdict.confidence(),
                verdict.primaryRootCause(),
                verdict.cascadingImpacts(),
                merged,
                verdict.recommendedAction()
        );
    }

    private DeterministicProjectDiagnosis synthesizeFromLedger(
            EvidenceLedger ledger,
            String finalReport,
            OpsTicket ticket) {
        ProjectTopologyEvidence topology = null;
        String topologyEvId = null;
        List<ContainerRuntimeInfo> containers = List.of();
        String containerEvId = null;
        List<RootExceptionEvidence> exceptions = List.of();
        String exceptionEvId = null;
        SourceSnippetEvidence snippet = null;
        String snippetEvId = null;
        RuntimeMetricsEvidence metrics = null;
        String metricsEvId = null;

        for (EvidenceEntry entry : ledger.snapshot()) {
            switch (entry.toolName()) {
                case "probeProjectTopology" -> {
                    topology = convertSafe(entry.result(), ProjectTopologyEvidence.class);
                    if (topology != null) topologyEvId = entry.evidenceId();
                }
                case "inspectProjectContainers" -> {
                    List<ContainerRuntimeInfo> parsed = convertListSafe(entry.result(), new TypeReference<>() {});
                    if (parsed != null) {
                        containers = parsed;
                        containerEvId = entry.evidenceId();
                    }
                }
                case "extractProjectRootExceptions" -> {
                    List<RootExceptionEvidence> parsed = convertListSafe(entry.result(), new TypeReference<>() {});
                    if (parsed != null) {
                        exceptions = parsed;
                        exceptionEvId = entry.evidenceId();
                    }
                }
                case "readProjectSourceOrConfig" -> {
                    SourceSnippetEvidence parsed = convertSafe(entry.result(), SourceSnippetEvidence.class);
                    if (parsed != null) {
                        snippet = parsed;
                        snippetEvId = entry.evidenceId();
                    }
                }
                case "probeProjectRuntimeMetrics" -> {
                    RuntimeMetricsEvidence parsed = convertSafe(entry.result(), RuntimeMetricsEvidence.class);
                    if (parsed != null) {
                        metrics = parsed;
                        metricsEvId = entry.evidenceId();
                    }
                }
                default -> {
                    // ignore other tools
                }
            }
        }

        if (topology == null && containers.isEmpty() && exceptions.isEmpty() && snippet == null && metrics == null) {
            return null;
        }
        String label = ticket != null && ticket.getServiceName() != null ? ticket.getServiceName() : "external-project";
        return buildDeterministicProjectVerdict(
                label, topology, topologyEvId, containers, containerEvId, exceptions, exceptionEvId, snippet, snippetEvId, metrics, metricsEvId, null);
    }

    private SourceSnippetEvidence findLatestSnippet(EvidenceLedger ledger) {
        SourceSnippetEvidence latest = null;
        for (EvidenceEntry entry : ledger.snapshot()) {
            if ("readProjectSourceOrConfig".equals(entry.toolName())) {
                SourceSnippetEvidence parsed = convertSafe(entry.result(), SourceSnippetEvidence.class);
                if (parsed != null) {
                    latest = parsed;
                }
            }
        }
        return latest;
    }

    private CodeOrConfigLocation buildCodeLocation(RootExceptionEvidence topEx, SourceSnippetEvidence snippet) {
        if (snippet != null && snippet.relativePath() != null) {
            String lang = topEx != null && topEx.language() != null
                    ? topEx.language()
                    : guessLanguageFromFile(snippet.relativePath());
            Integer line = snippet.focusLine() > 0
                    ? snippet.focusLine()
                    : (topEx != null ? topEx.lineNumber() : null);
            return new CodeOrConfigLocation(lang, snippet.relativePath(), line, snippet.content());
        }
        if (topEx != null && topEx.sourceFile() != null && !topEx.sourceFile().isBlank()) {
            return new CodeOrConfigLocation(
                    topEx.language() != null ? topEx.language() : guessLanguageFromFile(topEx.sourceFile()),
                    topEx.sourceFile(),
                    topEx.lineNumber(),
                    null
            );
        }
        return null;
    }

    private static boolean isLikelyConfigError(RootExceptionEvidence ex) {
        String combined = ((ex.exceptionType() != null ? ex.exceptionType() : "") + " "
                + (ex.rootMessage() != null ? ex.rootMessage() : "")).toLowerCase(Locale.ROOT);
        return combined.contains("authentication failed")
                || combined.contains("access denied")
                || combined.contains("invalid password")
                || combined.contains("yaml")
                || combined.contains("properties")
                || combined.contains("placeholder")
                || combined.contains("noauth")
                || combined.contains("unknown database")
                || combined.contains("beancreationexception") && combined.contains("configuration");
    }

    private static boolean isLikelyExternalDepError(RootExceptionEvidence ex) {
        String combined = ((ex.exceptionType() != null ? ex.exceptionType() : "") + " "
                + (ex.rootMessage() != null ? ex.rootMessage() : "")).toLowerCase(Locale.ROOT);
        return combined.contains("connection refused")
                || combined.contains("connectexception")
                || combined.contains("unknownhost")
                || combined.contains("timed out")
                || combined.contains("timeout")
                || combined.contains("psqlexception")
                || combined.contains("redisconnection")
                || combined.contains("econnrefused");
    }

    private static boolean isLikelyResourceError(RootExceptionEvidence ex) {
        String combined = ((ex.exceptionType() != null ? ex.exceptionType() : "") + " "
                + (ex.rootMessage() != null ? ex.rootMessage() : "")).toLowerCase(Locale.ROOT);
        return combined.contains("outofmemoryerror")
                || combined.contains("oom")
                || combined.contains("too many open files")
                || combined.contains("no space left")
                || combined.contains("pool exhausted")
                || combined.contains("database is locked")
                || combined.contains("table write lock");
    }

    private static String guessLanguageFromFile(String file) {
        if (file == null) return "CONFIG";
        String lower = file.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".java") || lower.endsWith(".kt")) return "JAVA";
        if (lower.endsWith(".py")) return "PYTHON";
        if (lower.endsWith(".ts") || lower.endsWith(".tsx") || lower.endsWith(".js") || lower.endsWith(".mjs")) return "NODE";
        if (lower.endsWith(".go")) return "GO";
        if (lower.endsWith(".php")) return "PHP";
        return "CONFIG";
    }

    private <T> T convertSafe(Object raw, Class<T> clazz) {
        if (raw == null) return null;
        if (clazz.isInstance(raw)) return clazz.cast(raw);
        try {
            return objectMapper.convertValue(raw, clazz);
        } catch (Exception ignored) {
            return null;
        }
    }

    private <T> List<T> convertListSafe(Object raw, TypeReference<List<T>> typeRef) {
        if (raw == null) return null;
        try {
            return objectMapper.convertValue(raw, typeRef);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String normalizeEnum(String raw, Set<String> allowed, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return allowed.contains(upper) ? upper : fallback;
    }

    private static String blankToNull(String val) {
        return (val == null || val.isBlank()) ? null : val.trim();
    }

    public static String humanizeTriggerReason(String raw) {
        if (raw == null || raw.isBlank()) {
            return "未填 AI Key（去设置填，可选）";
        }
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.contains("opspilot_llm_api_key") || lower.contains("未填 ai key") || lower.contains("未配置密钥") || lower.contains("api key")) {
            return "未填 AI Key（去设置填，可选）";
        }
        if (lower.contains("circuit") || lower.contains("熔断") || lower.contains("open 态")) {
            return "AI 服务暂时不可用，已自动改用本地规则排查";
        }
        if (lower.contains("http 401") || lower.contains("401")) {
            return "AI Key 无效或已过期，请到设置里检查";
        }
        if (lower.contains("http 429") || lower.contains("429") || lower.contains("限流")) {
            return "AI 服务请求太频繁，已自动改用本地规则排查";
        }
        return raw.replace("OPSPILOT_LLM_API_KEY", "AI Key")
                .replace("RULE_DEGRADED", "规则兜底");
    }

    private static String humanizeLockLevel(String level) {
        if (level == null) return "待进一步确认";
        return switch (level) {
            case RcaVerdict.LEVEL_INFRA_CONTAINER -> "底层服务或容器异常";
            case RcaVerdict.LEVEL_CONFIG -> "配置问题";
            case RcaVerdict.LEVEL_CODE_LINE -> "代码报错";
            case RcaVerdict.LEVEL_RESOURCE -> "资源或依赖响应异常";
            case RcaVerdict.LEVEL_EXTERNAL_DEP -> "外部依赖异常";
            default -> "暂未发现明显硬故障";
        };
    }

    private static String humanizeConfidence(String confidence) {
        if (confidence == null) return "待确认";
        return switch (confidence) {
            case RcaVerdict.CONF_HIGH -> "比较确定";
            case RcaVerdict.CONF_MEDIUM -> "较可能";
            default -> "待进一步确认";
        };
    }

    private static String humanizeActionType(String actionType) {
        if (actionType == null) return "建议人工检查";
        return switch (actionType) {
            case RcaVerdict.ACTION_HITL_CONTAINER_START -> "建议启动容器（需你确认）";
            case RcaVerdict.ACTION_HITL_REMOTE_WEBHOOK -> "建议执行恢复接口（需你确认）";
            case RcaVerdict.ACTION_CODE_FIX -> "需要修改代码";
            case RcaVerdict.ACTION_CONFIG_FIX -> "需要检查配置";
            default -> "建议人工检查";
        };
    }

    private static String joinRootNodeDetails(ProjectTopologyEvidence topology) {
        if (topology == null || topology.rootCauseNodeDetails() == null || topology.rootCauseNodeDetails().isEmpty()) {
            return "";
        }
        List<String> list = new ArrayList<>();
        for (String v : topology.rootCauseNodeDetails().values()) {
            if (v != null && !v.isBlank()) {
                list.add(v.trim());
            }
        }
        return String.join("；", list);
    }

    private static boolean looksLikeReachableHttpError(String detail) {
        if (detail == null || detail.isBlank()) return false;
        return detail.contains("服务在线但")
                || detail.contains("健康检查返回 HTTP")
                || detail.contains("响应异常（HTTP")
                || detail.contains("HTTP 503")
                || detail.contains("HTTP 500")
                || detail.contains("HTTP 502")
                || detail.contains("HTTP 504");
    }

    private static String extractHttpErrorLabel(String detail) {
        if (detail == null || detail.isBlank()) return "异常";
        Matcher m = Pattern.compile("HTTP\\s*(\\d{3})").matcher(detail);
        if (m.find()) {
            return "HTTP " + m.group(1);
        }
        return "异常";
    }

    private static boolean exceptionShowsServiceResponded(RootExceptionEvidence ex) {
        String combined = ((ex.exceptionType() != null ? ex.exceptionType() : "") + " "
                + (ex.rootMessage() != null ? ex.rootMessage() : "")).toLowerCase(Locale.ROOT);
        return combined.contains("503")
                || combined.contains("500")
                || combined.contains("502")
                || combined.contains("504")
                || combined.contains("timeout")
                || combined.contains("timed out")
                || combined.contains("database")
                || combined.contains("sql")
                || combined.contains("pool exhausted");
    }

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) return s == null ? "" : s;
        return s.substring(0, maxLen) + "...";
    }
}
