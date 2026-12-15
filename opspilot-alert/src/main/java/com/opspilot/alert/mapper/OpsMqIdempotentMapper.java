package com.opspilot.alert.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.opspilot.alert.entity.OpsMqIdempotent;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

@Mapper
public interface OpsMqIdempotentMapper extends BaseMapper<OpsMqIdempotent> {

    @Select("SELECT * FROM ops_mq_idempotent WHERE biz_key = #{bizKey} LIMIT 1")
    OpsMqIdempotent selectByBizKey(@Param("bizKey") String bizKey);

    /**
     * 租约过期 CAS 抢占接管：
     * 按 uk_biz_key 单行精准定位，仅当原记录仍处于处理中(status=0)且租约已过期(lease_expire_time < NOW(3))时抢占成功
     */
    @Update("""
            UPDATE ops_mq_idempotent
            SET lock_owner = #{newLockOwner},
                lease_expire_time = #{newLeaseExpireTime},
                update_time = NOW(3)
            WHERE biz_key = #{bizKey}
              AND status = 0
              AND lease_expire_time < NOW(3)
            """)
    int tryTakeOverExpiredLease(
            @Param("bizKey") String bizKey,
            @Param("newLockOwner") String newLockOwner,
            @Param("newLeaseExpireTime") LocalDateTime newLeaseExpireTime
    );

    /**
     * 消费完成确认（带 lock_owner 防 ABA：若旧节点假死后醒来，租约已被接管则影响行数为 0）
     */
    @Update("""
            UPDATE ops_mq_idempotent
            SET status = 1,
                update_time = NOW(3)
            WHERE biz_key = #{bizKey}
              AND status = 0
              AND lock_owner = #{lockOwner}
            """)
    int markCompleted(
            @Param("bizKey") String bizKey,
            @Param("lockOwner") String lockOwner
    );

    /**
     * 瞬时异常主动释放租约（按 lock_owner 校验防误删其他节点租约）
     */
    @Delete("""
            DELETE FROM ops_mq_idempotent
            WHERE biz_key = #{bizKey}
              AND status = 0
              AND lock_owner = #{lockOwner}
            """)
    int releaseLeaseOnFailure(
            @Param("bizKey") String bizKey,
            @Param("lockOwner") String lockOwner
    );

    /**
     * 按 create_time 定期清理已完成历史幂等记录，防止表体积无限膨胀
     */
    @Delete("""
            DELETE FROM ops_mq_idempotent
            WHERE status = 1
              AND create_time < #{cutoff}
            """)
    int purgeCompletedBefore(@Param("cutoff") LocalDateTime cutoff);
}
