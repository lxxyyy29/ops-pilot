package com.opspilot.alert.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * RocketMQ 带崩溃租约的消费幂等表实体（对应 MySQL ops_mq_idempotent）
 */
@Data
@TableName("ops_mq_idempotent")
public class OpsMqIdempotent {

    public static final int STATUS_PROCESSING = 0;
    public static final int STATUS_COMPLETED = 1;

    @TableId(type = IdType.AUTO)
    private Long id;

    private String bizKey;

    /**
     * 0-处理中, 1-已完成
     */
    private Integer status;

    /**
     * 格式 instanceId:attemptUuid，防止同一节点重启或重试发生 ABA 问题
     */
    private String lockOwner;

    private LocalDateTime leaseExpireTime;

    private LocalDateTime createTime;

    private LocalDateTime updateTime;
}
