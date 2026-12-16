import {
  Activity,
  AlertOctagon,
  Gauge,
  Radar,
  RefreshCw,
  RotateCcw,
  ShieldCheck,
  ShieldOff,
  Zap,
} from 'lucide-react';
import type { CacheStats, GovernanceStatus } from '../types/opspilot';

interface ResilienceViewProps {
  cacheStats: CacheStats;
  governanceStatus: GovernanceStatus;
  mode: 'live' | 'demo';
  scanning: boolean;
  govBusy: boolean;
  lastScanSummary: string | null;
  onRunBloomScan: () => void;
  onRefreshGovernance: () => void;
  onResetCircuit: () => void;
  onSimulateCircuitTrip: () => void;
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
    keyPattern: 'opspilot:rl:{active|queue|meta}',
    plane: 'Phase 4 老化防饥饿限流',
    ttl: '无 TTL (-1) + 许可租约',
    eviction: '禁止淘汰；并发许可自带 leaseMs 崩溃自愈清理',
    codeLocation: 'PriorityAgingRateLimiter',
  },
  {
    keyPattern: 'opspilot:cb:llm:state',
    plane: 'Phase 4 三态熔断观测',
    ttl: '无 TTL (-1)',
    eviction: '实时镜像 CLOSED / OPEN / HALF_OPEN 供集群感知',
    codeLocation: 'LlmCircuitBreaker',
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
    keyPattern: 'sim:biz:bigkey:*',
    plane: 'REDIS 故障靶场沙箱',
    ttl: '1800s (30min 强制)',
    eviction: '仅允许靶场白名单 UNLINK，物理隔离控制面键',
    codeLocation: 'FaultSimulator',
  },
];

