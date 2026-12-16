package com.opspilot.alert.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 全链路轨迹与 Token 成本审计实体（对应 MySQL ops_audit_log）
 */
@Data
@TableName("ops_audit_log")
public class OpsAuditLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long ticketId;

    private String traceId;

    private String agentName;

    private Integer stepNo;

    private String stepType;

    private Integer promptTokens;

    private Integer completionTokens;

    private String detailJson;

    private Long costMs;

    private LocalDateTime createTime;
}
