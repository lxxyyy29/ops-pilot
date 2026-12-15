package com.opspilot.alert.mq;

import com.opspilot.alert.entity.OpsMqIdempotent;
import com.opspilot.alert.mapper.OpsMqIdempotentMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * RocketMQ 带崩溃租约的幂等消费服务（对齐设计基线 §4.1 & 纠偏基准 §4.3）：
 * 1. 首次消费插入 ops_mq_idempotent(status=0, lock_owner=instanceId:attemptUuid, lease_expire_time=NOW+lease)
 * 2. 若唯一键冲突：
 *    - status == 1（已完成）：返回 ALREADY_COMPLETED，消费者直接 ACK
 *    - status == 0 且租约已过期：单行 CAS 抢占接管，解决原消费节点宕机导致的永久死锁
 *    - status == 0 且租约未过期：返回 IN_PROGRESS_BY_OTHER，消费者触发 RECONSUME_LATER 稍后重试
 */
@Service
public class MqIdempotentLeaseService {

    private static final Logger log = LoggerFactory.getLogger(MqIdempotentLeaseService.class);

    private final OpsMqIdempotentMapper idempotentMapper;
    private final String instanceId;

    public MqIdempotentLeaseService(OpsMqIdempotentMapper idempotentMapper) {
        this.idempotentMapper = idempotentMapper;
        this.instanceId = resolveInstanceId();
    }

    public enum LeaseDecision {
        ACQUIRED,
        ALREADY_COMPLETED,
        IN_PROGRESS_BY_OTHER
    }

    public record LeaseAcquireResult(LeaseDecision decision, String lockOwner, boolean takenOverExpiredLease) {
    }

    public LeaseAcquireResult tryAcquireLease(String bizKey, Duration leaseDuration) {
        String lockOwner = nextLockOwner();
        LocalDateTime expireAt = LocalDateTime.now().plus(leaseDuration);

        OpsMqIdempotent record = new OpsMqIdempotent();
        record.setBizKey(bizKey);
        record.setStatus(OpsMqIdempotent.STATUS_PROCESSING);
        record.setLockOwner(lockOwner);
        record.setLeaseExpireTime(expireAt);

        try {
            idempotentMapper.insert(record);
            return new LeaseAcquireResult(LeaseDecision.ACQUIRED, lockOwner, false);
        } catch (DuplicateKeyException ex) {
            OpsMqIdempotent existing = idempotentMapper.selectByBizKey(bizKey);
            if (existing == null) {
                // 极罕见竞态：刚冲突对方就因异常删除了行，允许下一轮重试
                return new LeaseAcquireResult(LeaseDecision.IN_PROGRESS_BY_OTHER, null, false);
            }
            if (Integer.valueOf(OpsMqIdempotent.STATUS_COMPLETED).equals(existing.getStatus())) {
                return new LeaseAcquireResult(LeaseDecision.ALREADY_COMPLETED, null, false);
            }

            // 尝试按 uk_biz_key 单行 CAS 接管过期租约（防宕机永久死锁）
            int takenOver = idempotentMapper.tryTakeOverExpiredLease(bizKey, lockOwner, expireAt);
            if (takenOver > 0) {
                log.warn("成功接管已过期的宕机消费租约: bizKey={}, oldOwner={}, newOwner={}",
                        bizKey, existing.getLockOwner(), lockOwner);
                return new LeaseAcquireResult(LeaseDecision.ACQUIRED, lockOwner, true);
            }

            return new LeaseAcquireResult(LeaseDecision.IN_PROGRESS_BY_OTHER, null, false);
        }
    }

    public boolean markCompleted(String bizKey, String lockOwner) {
        int updated = idempotentMapper.markCompleted(bizKey, lockOwner);
        if (updated == 0) {
            log.warn("标记幂等完成失败（可能因假死导致租约已被其他节点接管）: bizKey={}, lockOwner={}",
                    bizKey, lockOwner);
            return false;
        }
        return true;
    }

    public void releaseLeaseOnFailure(String bizKey, String lockOwner) {
        if (bizKey != null && lockOwner != null) {
            idempotentMapper.releaseLeaseOnFailure(bizKey, lockOwner);
        }
    }

    public int purgeCompletedOlderThan(Duration retention) {
        LocalDateTime cutoff = LocalDateTime.now().minus(retention);
        return idempotentMapper.purgeCompletedBefore(cutoff);
    }

    public OpsMqIdempotent findByBizKey(String bizKey) {
        return idempotentMapper.selectByBizKey(bizKey);
    }

    private String nextLockOwner() {
        return instanceId + ":" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    private static String resolveInstanceId() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
            return "opspilot-node";
        }
    }
}