export function ResilienceView({
  cacheStats,
  governanceStatus,
  mode,
  scanning,
  govBusy,
  lastScanSummary,
  onRunBloomScan,
  onRefreshGovernance,
  onResetCircuit,
  onSimulateCircuitTrip,
}: ResilienceViewProps) {
  const rl = governanceStatus.rateLimiter;
  const cb = governanceStatus.circuitBreaker;
  const permitPct = Math.min(100, Math.round((rl.activePermits / Math.max(1, rl.maxCapacity)) * 100));
  const failureRatePct = Math.round((cb.windowFailureRate || 0) * 1000) / 10;

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
      <section className="card" style={{ padding: 16 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10 }}>
          <div>
            <h2 style={{ margin: 0, fontSize: 15 }}>Phase 4 高可用治理实时仪表盘（/api/governance/status）</h2>
            <p style={{ margin: '4px 0 0', color: '#94a3b8', fontSize: 12.5 }}>
              实时观测 Redis Lua 分级水位预留与老化提权防饥饿限流器、LLM 三态熔断器（含首包 TTFT 超时探测）与确定性规则降级链路。
            </p>
          </div>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <button type="button" className="btn btn-sm btn-cyan" disabled={govBusy} onClick={onRefreshGovernance}>
              <RefreshCw size={12} aria-hidden="true" /> 刷新治理遥测
            </button>
            {mode === 'demo' && (
              <button
                type="button"
                className="btn btn-sm btn-danger"
                disabled={govBusy}
                onClick={onSimulateCircuitTrip}
              >
                <AlertOctagon size={12} aria-hidden="true" /> 模拟 3 次 TTFT 超时熔断
              </button>
            )}
            <button type="button" className="btn btn-sm btn-emerald" disabled={govBusy} onClick={onResetCircuit}>
              <RotateCcw size={12} aria-hidden="true" /> 重置熔断器 (CLOSED)
            </button>
          </div>
        </div>
      </section>

      <section className="grid-2">
        <article className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <h3 className="panel-title" style={{ margin: 0 }}>
              <Gauge size={15} color="#22d3ee" aria-hidden="true" /> Redis Lua 分级水位 &amp; 老化防饥饿限流器
            </h3>
            <span className="badge badge-active">
              容量 {rl.activePermits} / {rl.maxCapacity}
            </span>
          </div>

          <div className="meter-track">
            <div
              className="meter-fill"
              style={{
                width: `${permitPct}%`,
                background: permitPct >= 80 ? '#f43f5e' : permitPct >= 50 ? '#f59e0b' : '#22d3ee',
              }}
            />
          </div>

          <div className="grid-3" style={{ gap: 8 }}>
            <div className="event-card" style={{ padding: 9 }}>
              <span style={{ fontSize: 11, color: '#94a3b8' }}>P0 放行 (100%水位)</span>
              <span className="mono" style={{ fontSize: 18, fontWeight: 700, color: '#fda4af' }}>
                {rl.p0Granted}
              </span>
            </div>
            <div className="event-card" style={{ padding: 9 }}>
              <span style={{ fontSize: 11, color: '#94a3b8' }}>P1 放行 (70%水位)</span>
              <span className="mono" style={{ fontSize: 18, fontWeight: 700, color: '#fcd34d' }}>
                {rl.p1Granted}
              </span>
            </div>
            <div className="event-card" style={{ padding: 9 }}>
              <span style={{ fontSize: 11, color: '#94a3b8' }}>P2 放行 (40%水位)</span>
              <span className="mono" style={{ fontSize: 18, fontWeight: 700, color: '#93c5fd' }}>
                {rl.p2Granted}
              </span>
            </div>
          </div>

          <div className="kpi-meta">
            <span>
              当前排队: <strong className="mono">{rl.queuedRequests}</strong> · 老化提权:{' '}
              <strong className="mono" style={{ color: '#6ee7b7' }}>
                {rl.agedPromotedCount} 次
              </strong>{' '}
              · 超时拒绝: <strong className="mono">{rl.rejectedCount}</strong>
            </span>
            <span className="mono">
              老化阈值 P1:{rl.p1AgingMs}ms / P2:{rl.p2AgingMs}ms
            </span>
          </div>
        </article>

        <article
          className={`card ${cb.state !== 'CLOSED' ? 'alert-hot' : ''}`}
          style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 12 }}
        >
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <h3 className="panel-title" style={{ margin: 0 }}>
              <Activity size={15} color={cb.state === 'OPEN' ? '#f43f5e' : '#10b981'} aria-hidden="true" /> LLM
              三态熔断器 (TTFT 首包探测)
            </h3>
            <span
              className={`badge ${
                cb.state === 'OPEN' ? 'badge-p0' : cb.state === 'HALF_OPEN' ? 'badge-approval' : 'badge-resolved'
              }`}
            >
              {cb.state === 'OPEN' ? (
                <ShieldOff size={11} aria-hidden="true" />
              ) : (
                <ShieldCheck size={11} aria-hidden="true" />
              )}
              {cb.state}
            </span>
          </div>

          <div className="grid-3" style={{ gap: 8 }}>
            <div className="event-card" style={{ padding: 9 }}>
              <span style={{ fontSize: 11, color: '#94a3b8' }}>滑窗失败率</span>
              <span className="mono" style={{ fontSize: 18, fontWeight: 700, color: failureRatePct >= 50 ? '#fda4af' : '#6ee7b7' }}>
                {failureRatePct}%
              </span>
            </div>
            <div className="event-card" style={{ padding: 9 }}>
              <span style={{ fontSize: 11, color: '#94a3b8' }}>连续失败 / 滑窗样本</span>
              <span className="mono" style={{ fontSize: 18, fontWeight: 700, color: '#f8fafc' }}>
                {cb.consecutiveFailures} <span style={{ fontSize: 12, color: '#94a3b8' }}>/ {cb.windowSamples}</span>
              </span>
            </div>
            <div className="event-card" style={{ padding: 9 }}>
              <span style={{ fontSize: 11, color: '#94a3b8' }}>累计熔断跳闸</span>
              <span className="mono" style={{ fontSize: 18, fontWeight: 700, color: '#fcd34d' }}>
                {cb.totalTrips} 次
              </span>
            </div>
          </div>

          <div className="mono" style={{ fontSize: 11.5, color: cb.lastTripReason ? '#fda4af' : '#94a3b8' }}>
            {cb.lastTripReason
              ? `最近跳闸原因：${cb.lastTripReason}（已自动短路交由 DeterministicRuleFallbackEngine 产出 DEGRADED_DONE）`
              : `稳态运行中：TTFT 阈值 ${cb.ttftTimeoutMs}ms · 冷却期 ${cb.openCooldownMs}ms（连败 3 次或失败率 ≥ 50% 自动跳闸）`}
          </div>
        </article>
      </section>

      <section className="grid-2">
        <article className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <h3 className="panel-title" style={{ margin: 0 }}>
              <Radar size={15} color="#a78bfa" aria-hidden="true" /> Redisson 布隆过滤器 · 恶意扫描攻防演练
            </h3>
            <button type="button" className="btn btn-cyan btn-sm" disabled={scanning} onClick={onRunBloomScan}>
              <Zap size={12} aria-hidden="true" /> {scanning ? '扫描压测中...' : '发射 20 次假工单号扫描'}
            </button>
          </div>
          <p style={{ margin: 0, fontSize: 12.5, color: '#94a3b8' }}>
            随机生成不存在的 <code className="mono">OPS-FAKE-*</code> 工单号请求{' '}
            <code className="mono">GET /api/tickets/{'{ticketNo}'}</code>，验证 Redisson 布隆过滤器在 Redis 内存层零 DB 穿透拦截。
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
                {cacheStats.cacheHitCount}{' '}
                <span style={{ fontSize: 12, color: '#94a3b8' }}>/ {cacheStats.dbFallbackCount}</span>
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
            <h3 className="panel-title" style={{ margin: 0 }}>
              <ShieldCheck size={15} color="#10b981" aria-hidden="true" /> RocketMQ 5.3 事务建单 &amp; 延时关单
            </h3>
            <span className="badge badge-resolved">Phase 2 ~ 3 已验绿</span>
          </div>
          <pre className="code-block">
{`Producer Group : OPSPILOT_ALERT_TX_PRODUCER
Investigate    : OPSPILOT_ALERT_INVESTIGATE (Half Message 事务建单)
Approval Delay : OPSPILOT_APPROVAL_TIMEOUT (15 分钟延时自动关单)
消费幂等租约   : ops_mq_idempotent (180s lease, lock_owner=node:uuid)
宕机自动接管   : WHERE biz_key=? AND status=0 AND lease_expire_time < NOW(3)
HITL 并发仲裁  : 短事务固定锁序 (ops_ticket_action -> ops_ticket) 双表 CAS`}
          </pre>
        </article>
      </section>

      <section className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <h3 className="panel-title" style={{ margin: 0 }}>
            Redis 键空间与 volatile-lru TTL 治理规范
          </h3>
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
                  <td data-label="TTL 策略" className="mono">
                    {row.ttl}
                  </td>
                  <td data-label="淘汰与一致性约束">{row.eviction}</td>
                  <td data-label="唯一代码落点" className="mono">
                    {row.codeLocation}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  );
}
