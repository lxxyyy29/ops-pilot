package com.opspilot.alert.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * HITL 高危动作服务端固化实体（严格对应 ops_ticket_action 表）
 */
@Data
@TableName("ops_ticket_action")
public class OpsTicketAction {

    @TableId(type = IdType.INPUT)
    private Long id;
    private Long ticketId;
    private String toolName;
    private String toolParamsJson;
    private String riskLevel;
    private String approvalStatus;
    private String approver;
    private String rejectReason;
    private String executeResult;
    private LocalDateTime expireTime;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
