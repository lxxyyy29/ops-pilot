package com.opspilot.config;

import com.opspilot.alert.cache.TicketQueryCacheService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 演示档幂等数据种子（仅当 opspilot.demo.enabled=true 时执行，生产默认关闭）：
 * - 预置 2 张结构化演示工单（OPS-DEMO-001 待审批 / OPS-DEMO-002 已闭环）
 * - 预置 3 条关联通用信号（health / jsonlog / prometheus）与 1 张固化 HITL 审批单
 * - 首次启动即可在控制台、证据 API 与 MCP 中看到完整证据链，无需先手工灌数。
 */
@Component
@Order(200)
@ConditionalOnProperty(name = "opspilot.demo.enabled", havingValue = "true")
public class DemoSeedRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoSeedRunner.class);
    private static final long DEMO_ACTION_ID = 900_000_000_000_000_001L;

    private final JdbcTemplate jdbc;
    private final TicketQueryCacheService ticketQueryCacheService;

    public DemoSeedRunner(
            @Qualifier("opspilotJdbcTemplate") JdbcTemplate jdbc,
            @Autowired(required = false) TicketQueryCacheService ticketQueryCacheService) {
        this.jdbc = jdbc;
        this.ticketQueryCacheService = ticketQueryCacheService;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            Integer existing = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM ops_ticket WHERE ticket_no = 'OPS-DEMO-001'", Integer.class);
            if (existing == null || existing == 0) {
                seedDemoTicket1();
                seedDemoTicket2();
                log.info("演示档数据种子初始化完成（OPS-DEMO-001 / OPS-DEMO-002 + 3 条关联信号）");
            } else {
                log.info("演示种子已存在（OPS-DEMO-001），跳过重复插入");
            }
            // 无论是否新建，都同步注册进 Redisson 布隆过滤器（避免早于种子初始化或 Redis 重置后被误拦）
            if (ticketQueryCacheService != null) {
                ticketQueryCacheService.registerTicketNo("OPS-DEMO-001");
                ticketQueryCacheService.registerTicketNo("OPS-DEMO-002");
            }
        } catch (Exception ex) {
            log.warn("演示档数据种子初始化失败（不影响正常启动）: {}", ex.getMessage());
        }
    }

    private void seedDemoTicket1() {
        String verdictJson = """
                {"lockLevel":"RESOURCE","confidence":"HIGH","primaryRootCause":{"target":"demo-mysql:opspilot_sim","summary":"HikariCP 连接池被慢 SQL 占满（active=5/5, waiting=14）[EV-1][EV-2]","evidenceIds":["EV-1","EV-2"]},"cascadingImpacts":["demo-order-service /api/orders 响应超时"],"codeOrConfigLocation":null,"recommendedAction":{"type":"MANUAL_CHECK","summary":"通过 HITL 审批终止阻塞慢 SQL 会话（仅演示工单）"}}
                """.trim();
        String evidenceJson = """
                [{"evidenceId":"EV-1","toolName":"getHikariPoolMetrics","summary":"active=5, idle=0, waiting=14, maxPoolSize=5"},{"evidenceId":"EV-2","toolName":"queryActiveSlowSql","summary":"processId=1042 SELECT SLEEP(30) FROM sim_order (executing 28s)"}]
                """.trim();
        jdbc.update("""
                INSERT INTO ops_ticket
                    (ticket_no, service_name, alert_fingerprint, active_fingerprint, fault_domain, severity, status,
                     diagnosis_mode, alert_count, last_fired_at, alert_payload, rca_summary, rca_verdict_json,
                     evidence_snapshot, version)
                VALUES
                    ('OPS-DEMO-001', 'demo-order-service', 'demo-fp-hikari-001', 'demo-fp-hikari-001', 'DB', 'P0', 'PENDING_APPROVAL',
                     'AI', 7, NOW(3), '{"summary":"HikariCP connection timeout on demo-order-service"}',
                     '【演示工单】连接池被慢 SQL（processId=1042）占满 [EV-1][EV-2]，已固化高危审批单等待人工确认。',
                     ?, ?, 0)
                """, verdictJson, evidenceJson);

        List<Long> ids = jdbc.queryForList(
                "SELECT id FROM ops_ticket WHERE ticket_no = 'OPS-DEMO-001'", Long.class);
        if (ids.isEmpty()) {
            return;
        }
        Long ticketId = ids.get(0);

        jdbc.update("""
                INSERT IGNORE INTO ops_ticket_action
                    (id, ticket_id, tool_name, tool_params_json, risk_level, approval_status, expire_time)
                VALUES
                    (?, ?, 'killSlowQuery', '{"processId":1042}', 'CRITICAL', 'WAITING', DATE_ADD(NOW(3), INTERVAL 24 HOUR))
                """, DEMO_ACTION_ID, ticketId);

        jdbc.update("""
                INSERT INTO ops_ticket_event (ticket_id, event_type, agent_name, payload_json)
                VALUES
                    (?, 'state_change', 'System', '{"fromStatus":"PENDING","toStatus":"INVESTIGATING"}'),
                    (?, 'tool_result', 'DB-Investigator', '{"evidenceId":"EV-1","toolName":"getHikariPoolMetrics","summary":"active=5/5 waiting=14"}'),
                    (?, 'rca_report', 'DB-Investigator', '{"summary":"连接池被慢 SQL 占满 [EV-1][EV-2]"}'),
                    (?, 'hitl_card', 'HitlGate', '{"actionId":900000000000000001,"toolName":"killSlowQuery","riskLevel":"CRITICAL","approvalStatus":"WAITING"}')
                """, ticketId, ticketId, ticketId, ticketId);

        jdbc.update("""
                INSERT INTO ops_signal (source, service_name, severity, message, signal_time, attributes_json, fingerprint, ticket_id)
                VALUES
                    ('health', 'demo-order-service', 'ERROR', 'health=DOWN (db pool exhausted)', NOW(3), '{"component.db":"DOWN"}', 'demo-sig-fp-1', ?),
                    ('jsonlog', 'demo-order-service', 'ERROR', 'HikariPool-1 - Connection is not available after 30000ms', NOW(3), '{"traceId":"demo-tr-001"}', 'demo-sig-fp-2', ?),
                    ('prometheus', 'demo-order-service', 'ERROR', 'up{service="demo-order-service"}=0', NOW(3), '{"metric":"up","value":"0"}', 'demo-sig-fp-3', ?)
                """, ticketId, ticketId, ticketId);
    }

    private void seedDemoTicket2() {
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ops_ticket WHERE ticket_no = 'OPS-DEMO-002'", Integer.class);
        if (exists != null && exists > 0) {
            return;
        }
        String verdictJson = """
                {"lockLevel":"CODE_LINE","confidence":"HIGH","primaryRootCause":{"target":"CheckoutController.java:112","summary":"优惠券对象为空未判空触发 NullPointerException [EV-1]","evidenceIds":["EV-1"]},"cascadingImpacts":[],"codeOrConfigLocation":{"language":"JAVA","file":"src/main/java/com/demo/CheckoutController.java","line":112,"snippet":"return coupon.getDiscount(); // coupon may be null"},"recommendedAction":{"type":"CODE_FIX","summary":"在访问 coupon 前增加空值校验，严禁自动改盘"}}
                """.trim();
        String evidenceJson = """
                [{"evidenceId":"EV-1","toolName":"tailAppErrorLogs","summary":"NullPointerException at CheckoutController.java:112"}]
                """.trim();
        jdbc.update("""
                INSERT INTO ops_ticket
                    (ticket_no, service_name, alert_fingerprint, active_fingerprint, fault_domain, severity, status,
                     diagnosis_mode, alert_count, last_fired_at, alert_payload, rca_summary, rca_verdict_json,
                     evidence_snapshot, version)
                VALUES
                    ('OPS-DEMO-002', 'demo-pay-service', 'demo-fp-npe-002', NULL, 'APP', 'P1', 'RESOLVED',
                     'AI', 3, NOW(3), '{"summary":"HTTP 500 spike on /api/checkout"}',
                     '【演示工单】已定位空指针异常位置 CheckoutController.java:112 [EV-1]，仅给修复建议不自动改代码。',
                     ?, ?, 1)
                """, verdictJson, evidenceJson);
    }
}
