package com.opspilot.alert.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsTicketAction;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * HITL 高危动作固化表 Mapper：
 * 所有审批、驳回、超时动作一律采用条件 CAS SQL，强制校验 ticket_id 归属（防 IDOR）与 expire_time > NOW(3)（防过期放行）。
 */
@Mapper
public interface OpsTicketActionMapper extends BaseMapper<OpsTicketAction> {

    @Select("SELECT * FROM ops_ticket_action WHERE ticket_id = #{ticketId} ORDER BY create_time DESC")
    List<OpsTicketAction> selectByTicketId(@Param("ticketId") Long ticketId);

    @Select("SELECT * FROM ops_ticket_action WHERE approval_status = 'WAITING' AND expire_time <= NOW(3) LIMIT #{limit}")
    List<OpsTicketAction> selectExpiredWaitingActions(@Param("limit") int limit);

    @Update("""
            UPDATE ops_ticket_action
            SET approval_status = 'APPROVED',
                approver = #{approver},
                update_time = NOW(3)
            WHERE id = #{actionId}
              AND ticket_id = #{ticketId}
              AND approval_status = 'WAITING'
              AND expire_time > NOW(3)
            """)
    int casApprove(
            @Param("actionId") Long actionId,
            @Param("ticketId") Long ticketId,
            @Param("approver") String approver
    );

    @Update("""
            UPDATE ops_ticket_action
            SET approval_status = 'REJECTED',
                approver = #{approver},
                reject_reason = #{rejectReason},
                update_time = NOW(3)
            WHERE id = #{actionId}
              AND ticket_id = #{ticketId}
              AND approval_status = 'WAITING'
              AND expire_time > NOW(3)
            """)
    int casReject(
            @Param("actionId") Long actionId,
            @Param("ticketId") Long ticketId,
            @Param("approver") String approver,
            @Param("rejectReason") String rejectReason
    );

    @Update("""
            UPDATE ops_ticket_action
            SET approval_status = 'EXPIRED',
                reject_reason = #{reason},
                update_time = NOW(3)
            WHERE id = #{actionId}
              AND ticket_id = #{ticketId}
              AND approval_status = 'WAITING'
            """)
    int casExpire(
            @Param("actionId") Long actionId,
            @Param("ticketId") Long ticketId,
            @Param("reason") String reason
    );

    @Update("""
            UPDATE ops_ticket_action
            SET approval_status = 'EXECUTED',
                execute_result = #{executeResult},
                update_time = NOW(3)
            WHERE id = #{actionId}
              AND approval_status = 'APPROVED'
            """)
    int markExecuted(
            @Param("actionId") Long actionId,
            @Param("executeResult") String executeResult
    );

    @Update("""
            UPDATE ops_ticket_action
            SET approval_status = 'FAILED',
                reject_reason = #{rejectReason},
                execute_result = #{executeResult},
                update_time = NOW(3)
            WHERE id = #{actionId}
              AND approval_status = 'APPROVED'
            """)
    int markFailed(
            @Param("actionId") Long actionId,
            @Param("rejectReason") String rejectReason,
            @Param("executeResult") String executeResult
    );
}
