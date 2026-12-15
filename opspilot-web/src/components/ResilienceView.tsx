import { Radar, ShieldCheck, Zap } from 'lucide-react';
import type { CacheStats } from '../types/opspilot';

interface ResilienceViewProps {
  cacheStats: CacheStats;
  scanning: boolean;
  lastScanSummary: string | null;
  onRunBloomScan: () => void;
}

const REDIS_TTL_RULES = [
  {
    keyPattern: 'opspilot:alert:active:{fp}',
    plane: '写路径告警收敛',
    ttl: '无 TTL (-1)',
    eviction: '禁止 volatile-lru 淘汰；终态显式 DEL',
    codeLocation: 'AlertStormAggregator',
  },
  {
    keyPattern: 'opspilot:bf:ticket_no',
    plane: '读路径防穿透',
    ttl: '无 TTL (-1)',
    eviction: 'Redisson RBloomFilter (10 万容量 / 1% 误判)',
    codeLocation: 'TicketQueryCacheService',
  },
  {
    keyPattern: 'opspilot:cache:ticket:{no}',
    plane: '工单详情热读',
    ttl: '300 ~ 600s 随机抖动',
    eviction: '允许淘汰；状态跃迁 Cache-Aside 主动失效',
    codeLocation: 'TicketQueryCacheService',
  },
  {
    keyPattern: 'opspilot:cache:ticket:{fake}',
    plane: '布隆 1% 假阳性兜底',
    ttl: '60s 强制短缓存',
    eviction: '写入 __NULL__ 哨兵防二次穿透 DB',
    codeLocation: 'TicketQueryCacheService',
  },
  {
    keyPattern: 'opspilot:alert:lock:{fp}',
    plane: '瞬时并发建单互斥锁',
    ttl: '10s + Lua token 解锁',
    eviction: '单段 Lua 原子判定 + 防误删他人锁',
    codeLocation: 'AlertStormAggregator',
  },
];

export function ResilienceView({
  cacheStats,
  scanning,
  lastScanSummary,
  onRunBloomScan,
}: ResilienceViewProps) {
  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
      <section className="grid-2">
        <article className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <span className="panel-title">
              <Radar size={15} color="#a78bfa" /> Redisson 布隆过滤器 · 恶意扫描攻防演练
            </span>
            <button type="button" className="btn btn-cyan btn-sm" disabled={scanning} onClick={onRunBloomScan}>
              <Zap size={12} /> {scanning ? '扫描压测中...' : '发射 20 次假工单号扫描'}
            </button>
          </div>
          <p style={{ margin: 0, fontSize: 12.5, color: '#94a3b8' }}>
            随机生成不存在的 <code className="mono">OPS-FAKE-*</code> 工单号请求 <code className="mono">GET /api/tickets/{'{ticketNo}'}</code>，验证 Redisson 布隆过滤器在 Redis 内存层零 DB 穿透拦截。
          </p>
          <div className="grid-2" style={{ gap: 10 }}>
            <div className="event-card" style={{ padding: 10 }}>
              <span style={{ fontSize: 11, color: '#94a3b8' }}>布隆直接拦截</span>
              <span className="mono" style={{ fontSize: 20, fontWeight: 700, color: '#c4b5fd' }}>
                {cacheStats.bloomBlockedCount}
              </span>
            </div>
            <div className="event-card" style={{ padding: 10 }}>
              <span style={{ fontSize: 11, color: '#94a3b8' }}>缓存命中 / DB 回源</span>
              <span className="mono" style={{ fontSize: 20, fontWeight: 700, color: '#6ee7b7' }}>
                {cacheStats.cacheHitCount} <span style={{ fontSize: 12, color: '#64748b' }}>/ {cacheStats.dbFallbackCount}</span>
              </span>
            </div>
          </div>
          {lastScanSummary && (
            <div className="mono" style={{ fontSize: 12, color: '#6ee7b7' }}>
              ✓ {lastScanSummary}
            </div>
          )}
        </article>

        <article className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <span className="panel-title">
              <ShieldCheck size={15} color="#10b981" /> RocketMQ 5.3 事务建单 &amp; 崩溃租约幂等
            </span>
            <span className="badge badge-resolved">Phase 2.2 已验绿</span>
          </div>
          <pre className="code-block">
{`Producer Group : OPSPILOT_ALERT_TX_PRODUCER
Topic          : OPSPILOT_ALERT_INVESTIGATE
本地事务提交   : 建单成功 -> COMMIT / 并发条件唯一键收敛 -> ROLLBACK
Broker 事务回查: checkLocalTransaction(ticketNo) 精准查 ops_ticket
消费幂等租约   : ops_mq_idempotent (180s lease, lock_owner=node:uuid)
宕机自动接管   : WHERE biz_key=? AND status=0 AND lease_expire_time < NOW(3)
防假死 ABA     : markCompleted 强校验 AND lock_owner = #{lockOwner}`}
          </pre>
        </article>
      </section>

      <section className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <span className="panel-title">Redis 键空间与 volatile-lru TTL 治理规范</span>
          <span className="badge badge-domain">maxmemory-policy: volatile-lru</span>
        </div>

        <div tabIndex={0} role="region" aria-label="Redis 键 TTL 治理规范表" className="table-wrapper scroller">
          <table className="data-table">
            <thead>
              <tr>
                <th scope="col">Redis Key 模式</th>
                <th scope="col">所属治理路径</th>
                <th scope="col">TTL 策略</th>
                <th scope="col">淘汰与一致性约束</th>
                <th scope="col">唯一代码落点</th>
              </tr>
            </thead>
            <tbody>
              {REDIS_TTL_RULES.map((row) => (
                <tr key={row.keyPattern}>
                  <th scope="row">{row.keyPattern}</th>
                  <td data-label="所属治理路径">{row.plane}</td>
                  <td data-label="TTL 策略" className="mono">{row.ttl}</td>
                  <td data-label="淘汰与一致性约束">{row.eviction}</td>
                  <td data-label="唯一代码落点" className="mono">{row.codeLocation}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  );
}
