package com.opspilot.alert.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsActionItem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface OpsActionItemMapper extends BaseMapper<OpsActionItem> {

    @Select("""
            SELECT id, ticket_no, title, owner, due_date, status, source, created_at, updated_at, done_at
            FROM ops_action_item
            WHERE ticket_no = #{ticketNo}
            ORDER BY id ASC
            """)
    List<OpsActionItem> selectByTicketNo(@Param("ticketNo") String ticketNo);

    @Select("""
            SELECT id, ticket_no, title, owner, due_date, status, source, created_at, updated_at, done_at
            FROM ops_action_item
            WHERE ticket_no = #{ticketNo} AND title = #{title}
            LIMIT 1
            """)
    OpsActionItem selectByTicketNoAndTitle(@Param("ticketNo") String ticketNo, @Param("title") String title);

    @Update("""
            UPDATE ops_action_item
            SET owner = #{owner},
                due_date = #{dueDate},
                status = #{status},
                updated_at = #{updatedAt},
                done_at = #{doneAt}
            WHERE id = #{id}
            """)
    int updateMutableFields(
            @Param("id") Long id,
            @Param("owner") String owner,
            @Param("dueDate") LocalDate dueDate,
            @Param("status") String status,
            @Param("updatedAt") LocalDateTime updatedAt,
            @Param("doneAt") LocalDateTime doneAt);
}
