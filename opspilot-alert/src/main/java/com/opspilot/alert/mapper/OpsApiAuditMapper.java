package com.opspilot.alert.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsApiAudit;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

@Mapper
public interface OpsApiAuditMapper extends BaseMapper<OpsApiAudit> {

    @Select("SELECT * FROM ops_api_audit ORDER BY id DESC LIMIT #{limit}")
    List<OpsApiAudit> selectRecent(@Param("limit") int limit);

    @Select("""
            <script>
            SELECT api_key_id AS apiKeyId,
                   COUNT(*) AS totalCalls,
                   SUM(CASE WHEN status_code >= 400 THEN 1 ELSE 0 END) AS errorCalls,
                   ROUND(AVG(cost_ms)) AS avgCostMs,
                   SUM(CASE WHEN create_time >= CURDATE()
                             AND create_time &lt;
                             <choose>
                               <when test="_databaseId == 'h2'">DATEADD('DAY', 1, CURDATE())</when>
                               <otherwise>DATE_ADD(CURDATE(), INTERVAL 1 DAY)</otherwise>
                             </choose>
                             AND (status_code IS NULL OR status_code &lt;&gt; 429)
                            THEN 1 ELSE 0 END) AS todayCalls
            FROM ops_api_audit
            WHERE api_key_id IS NOT NULL
            GROUP BY api_key_id
            </script>
            """)
    List<Map<String, Object>> selectUsageStats();

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM ops_api_audit
            WHERE api_key_id = #{apiKeyId}
              AND create_time >= CURDATE()
              AND create_time &lt;
              <choose>
                <when test="_databaseId == 'h2'">DATEADD('DAY', 1, CURDATE())</when>
                <otherwise>DATE_ADD(CURDATE(), INTERVAL 1 DAY)</otherwise>
              </choose>
              AND (status_code IS NULL OR status_code &lt;&gt; 429)
            </script>
            """)
    long countTodayCalls(@Param("apiKeyId") Long apiKeyId);
}
