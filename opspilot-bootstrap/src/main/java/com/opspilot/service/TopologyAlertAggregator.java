package com.opspilot.service;

import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.common.enums.TicketEventType;
import com.opspilot.common.spi.TicketEventPublisher;
import com.opspilot.project.TargetProjectModels.ProjectProfileDto;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/**
 * P1-3 拓扑感知告警聚合器（Topology-Aware Alert Aggregation）：
 * - 在单指纹收敛之上增加一层依赖图聚合：
 *   当某项目下上游根因节点（如 db）在时间窗内已有活跃工单时，
 *   沿 dependsOn 传递依赖受其影响的下游节点（如 order-service / api-gw）再报告警时，
 *   不再新建噪音工单，而是直接并入上游根因工单（累加 alert_count + 记录连带影响事件）。
 * - BFS 遍历带 visited 集合防拓扑成环死循环；无项目或无上游活跃工单时直接放行正常建单。
 */
@Service
public class TopologyAlertAggregator {

    static final int DEFAULT_WINDOW_MINUTES = 15;

    private final JdbcTemplate jdbc;
    private final TicketEventPublisher eventPublisher;

    @Autowired
    public TopologyAlertAggregator(
            @Qualifier("opspilotJdbcTemplate") JdbcTemplate jdbc,
            @Autowired(required = false) TicketEventPublisher eventPublisher) {
        this.jdbc = jdbc;
        this.eventPublisher = eventPublisher;
    }

    public record AggregationMatch(
            Long rootTicketId,
            String rootTicketNo,
            String rootServiceName,
            String cascadingServiceName,
            int updatedAlertCount
    ) {
    }

    /**
     * 尝试把当前告警并入同项目上游根因活跃工单；无匹配返回 null。
     */
    public AggregationMatch tryAggregate(ProjectProfileDto profile, String incomingServiceName) {
        if (profile == null || profile.id() == null || profile.topology() == null || profile.topology().isEmpty()) {
            return null;
        }
        List<OpsTicket> active = findActiveTicketsByProject(profile.id(), DEFAULT_WINDOW_MINUTES);
        if (active.isEmpty()) {
            return null;
        }
        OpsTicket matchedRoot = findUpstreamActiveTicket(profile.topology(), incomingServiceName, active);
        if (matchedRoot == null) {
            return null;
        }
        jdbc.update("""
                UPDATE ops_ticket
                SET alert_count = alert_count + 1, last_fired_at = NOW(3)
                WHERE id = ? AND active_fingerprint IS NOT NULL
                """, matchedRoot.getId());
        Integer newCount = jdbc.queryForObject(
                "SELECT alert_count FROM ops_ticket WHERE id = ?", Integer.class, matchedRoot.getId());
        int safeCount = newCount == null ? (matchedRoot.getAlertCount() == null ? 1 : matchedRoot.getAlertCount() + 1) : newCount;
        if (eventPublisher != null) {
            eventPublisher.publish(matchedRoot.getId(), TicketEventType.THOUGHT, "TopologyAggregator", Map.of(
                    "thought", "拓扑感知聚合：下游服务「" + incomingServiceName + "」的告警已并入上游根因工单 "
                            + matchedRoot.getTicketNo() + "（" + matchedRoot.getServiceName() + "）",
                    "cascadingService", incomingServiceName,
                    "rootService", matchedRoot.getServiceName(),
                    "alertCount", safeCount
            ));
        }
        return new AggregationMatch(
                matchedRoot.getId(),
                matchedRoot.getTicketNo(),
                matchedRoot.getServiceName(),
                incomingServiceName,
                safeCount
        );
    }

    /**
     * 纯算法函数（便于单测）：沿 dependsOn 做带环保护 BFS，找到最早匹配上游活跃工单。
     */
    public static OpsTicket findUpstreamActiveTicket(
            List<TopologyNode> topology,
            String incomingServiceName,
            List<OpsTicket> activeTickets) {
        if (topology == null || topology.isEmpty() || activeTickets == null || activeTickets.isEmpty()) {
            return null;
        }
        if (incomingServiceName == null || incomingServiceName.isBlank()) {
            return null;
        }
        Map<String, TopologyNode> byId = new HashMap<>();
        for (TopologyNode n : topology) {
            if (n.id() != null) byId.put(n.id().toLowerCase(Locale.ROOT), n);
        }

        TopologyNode start = matchNode(topology, incomingServiceName);
        if (start == null || start.dependsOn() == null || start.dependsOn().isEmpty()) {
            return null;
        }

        // BFS 找所有传递上游依赖（排除自身）
        Set<String> upstreamIds = new LinkedHashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        for (String dep : start.dependsOn()) {
            if (dep != null && !dep.isBlank()) {
                queue.add(dep.toLowerCase(Locale.ROOT));
            }
        }
        String startId = start.id() == null ? "" : start.id().toLowerCase(Locale.ROOT);
        while (!queue.isEmpty()) {
            String curId = queue.poll();
            if (curId.equals(startId) || !upstreamIds.add(curId)) {
                continue;
            }
            TopologyNode node = byId.get(curId);
            if (node != null && node.dependsOn() != null) {
                for (String nextDep : node.dependsOn()) {
                    if (nextDep != null && !nextDep.isBlank()) {
                        queue.add(nextDep.toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        if (upstreamIds.isEmpty()) {
            return null;
        }

        // 按工单时间先后顺序匹配上游节点（优先并入最早出现的一级根因工单）
        for (OpsTicket t : activeTickets) {
            TopologyNode ticketNode = matchNode(topology, t.getServiceName());
            if (ticketNode != null && ticketNode.id() != null
                    && upstreamIds.contains(ticketNode.id().toLowerCase(Locale.ROOT))) {
                return t;
            }
        }
        return null;
    }

    static TopologyNode matchNode(List<TopologyNode> topology, String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return null;
        }
        String key = candidate.trim().toLowerCase(Locale.ROOT);
        for (TopologyNode n : topology) {
            if ((n.id() != null && n.id().trim().equalsIgnoreCase(key))
                    || (n.name() != null && n.name().trim().equalsIgnoreCase(key))
                    || (n.containerName() != null && n.containerName().trim().equalsIgnoreCase(key))) {
                return n;
            }
        }
        return null;
    }

    private List<OpsTicket> findActiveTicketsByProject(Long projectId, int windowMinutes) {
        LocalDateTime since = LocalDateTime.now().minusMinutes(windowMinutes);
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT id, ticket_no, service_name, alert_count, status
                    FROM ops_ticket
                    WHERE target_project_id = ?
                      AND active_fingerprint IS NOT NULL
                      AND create_time >= ?
                    ORDER BY create_time ASC
                    LIMIT 20
                    """, projectId, since);
            List<OpsTicket> list = new ArrayList<>(rows.size());
            for (Map<String, Object> r : rows) {
                OpsTicket t = new OpsTicket();
                t.setId(((Number) r.get("id")).longValue());
                t.setTicketNo(String.valueOf(r.get("ticket_no")));
                t.setServiceName(String.valueOf(r.get("service_name")));
                t.setAlertCount(r.get("alert_count") instanceof Number n ? n.intValue() : 1);
                t.setStatus(String.valueOf(r.get("status")));
                list.add(t);
            }
            return list;
        } catch (Exception ex) {
            return List.of();
        }
    }
}
