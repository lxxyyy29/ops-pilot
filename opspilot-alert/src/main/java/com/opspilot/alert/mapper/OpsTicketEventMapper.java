package com.opspilot.alert.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsTicketEvent;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface OpsTicketEventMapper extends BaseMapper<OpsTicketEvent> {

    @Select("""
            SELECT * FROM ops_ticket_event
            WHERE ticket_id = #{ticketId}
              AND id > #{lastEventId}
            ORDER BY id ASC
            """)
    List<OpsTicketEvent> selectAfterEventId(
            @Param("ticketId") Long ticketId,
            @Param("lastEventId") long lastEventId
    );
}
