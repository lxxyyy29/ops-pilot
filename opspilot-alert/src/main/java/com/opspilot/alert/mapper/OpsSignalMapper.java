package com.opspilot.alert.mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsSignal;
import org.apache.ibatis.annotations.*;
import java.time.LocalDateTime;
import java.util.List;
@Mapper public interface OpsSignalMapper extends BaseMapper<OpsSignal> {
 @Select("""
         <script>
         SELECT s.* FROM ops_signal s
         WHERE 1 = 1
           <if test="!includeDemo">
             AND (s.fingerprint IS NULL OR (s.fingerprint NOT LIKE 'demo-sig-%' AND s.fingerprint NOT LIKE 'demo-fp-%'))
             AND (s.ticket_id IS NULL OR NOT EXISTS (SELECT 1 FROM ops_ticket t WHERE t.id = s.ticket_id AND t.ticket_no LIKE 'OPS-DEMO-%'))
           </if>
           <if test="unlinkedOnly">
             AND s.ticket_id IS NULL
           </if>
           <if test="service != null and service != ''">
             AND s.service_name = #{service}
           </if>
         ORDER BY s.id DESC
         LIMIT #{limit}
         </script>
         """)
 List<OpsSignal> selectRecentFiltered(
         @Param("service") String service,
         @Param("unlinkedOnly") boolean unlinkedOnly,
         @Param("includeDemo") boolean includeDemo,
         @Param("limit") int limit);
 @Select("SELECT * FROM ops_signal ORDER BY id DESC LIMIT #{limit}")
 List<OpsSignal> selectRecentAll(@Param("limit") int limit);
 @Select("SELECT * FROM ops_signal WHERE service_name=#{service} ORDER BY id DESC LIMIT #{limit}")
 List<OpsSignal> selectRecentByService(@Param("service") String service,@Param("limit") int limit);
 @Select("SELECT * FROM ops_signal WHERE ticket_id IS NULL AND service_name=#{service} ORDER BY id DESC LIMIT #{limit}")
 List<OpsSignal> selectRecentUnlinkedByService(@Param("service") String service,@Param("limit") int limit);
 @Select("SELECT * FROM ops_signal WHERE ticket_id IS NULL ORDER BY id DESC LIMIT #{limit}")
 List<OpsSignal> selectRecentUnlinkedAll(@Param("limit") int limit);
 /** 工单已关联信号，按时间顺序供证据 API 带出。 */
 @Select("SELECT * FROM ops_signal WHERE ticket_id=#{ticketId} ORDER BY id ASC LIMIT #{limit}")
 List<OpsSignal> selectByTicketId(@Param("ticketId") Long ticketId,@Param("limit") int limit);
 /** P1-2 变更关联：查询同服务在工单时间窗内的代码提交/CI 发布事件。 */
 @Select("SELECT * FROM ops_signal WHERE source='change' AND service_name=#{service} "
       + "AND create_time BETWEEN #{fromTime} AND #{toTime} ORDER BY create_time DESC LIMIT #{limit}")
 List<OpsSignal> selectRecentChangesByService(
         @Param("service") String service,
         @Param("fromTime") LocalDateTime fromTime,
         @Param("toTime") LocalDateTime toTime,
         @Param("limit") int limit);
 /** P1-2 补充：按服务取最近变更，供事后补报且带真实 signalTime 的事件做窗口过滤。 */
 @Select("SELECT * FROM ops_signal WHERE source='change' AND service_name=#{service} "
       + "ORDER BY id DESC LIMIT #{limit}")
 List<OpsSignal> selectRecentChangesByServiceLatest(
         @Param("service") String service,
         @Param("limit") int limit);
 /** 历史回填候选：未关联的 ERROR/FATAL，且服务名可识别。 */
 @Select("SELECT * FROM ops_signal WHERE ticket_id IS NULL AND severity IN ('ERROR','FATAL') "
       + "AND (fingerprint IS NULL OR (fingerprint NOT LIKE 'demo-sig-%' AND fingerprint NOT LIKE 'demo-fp-%')) "
       + "AND service_name IS NOT NULL AND service_name <> '' AND service_name <> 'unknown' ORDER BY id ASC LIMIT #{limit}")
 List<OpsSignal> selectUnlinkedError(@Param("limit") int limit);
 /** 仅当仍未关联时回填，重复执行/并发下不覆盖已有归属。返回影响行数。 */
 @Update("UPDATE ops_signal SET ticket_id=#{ticketId} WHERE id=#{id} AND ticket_id IS NULL")
 int updateTicketIdIfUnlinked(@Param("id") Long id,@Param("ticketId") Long ticketId);
}
