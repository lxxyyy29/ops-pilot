package com.opspilot.project;

import com.opspilot.project.TargetProjectModels.ComponentHealthStatus;
import com.opspilot.project.TargetProjectModels.ProbeOutcome;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 确定性依赖拓扑根因归约器：
 * 给定服务拓扑（含 dependsOn 有向依赖边）与实时探活结果：
 * - 在线节点 -> HEALTHY
 * - 离线且无任何离线依赖（或处于无外部根因的依赖环） -> ROOT_CAUSE_CANDIDATE（一级根因候选）
 * - 离线且存在至少一个离线下游依赖 -> CASCADING_IMPACT（连带受影响），并列出阻塞源节点名
 */
@Component
public class TopologyRootCauseReducer {

    public record ReductionResult(
            List<ComponentHealthStatus> components,
            List<ComponentHealthStatus> rootCauseCandidates,
            List<ComponentHealthStatus> cascadingNodes
    ) {
    }

    public ReductionResult reduce(List<TopologyNode> nodes, Map<String, ProbeOutcome> outcomes) {
        if (nodes == null || nodes.isEmpty()) {
            return new ReductionResult(List.of(), List.of(), List.of());
        }

        Map<String, TopologyNode> byId = new LinkedHashMap<>();
        for (TopologyNode node : nodes) {
            if (node.id() != null && !node.id().isBlank()) {
                byId.put(node.id(), node);
            }
        }

        // 1. 先找出所有处于离线状态的节点
        Set<String> downIds = new LinkedHashSet<>();
        for (TopologyNode node : nodes) {
            ProbeOutcome outcome = outcomes.get(node.id());
            if (outcome == null || !outcome.up()) {
                downIds.add(node.id());
            }
        }

        // 2. 第一轮归约：对每个离线节点收集其所有可达的离线依赖（BFS 防环）
        Map<String, Set<String>> reachableDownDeps = new LinkedHashMap<>();
        Set<String> directRootIds = new LinkedHashSet<>();

        for (String downId : downIds) {
            Set<String> downDeps = collectReachableDownDeps(downId, byId, downIds);
            reachableDownDeps.put(downId, downDeps);
            if (downDeps.isEmpty()) {
                directRootIds.add(downId);
            }
        }

        // 3. 环路兜底：如果某个离线节点的离线依赖集合里不包含任何 directRootIds，说明处于闭环，需兜底标为根因候选
        Set<String> effectiveRootIds = new LinkedHashSet<>(directRootIds);
        for (String downId : downIds) {
            if (effectiveRootIds.contains(downId)) {
                continue;
            }
            Set<String> downDeps = reachableDownDeps.getOrDefault(downId, Set.of());
            boolean hasExternalRoot = downDeps.stream().anyMatch(directRootIds::contains);
            if (!hasExternalRoot) {
                effectiveRootIds.add(downId);
            }
        }

        // 4. 组装最终每个节点的角色与 blockedBy 解释列表
        List<ComponentHealthStatus> all = new ArrayList<>(nodes.size());
        List<ComponentHealthStatus> roots = new ArrayList<>();
        List<ComponentHealthStatus> cascading = new ArrayList<>();

        for (TopologyNode node : nodes) {
            ProbeOutcome outcome = outcomes.getOrDefault(node.id(), new ProbeOutcome(false, 0L, "未探测"));
            if (outcome.up()) {
                all.add(toStatus(node, outcome, "HEALTHY", List.of()));
                continue;
            }

            if (effectiveRootIds.contains(node.id())) {
                ComponentHealthStatus status = toStatus(node, outcome, "ROOT_CAUSE_CANDIDATE", List.of());
                all.add(status);
                roots.add(status);
            } else {
                // 优先展示一级根因依赖，其次展示直接离线依赖
                Set<String> downDeps = reachableDownDeps.getOrDefault(node.id(), Set.of());
                List<String> blockers = new ArrayList<>();
                for (String depId : downDeps) {
                    if (effectiveRootIds.contains(depId)) {
                        TopologyNode depNode = byId.get(depId);
                        blockers.add(depNode != null ? depNode.name() : depId);
                    }
                }
                if (blockers.isEmpty()) {
                    for (String depId : node.safeDependsOn()) {
                        if (downIds.contains(depId)) {
                            TopologyNode depNode = byId.get(depId);
                            blockers.add(depNode != null ? depNode.name() : depId);
                        }
                    }
                }
                ComponentHealthStatus status = toStatus(node, outcome, "CASCADING_IMPACT", List.copyOf(blockers));
                all.add(status);
                cascading.add(status);
            }
        }

        return new ReductionResult(List.copyOf(all), List.copyOf(roots), List.copyOf(cascading));
    }

    private Set<String> collectReachableDownDeps(
            String startId,
            Map<String, TopologyNode> byId,
            Set<String> downIds) {
        Set<String> visited = new LinkedHashSet<>();
        Set<String> result = new LinkedHashSet<>();
        Deque<String> queue = new ArrayDeque<>();

        TopologyNode start = byId.get(startId);
        if (start == null) {
            return result;
        }
        for (String dep : start.safeDependsOn()) {
            if (!dep.equals(startId) && byId.containsKey(dep)) {
                queue.add(dep);
                visited.add(dep);
            }
        }

        while (!queue.isEmpty()) {
            String cur = queue.poll();
            if (downIds.contains(cur)) {
                result.add(cur);
            }
            TopologyNode curNode = byId.get(cur);
            if (curNode == null) {
                continue;
            }
            for (String next : curNode.safeDependsOn()) {
                if (!next.equals(startId) && byId.containsKey(next) && visited.add(next)) {
                    queue.add(next);
                }
            }
        }
        return result;
    }

    private static ComponentHealthStatus toStatus(
            TopologyNode node,
            ProbeOutcome outcome,
            String role,
            List<String> blockedBy) {
        return new ComponentHealthStatus(
                node.id(),
                node.name(),
                node.domain(),
                node.protocol(),
                node.endpoint(),
                node.containerName(),
                outcome.up(),
                outcome.latencyMs(),
                outcome.detail(),
                node.safeDependsOn(),
                role,
                blockedBy,
                node.dockerHint()
        );
    }
}
