package com.opspilot.alert.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsTicket;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface OpsTicketMapper extends BaseMapper<OpsTicket> {

    @Select("""
            <script>
            SELECT * FROM ops_ticket
            WHERE 1 = 1
              <if test="status != null and status != ''">
                AND status = #{status}
              </if>
              <if test="faultDomain != null and faultDomain != ''">
                AND fault_domain = #{faultDomain}
              </if>
              <if test="severity != null and severity != ''">
                AND severity = #{severity}
              </if>
              <choose>
                <when test="scope == 'PROJECTS'">
                  AND ticket_no NOT LIKE 'OPS-DEMO-%'
                  AND (alert_fingerprint IS NULL OR alert_fingerprint NOT LIKE 'demo-fp-%')
                  AND target_project_id IS NOT NULL
                  AND EXISTS (SELECT 1 FROM ops_target_project p WHERE p.id = ops_ticket.target_project_id)
                </when>
                <when test="scope == 'REAL'">
                  AND ticket_no NOT LIKE 'OPS-DEMO-%'
                  AND (alert_fingerprint IS NULL OR alert_fingerprint NOT LIKE 'demo-fp-%')
                  AND (target_project_id IS NULL OR EXISTS (SELECT 1 FROM ops_target_project p WHERE p.id = ops_ticket.target_project_id))
                </when>
                <when test="scope == 'DEMO'">
                  AND (ticket_no LIKE 'OPS-DEMO-%' OR alert_fingerprint LIKE 'demo-fp-%')
                </when>
              </choose>
            ORDER BY id DESC
            LIMIT #{limit}
            </script>
            """)
    List<OpsTicket> selectTicketsByScope(
            @Param("status") String status,
            @Param("faultDomain") String faultDomain,
            @Param("severity") String severity,
            @Param("scope") String scope,
            @Param("limit") int limit
    );

    @Select("SELECT * FROM ops_ticket WHERE ticket_no = #{ticketNo} LIMIT 1")
    OpsTicket selectByTicketNo(@Param("ticketNo") String ticketNo);

    @Select("SELECT * FROM ops_ticket WHERE active_fingerprint = #{activeFingerprint} LIMIT 1")
    OpsTicket selectByActiveFingerprint(@Param("activeFingerprint") String activeFingerprint);

    @Select("SELECT * FROM ops_ticket WHERE alert_fingerprint = #{alertFingerprint} ORDER BY id DESC LIMIT 1")
    OpsTicket selectLatestByAlertFingerprint(@Param("alertFingerprint") String alertFingerprint);

    /**
     * 查询已结束且至少命中一个相似维度的候选工单（仅投影安全摘要列，不读取 alert_payload / evidence_snapshot / rca_verdict_json）
     */
    @Select("""
            <script>
            SELECT id, ticket_no, service_name, alert_fingerprint, fault_domain, severity,
                   status, target_project_id, rca_summary, create_time, update_time
            FROM ops_ticket
            WHERE ticket_no &lt;&gt; #{excludeTicketNo}
              AND status IN
              <foreach collection="terminalStatuses" item="st" open="(" separator="," close=")">
                #{st}
              </foreach>
              AND (
                <choose>
                  <when test="includeDemo">
                    1 = 1
                  </when>
                  <otherwise>
                    ticket_no NOT LIKE 'OPS-DEMO-%'
                    AND (alert_fingerprint IS NULL OR alert_fingerprint NOT LIKE 'demo-fp-%')
                    AND (target_project_id IS NULL OR EXISTS (SELECT 1 FROM ops_target_project p WHERE p.id = ops_ticket.target_project_id))
                  </otherwise>
                </choose>
              )
              AND (
                1 = 0
                <if test="alertFingerprint != null and alertFingerprint != ''">
                  OR alert_fingerprint = #{alertFingerprint}
                </if>
                <if test="serviceName != null and serviceName != ''">
                  OR service_name = #{serviceName}
                </if>
                <if test="targetProjectId != null">
                  OR target_project_id = #{targetProjectId}
                </if>
                <if test="faultDomain != null and faultDomain != ''">
                  OR fault_domain = #{faultDomain}
                </if>
                <if test="severity != null and severity != ''">
                  OR severity = #{severity}
                </if>
              )
            ORDER BY (
              0
              <if test="alertFingerprint != null and alertFingerprint != ''">
                + CASE WHEN alert_fingerprint = #{alertFingerprint} THEN 50 ELSE 0 END
              </if>
              <if test="serviceName != null and serviceName != ''">
                + CASE WHEN service_name = #{serviceName} THEN 20 ELSE 0 END
              </if>
              <if test="targetProjectId != null">
                + CASE WHEN target_project_id = #{targetProjectId} THEN 15 ELSE 0 END
              </if>
              <if test="faultDomain != null and faultDomain != ''">
                + CASE WHEN fault_domain = #{faultDomain} THEN 10 ELSE 0 END
              </if>
              <if test="severity != null and severity != ''">
                + CASE WHEN severity = #{severity} THEN 5 ELSE 0 END
              </if>
            ) DESC,
            update_time DESC
            LIMIT #{scanLimit}
            </script>
            """)
    List<OpsTicket> selectSimilarCandidates(
            @Param("excludeTicketNo") String excludeTicketNo,
            @Param("terminalStatuses") List<String> terminalStatuses,
            @Param("alertFingerprint") String alertFingerprint,
            @Param("serviceName") String serviceName,
            @Param("targetProjectId") Long targetProjectId,
            @Param("faultDomain") String faultDomain,
            @Param("severity") String severity,
            @Param("scanLimit") int scanLimit,
            @Param("includeDemo") boolean includeDemo
    );

    /** 同服务活跃工单（active_fingerprint 非空即未进终态）；信号关联时取 2 条判断是否唯一，多张不猜。 */
    @Select("SELECT * FROM ops_ticket WHERE service_name = #{serviceName} AND active_fingerprint IS NOT NULL ORDER BY id DESC LIMIT #{limit}")
    List<OpsTicket> selectActiveByService(@Param("serviceName") String serviceName, @Param("limit") int limit);

    /** 兜底：按关联项目的 project_key 查活跃工单（兼容中文 displayName 与上报 service 不一致的场景）。 */
    @Select("SELECT t.* FROM ops_ticket t INNER JOIN ops_target_project p ON t.target_project_id = p.id "
          + "WHERE p.project_key = #{projectKey} AND t.active_fingerprint IS NOT NULL ORDER BY t.id DESC LIMIT #{limit}")
    List<OpsTicket> selectActiveByProjectKey(@Param("projectKey") String projectKey, @Param("limit") int limit);

    @Select("""
            SELECT * FROM ops_ticket
            WHERE status IN ('INVESTIGATING', 'EXECUTING', 'VERIFYING')
              AND heartbeat_time IS NOT NULL
              AND heartbeat_time < #{threshold}
            ORDER BY heartbeat_time ASC
            LIMIT #{limit}
            """)
    List<OpsTicket> selectZombieTickets(
            @Param("threshold") LocalDateTime threshold,
            @Param("limit") int limit
    );

    @Update("""
            UPDATE ops_ticket
            SET heartbeat_time = NOW(3),
                update_time = NOW(3)
            WHERE id = #{ticketId}
              AND status IN ('INVESTIGATING', 'EXECUTING', 'VERIFYING')
            """)
    int refreshHeartbeat(@Param("ticketId") Long ticketId);

    @Update("""
            UPDATE ops_ticket
            SET status = 'INVESTIGATING',
                reinvestigate_count = reinvestigate_count + 1,
                heartbeat_time = NOW(3),
                version = version + 1,
                update_time = NOW(3)
            WHERE id = #{ticketId}
              AND status = 'VERIFYING'
              AND reinvestigate_count < #{maxReinvestigateCount}
            """)
    int casReinvestigate(
            @Param("ticketId") Long ticketId,
            @Param("maxReinvestigateCount") int maxReinvestigateCount
    );

    @Update("""
            UPDATE ops_ticket
            SET alert_count = alert_count + 1,
                last_fired_at = NOW(3),
                update_time = NOW(3)
            WHERE active_fingerprint = #{activeFingerprint}
            """)
    int incrementAlertCountByActiveFingerprint(@Param("activeFingerprint") String activeFingerprint);

    @Update("""
            UPDATE ops_ticket
            SET alert_count = alert_count + 1,
                last_fired_at = NOW(3),
                update_time = NOW(3)
            WHERE id = #{ticketId}
              AND active_fingerprint IS NOT NULL
            """)
    int incrementAlertCountById(@Param("ticketId") Long ticketId);

    @Update("""
            UPDATE ops_ticket
            SET status = #{toStatus},
                active_fingerprint = CASE WHEN #{releaseActiveFingerprint} THEN NULL ELSE active_fingerprint END,
                fault_domain = COALESCE(#{faultDomain}, fault_domain),
                diagnosis_mode = COALESCE(#{diagnosisMode}, diagnosis_mode),
                rca_summary = COALESCE(#{rcaSummary}, rca_summary),
                rca_verdict_json = COALESCE(#{rcaVerdictJson}, rca_verdict_json),
                evidence_snapshot = COALESCE(#{evidenceSnapshot}, evidence_snapshot),
                owner_node = COALESCE(#{ownerNode}, owner_node),
                heartbeat_time = COALESCE(#{heartbeatTime}, heartbeat_time),
                version = version + 1,
                update_time = NOW(3)
            WHERE id = #{ticketId}
              AND status = #{fromStatus}
            """)
    int casTransition(
            @Param("ticketId") Long ticketId,
            @Param("fromStatus") String fromStatus,
            @Param("toStatus") String toStatus,
            @Param("releaseActiveFingerprint") boolean releaseActiveFingerprint,
            @Param("faultDomain") String faultDomain,
            @Param("diagnosisMode") String diagnosisMode,
            @Param("rcaSummary") String rcaSummary,
            @Param("rcaVerdictJson") String rcaVerdictJson,
            @Param("evidenceSnapshot") String evidenceSnapshot,
            @Param("ownerNode") String ownerNode,
            @Param("heartbeatTime") LocalDateTime heartbeatTime
    );
}
