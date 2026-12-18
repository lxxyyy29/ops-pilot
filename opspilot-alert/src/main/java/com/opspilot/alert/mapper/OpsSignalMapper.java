package com.opspilot.alert.mapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsSignal;
import org.apache.ibatis.annotations.*;
import java.util.List;
@Mapper public interface OpsSignalMapper extends BaseMapper<OpsSignal> {
 @Select("SELECT * FROM ops_signal WHERE service_name=#{service} ORDER BY id DESC LIMIT #{limit}")
 List<OpsSignal> selectRecentByService(@Param("service") String service,@Param("limit") int limit);
 /** 工单已关联信号，按时间顺序供证据 API 带出。 */
 @Select("SELECT * FROM ops_signal WHERE ticket_id=#{ticketId} ORDER BY id ASC LIMIT #{limit}")
 List<OpsSignal> selectByTicketId(@Param("ticketId") Long ticketId,@Param("limit") int limit);
}
