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

    /**
     * 关联通用接入项目档案 ID（内置四域靶场工单为 NULL）
     */
    private Long targetProjectId;

    private String rcaSummary;

    /**
     * 结构化故障锁定结论 JSON（RcaVerdict）
     */
    private String rcaVerdictJson;

    private String evidenceSnapshot;

    private Integer reinvestigateCount;

    private String ownerNode;

    private LocalDateTime heartbeatTime;

    private Integer version;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
