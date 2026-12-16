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
    plane: '老化防饥饿限流',
    ttl: '无 TTL + 许可租约',
    eviction: '禁止淘汰；许可自带租约防节点崩溃漏槽',
    codeLocation: 'PriorityAgingRateLimiter',
  },
  {
    keyPattern: 'opspilot:cb:llm:state',
    plane: '三态熔断器镜像',
    ttl: '无 TTL (-1)',
    eviction: '同步镜像 CLOSED / OPEN / HALF_OPEN',
    codeLocation: 'LlmCircuitBreaker',
  },
  {
    keyPattern: 'opspilot:cache:ticket:{no}',
    plane: '工单详情热读',
    ttl: '300 ~ 600s 随机',
    eviction: '允许淘汰；状态跃迁主动失效',
    codeLocation: 'TicketQueryCacheService',
  },
  {
    keyPattern: 'sim:biz:bigkey:*',
    plane: 'REDIS 故障靶场',
    ttl: '1800s (30min)',
    eviction: '与控制面物理隔离，仅允许靶场白名单 UNLINK',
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
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      <section className="card" style={{ padding: 16 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 12 }}>
          <div>
            <h2 style={{ margin: 0, fontSize: 15 }}>系统自我保护机制（防雪崩、防饿死、防刷库）</h2>
            <p style={{ margin: '4px 0 0', color: '#94a3b8', fontSize: 13 }}>
              即使外部大模型接口变慢宕机、线上告警突然暴增、或者有人恶意乱刷不存在的工单号，OpsPilot 依然能稳住服务不崩溃。
            </p>
          </div>
          <button type="button" className="btn btn-sm" disabled={govBusy} onClick={onRefreshGovernance}>
            <RefreshCw size={13} aria-hidden="true" /> 刷新最新数据
          </button>
        </div>
      </section>

      {/* 1. 大模型熔断降级 */}
      <article className={`card ${cb.state !== 'CLOSED' ? 'card-hot' : ''}`} style={{ padding: 18, display: 'flex', flexDirection: 'column', gap: 14 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', gap: 12, flexWrap: 'wrap' }}>
          <div>
            <h3 className="panel-title">
              <Activity size={16} color={cb.state === 'OPEN' ? '#f43f5e' : '#10b981'} aria-hidden="true" />
              1. 防雪崩：大模型三态熔断 + 本地规则降级
            </h3>
            <p style={{ margin: '5px 0 0', fontSize: 13, color: '#cbd5e1' }}>
              如果大模型连续 3 次超时（超过 {cb.ttftTimeoutMs}ms）或报错，系统会自动「跳闸熔断」，立刻切到本地确定性规则引擎出报告，不让排障卡死。
            </p>
          </div>
          <span
            className={`badge ${
              cb.state === 'OPEN' ? 'badge-danger' : cb.state === 'HALF_OPEN' ? 'badge-warn' : 'badge-ok'
            }`}
          >
            {cb.state === 'OPEN' ? <ShieldOff size={12} aria-hidden="true" /> : <ShieldCheck size={12} aria-hidden="true" />}
            {cb.state === 'OPEN' ? '已熔断 · 自动降级中 (OPEN)' : cb.state === 'HALF_OPEN' ? '半开探测中 (HALF_OPEN)' : '正常通流 (CLOSED)'}
          </span>
        </div>

        <div className="grid-3">
          <div className="stat-tile">
            <span className="stat-label">近期失败率（≥50% 跳闸）</span>
            <span className="stat-value" style={{ color: failureRatePct >= 50 ? '#fda4af' : '#6ee7b7' }}>
              {failureRatePct}%
            </span>
          </div>
          <div className="stat-tile">
            <span className="stat-label">连续失败次数（达 3 次跳闸）</span>
            <span className="stat-value">
              {cb.consecutiveFailures} <span style={{ fontSize: 13, color: '#94a3b8' }}>/ {cb.windowSamples} 样本</span>
            </span>
          </div>
          <div className="stat-tile">
            <span className="stat-label">累计触发熔断次数</span>
            <span className="stat-value" style={{ color: '#fde68a' }}>
              {cb.totalTrips} 次
            </span>
          </div>
        </div>

        {cb.lastTripReason && (
          <div style={{ fontSize: 12.5, color: '#fda4af' }}>
            最近跳闸原因：{cb.lastTripReason}（此时去「故障排障演练台」发起排障，会自动走本地规则兜底）
          </div>
        )}

        <div style={{ display: 'flex', gap: 10, flexWrap: 'wrap' }}>
          {mode === 'demo' && (
            <button type="button" className="btn btn-danger btn-sm" disabled={govBusy} onClick={onSimulateCircuitTrip}>
              <AlertOctagon size={13} aria-hidden="true" /> 模拟大模型连续超时（触发熔断）
            </button>
          )}
          <button type="button" className="btn btn-emerald btn-sm" disabled={govBusy} onClick={onResetCircuit}>
            <RotateCcw size={13} aria-hidden="true" /> 手动恢复正常 (CLOSED)
          </button>
        </div>
      </article>

      <div className="grid-2">
        {/* 2. 分级限流 */}
        <article className="card" style={{ padding: 18, display: 'flex', flexDirection: 'column', gap: 14 }}>
          <div className="timeline-head">
            <h3 className="panel-title">
              <Gauge size={16} color="#22d3ee" aria-hidden="true" /> 2. 防饥饿：高并发分级限流
            </h3>
            <span className="badge badge-info">
              当前并发 {rl.activePermits} / {rl.maxCapacity}
            </span>
          </div>
          <p style={{ margin: 0, fontSize: 13, color: '#cbd5e1' }}>
            槽位紧张时给紧急故障留足通道（P0 可用 100%、P1 用 70%、P2 用 40%）；低优 P2 等久了会自动「老化提权」，确保永远不会饿死。
          </p>
          <div className="meter-track">
            <div
              className="meter-fill"
              style={{
                width: `${permitPct}%`,
                background: permitPct >= 80 ? '#f43f5e' : permitPct >= 50 ? '#f59e0b' : '#22d3ee',
              }}
            />
          </div>
          <div className="grid-3">
            <div className="stat-tile">
              <span className="stat-label">P0 紧急放行</span>
              <span className="stat-value" style={{ color: '#fda4af' }}>{rl.p0Granted}</span>
            </div>
            <div className="stat-tile">
              <span className="stat-label">P1 重要放行</span>
              <span className="stat-value" style={{ color: '#fde68a' }}>{rl.p1Granted}</span>
            </div>
            <div className="stat-tile">
              <span className="stat-label">P2 普通放行</span>
              <span className="stat-value" style={{ color: '#93c5fd' }}>{rl.p2Granted}</span>
            </div>
          </div>
          <div className="ticket-row ticket-sub">
            <span>
              已自动老化提权：<strong style={{ color: '#6ee7b7' }}>{rl.agedPromotedCount} 次</strong>
            </span>
            <span>当前排队：{rl.queuedRequests} · 超时拒绝：{rl.rejectedCount}</span>
          </div>
        </article>

        {/* 3. 布隆防穿透 */}
        <article className="card" style={{ padding: 18, display: 'flex', flexDirection: 'column', gap: 14 }}>
          <div className="timeline-head">
            <h3 className="panel-title">
              <Radar size={16} color="#a78bfa" aria-hidden="true" /> 3. 防刷库：布隆过滤器防穿透
            </h3>
            <button type="button" className="btn btn-cyan btn-sm" disabled={scanning} onClick={onRunBloomScan}>
              <Zap size={13} aria-hidden="true" /> {scanning ? '攻击测试中...' : '发起 20 次假单号攻击测试'}
            </button>
          </div>
          <p style={{ margin: 0, fontSize: 13, color: '#cbd5e1' }}>
            模拟黑客随机生成 20 个不存在的假工单号疯狂查询，验证请求在 Redis 内存层就被直接拦掉，不会把数据库打挂。
          </p>
          <div className="grid-2" style={{ gap: 10 }}>
            <div className="stat-tile">
              <span className="stat-label">布隆内存层直接拦截</span>
              <span className="stat-value" style={{ color: '#c4b5fd' }}>{cacheStats.bloomBlockedCount} 次</span>
            </div>
            <div className="stat-tile">
              <span className="stat-label">正常缓存命中 / 打到数据库</span>
              <span className="stat-value" style={{ color: '#6ee7b7' }}>
                {cacheStats.cacheHitCount} <span style={{ fontSize: 13, color: '#94a3b8' }}>/ {cacheStats.dbFallbackCount}</span>
              </span>
            </div>
          </div>
          {lastScanSummary && (
            <div style={{ fontSize: 12.5, color: '#6ee7b7' }}>
              ✓ {lastScanSummary}
            </div>
          )}
        </article>
      </div>

      {/* 折叠的底层架构参考，减少页面噪音 */}
      <details className="disclosure">
        <summary>查看底层架构规范（Redis Key 过期治理表 &amp; RocketMQ 事务租约细节）</summary>
        <div className="disclosure-body" style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
          <div tabIndex={0} role="region" aria-label="Redis 键 TTL 治理规范表" className="table-wrapper scroller">
            <table className="data-table">
              <thead>
                <tr>
                  <th scope="col">Redis Key 模式</th>
                  <th scope="col">用途</th>
                  <th scope="col">TTL 策略</th>
                  <th scope="col">淘汰与一致性约束</th>
                  <th scope="col">对应 Java 类</th>
                </tr>
              </thead>
              <tbody>
                {REDIS_TTL_RULES.map((row) => (
                  <tr key={row.keyPattern}>
                    <th scope="row">{row.keyPattern}</th>
                    <td>{row.plane}</td>
                    <td className="mono">{row.ttl}</td>
                    <td>{row.eviction}</td>
                    <td className="mono">{row.codeLocation}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>

          <pre className="code-block">
{`RocketMQ 5.3 强一致链路：
• 告警建单 Topic : OPSPILOT_ALERT_INVESTIGATE（Half Message 本地事务建单）
• 审批超时 Topic : OPSPILOT_APPROVAL_TIMEOUT（15 分钟延时自动关单）
• 崩溃租约幂等   : ops_mq_idempotent（180s lease + lock_owner 防节点宕机死锁与 ABA）`}
          </pre>
        </div>
      </details>
    </div>
  );
}
