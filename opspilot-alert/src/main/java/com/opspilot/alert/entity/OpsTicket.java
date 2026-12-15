package com.opspilot.alert.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 排障工单主表实体（对应 MySQL ops_ticket）
 */
@Data
@TableName("ops_ticket")
public class OpsTicket {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String ticketNo;

    private String serviceName;

    private String alertFingerprint;

    /**
     * 活跃态条件唯一键：活跃时等于 alertFingerprint，进入终态时原子置为 NULL
     */
    private String activeFingerprint;

    private String faultDomain;

    private String severity;

    private String status;

    private String diagnosisMode;

    private Integer alertCount;

    private LocalDateTime lastFiredAt;

    private String alertPayload;

    private String rcaSummary;

    private String evidenceSnapshot;

    private Integer reinvestigateCount;

    private String ownerNode;

    private LocalDateTime heartbeatTime;

    private Integer version;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
