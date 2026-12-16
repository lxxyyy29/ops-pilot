package com.opspilot.simulator;

import com.opspilot.common.exception.BizException;
import com.opspilot.common.exception.ErrorCode;
import com.opspilot.common.spi.TargetRemediationPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 六边形架构 · 高危修复适配器（Adapter · 纵深安全白名单护栏）：
 * 仅供服务端零信任 HITL 审批通过后调用，每项操作执行前强制二次校验白名单，
 * 杜绝误杀系统 MySQL 线程、误删 opspilot:* 控制面 Redis 键或操作非靶场消费组。
 */
@Component
public class TargetRemediationAdapter implements TargetRemediationPort {

    private static final Logger log = LoggerFactory.getLogger(TargetRemediationAdapter.class);
    private static final String REDIS_SIM_PREFIX = "sim:biz:";
    private static final String MQ_SIM_GROUP_PREFIX = "SIM_";

    private final JdbcTemplate probeJdbcTemplate;
    private final JdbcTemplate opspilotJdbcTemplate;
    private final FaultSimulator faultSimulator;
    private final StringRedisTemplate stringRedisTemplate;

    public TargetRemediationAdapter(
            @Qualifier("probeJdbcTemplate") JdbcTemplate probeJdbcTemplate,
            @Qualifier("opspilotJdbcTemplate") JdbcTemplate opspilotJdbcTemplate,
            FaultSimulator faultSimulator,
            @Autowired(required = false) StringRedisTemplate stringRedisTemplate) {
        this.probeJdbcTemplate = probeJdbcTemplate;
        this.opspilotJdbcTemplate = opspilotJdbcTemplate;
        this.faultSimulator = faultSimulator;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public RemediationResult killSlowQuery(long processId) {
        if (processId <= 0) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                    "非法 processId: " + processId);
        }

        List<Map<String, Object>> rows = probeJdbcTemplate.queryForList("SHOW FULL PROCESSLIST");
        Map<String, Object> matched = null;
        for (Map<String, Object> row : rows) {
            Object idObj = row.get("Id");
            if (idObj instanceof Number num && num.longValue() == processId) {
                matched = row;
                break;
            }
        }

        if (matched == null) {
            return RemediationResult.fail("未找到目标会话", "processId=" + processId + " 不存在或已自然结束");
        }

        String db = matched.get("db") != null ? matched.get("db").toString() : "";
        String info = matched.get("Info") != null ? matched.get("Info").toString() : "";
        // 纵深白名单：严禁 KILL 非 opspilot_sim 库会话，严禁 KILL 非靶场慢 SQL 标记会话（防误杀系统线程/控制面连接）
        if (!"opspilot_sim".equals(db) || !info.contains(FaultSimulator.SIM_SLOW_SQL_TAG)) {
            log.error("纵深白名单拦截非法 KILL QUERY: processId={}, db={}, info={}", processId, db, info);
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                    "安全白名单拒绝：仅允许终止 opspilot_sim 库中带靶场标记的慢 SQL 会话（processId=" + processId + "）");
        }

        opspilotJdbcTemplate.execute("KILL QUERY " + processId);
        log.warn("HITL 零信任修复执行成功: KILL QUERY {}", processId);
        return RemediationResult.ok("已终止靶场慢 SQL 会话", "KILL QUERY " + processId + " (db=opspilot_sim)");
    }

    @Override
    public RemediationResult toggleDegradeSwitch(String endpoint, boolean enabled) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED, "endpoint 不能为空");
        }
        boolean current = faultSimulator.toggleDegradeSwitch(endpoint, enabled);
        return RemediationResult.ok(
                "靶场端点降级开关已切换",
                "endpoint=" + endpoint + ", enabled=" + current
        );
    }

    @Override
    public RemediationResult deleteOrExpireKey(String key) {
        if (key == null || !key.startsWith(REDIS_SIM_PREFIX)) {
            log.error("纵深白名单拦截非法 Redis 删除键: key={}", key);
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                    "安全白名单拒绝：仅允许清理 " + REDIS_SIM_PREFIX + "* 靶场业务键，严禁触碰控制面键: " + key);
        }
        if (stringRedisTemplate == null) {
            return RemediationResult.fail("Redis 未装配", "key=" + key);
        }
        Boolean deleted = stringRedisTemplate.delete(key);
        log.warn("HITL 零信任修复执行完成: DEL {} -> {}", key, deleted);
        return RemediationResult.ok(
                Boolean.TRUE.equals(deleted) ? "已清理靶场大 Key" : "目标 Key 已不存在",
                "key=" + key + ", deleted=" + deleted
        );
    }

    @Override
    public RemediationResult resumeOrResetConsumer(String group, String topic) {
        if (group == null || !group.startsWith(MQ_SIM_GROUP_PREFIX)) {
            log.error("纵深白名单拦截非法 MQ 消费组操作: group={}, topic={}", group, topic);
            throw new BizException(ErrorCode.REMEDIATION_WHITELIST_BLOCKED,
                    "安全白名单拒绝：仅允许操作 " + MQ_SIM_GROUP_PREFIX + "* 靶场消费组: " + group);
        }
        Map<String, Object> result = faultSimulator.resumeMqConsumer(group, topic);
        log.warn("HITL 零信任修复执行完成: 恢复靶场消费组 group={}, topic={}, result={}", group, topic, result);
        return RemediationResult.ok(
                "已恢复靶场 MQ 消费组并追平积压",
                "group=" + group + ", topic=" + topic + ", drainedLag=" + result.get("drainedLag")
        );
    }
}
