package com.opspilot.service;

import com.opspilot.alert.entity.OpsTicket;
import com.opspilot.project.TargetProjectModels.TopologyNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TopologyAlertAggregatorTest {

    private TopologyNode node(String id, String name, String container, List<String> deps) {
        return new TopologyNode(id, name, "APP", "HTTP", "http://127.0.0.1:8080/health", container, true, deps, "");
    }

    @Test
    void foldsTransitiveDownstreamAlertIntoUpstreamRootTicket() {
        var topo = List.of(
                node("db", "主数据库", "mysql-db", List.of()),
                node("order", "订单服务", "order-svc", List.of("db")),
                node("gw", "网关服务", "api-gw", List.of("order")),
                node("report", "独立报表", "report-svc", List.of())
        );
        OpsTicket dbTicket = new OpsTicket();
        dbTicket.setId(1L);
        dbTicket.setTicketNo("OPS-DB-1");
        dbTicket.setServiceName("mysql-db"); // 用容器名匹配

        // 传递依赖：gw -> order -> db，应折叠进 OPS-DB-1
        OpsTicket matchGw = TopologyAlertAggregator.findUpstreamActiveTicket(topo, "gw", List.of(dbTicket));
        assertNotNull(matchGw);
        assertEquals("OPS-DB-1", matchGw.getTicketNo());

        // 独立无依赖服务不得误折叠
        assertNull(TopologyAlertAggregator.findUpstreamActiveTicket(topo, "report", List.of(dbTicket)));

        // 反向场景：若只有下游 gw 工单存在，新来的上游 db 告警不得折叠进下游
        OpsTicket gwTicket = new OpsTicket();
        gwTicket.setId(2L);
        gwTicket.setTicketNo("OPS-GW-1");
        gwTicket.setServiceName("gw");
        assertNull(TopologyAlertAggregator.findUpstreamActiveTicket(topo, "db", List.of(gwTicket)));
    }

    @Test
    void handlesCyclicTopologySafely() {
        var cyclic = List.of(
                node("a", "A", null, List.of("b")),
                node("b", "B", null, List.of("a"))
        );
        OpsTicket ticketA = new OpsTicket();
        ticketA.setId(10L);
        ticketA.setTicketNo("OPS-A");
        ticketA.setServiceName("a");

        assertNull(TopologyAlertAggregator.findUpstreamActiveTicket(cyclic, "a", List.of(ticketA)));
        assertEquals("OPS-A", TopologyAlertAggregator.findUpstreamActiveTicket(cyclic, "b", List.of(ticketA)).getTicketNo());
    }
}
