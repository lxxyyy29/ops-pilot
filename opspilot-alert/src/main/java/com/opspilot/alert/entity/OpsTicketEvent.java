package com.opspilot.alert.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * SSE 事件流持久化实体（对应 MySQL ops_ticket_event）
 */
@Data
@TableName("ops_ticket_event")
public class OpsTicketEvent {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long ticketId;

    private String eventType;

    private String agentName;

    private String payloadJson;

    private LocalDateTime createTime;
}
