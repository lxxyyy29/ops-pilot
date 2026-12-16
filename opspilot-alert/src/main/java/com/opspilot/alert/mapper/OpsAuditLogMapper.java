package com.opspilot.alert.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsAuditLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface OpsAuditLogMapper extends BaseMapper<OpsAuditLog> {

    @Select("""
            SELECT * FROM ops_audit_log
            WHERE ticket_id = #{ticketId}
            ORDER BY id ASC
            """)
    List<OpsAuditLog> selectByTicketId(@Param("ticketId") Long ticketId);
}
