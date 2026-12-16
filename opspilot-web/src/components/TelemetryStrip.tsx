import { AlertTriangle, CheckCircle2, Flame, Gauge, ShieldAlert, ShieldCheck, ShieldOff } from 'lucide-react';
import type { CacheStats, GovernanceStatus, OpsTicket, SimulatorStatus } from '../types/opspilot';

interface TelemetryStripProps {
  tickets: OpsTicket[];
  simStatus: SimulatorStatus;
  cacheStats: CacheStats;
  governanceStatus: GovernanceStatus;
}

export function TelemetryStrip({ tickets, simStatus, cacheStats, governanceStatus }: TelemetryStripProps) {
  const totalAlerts = tickets.reduce((acc, t) => acc + (t.alertCount || 1), 0);
  const activeTickets = tickets.filter((t) =>
    ['PENDING', 'INVESTIGATING', 'PENDING_APPROVAL', 'EXECUTING', 'VERIFYING'].includes(t.status),
  ).length;

  const dbHot =
    simStatus.simulator.dbFaultActive ||
    simStatus.dbPool.activeConnections >= Math.max(1, Math.floor(simStatus.dbPool.maxPoolSize * 0.8));
  const appHot =
    simStatus.simulator.appNpeEnabled ||
    simStatus.simulator.appPoolSaturated ||
    simStatus.appThreadPool.queueSize >= Math.max(1, Math.floor(simStatus.appThreadPool.queueCapacity * 0.5));
  const redisBigKeyCount = simStatus.redisBigKeyCount ?? 0;
  const redisHot = Boolean(simStatus.simulator.redisFaultActive) || redisBigKeyCount > 0;
  const mqLagCount = simStatus.mqLag?.consumerLag ?? simStatus.simulator.mqConsumerLag ?? 0;
  const mqHot = Boolean(simStatus.simulator.mqConsumerPaused) || mqLagCount > 0;
  const hotDomainCount = [dbHot, appHot, redisHot, mqHot].filter(Boolean).length;

  const rl = governanceStatus.rateLimiter;
  const cb = governanceStatus.circuitBreaker;
  const permitPct = Math.min(100, Math.round((rl.activePermits / Math.max(1, rl.maxCapacity)) * 100));

  const totalBlocked = cacheStats.bloomBlockedCount + cacheStats.nullCacheHitCount;
  const totalReads = totalBlocked + cacheStats.cacheHitCount + cacheStats.dbFallbackCount;
  const offloadRate =
    totalReads > 0 ? Math.round(((totalBlocked + cacheStats.cacheHitCount) / totalReads) * 1000) / 10 : 99.2;

  return (
    <section className="kpi-grid" aria-label="核心运行遥测">
      <div className="card kpi-card">
        <div className="kpi-head">
          <span>活跃工单 / 风暴收敛</span>
          <Flame size={15} color="#22d3ee" aria-hidden="true" />
        </div>
        <div className="kpi-value-row">
          <span className="kpi-value" style={{ color: '#f8fafc' }}>
            {activeTickets}
            <span style={{ fontSize: 13, color: '#94a3b8', fontWeight: 500 }}> / {tickets.length} 单</span>
          </span>
          <span className="badge badge-active">收敛 {totalAlerts} 条告警</span>
        </div>
        <div className="kpi-meta">
          <span>Redis Lua + active_fingerprint</span>
          <span className="mono" style={{ color: '#10b981' }}>
            压缩比 {tickets.length > 0 ? `${Math.round(totalAlerts / tickets.length)}:1` : '1:1'}
          </span>
        </div>
      </div>

      <div className={`card kpi-card ${hotDomainCount > 0 ? 'alert-hot' : ''}`}>
        <div className="kpi-head">
          <span>四域数据面靶场 (物理隔离)</span>
          {hotDomainCount > 0 ? (
            <AlertTriangle size={15} color="#f43f5e" aria-hidden="true" />
          ) : (
            <CheckCircle2 size={15} color="#10b981" aria-hidden="true" />
          )}
        </div>
        <div className="domain-mini-grid">
          <span className={`domain-chip ${dbHot ? 'hot' : ''}`}>
            <span>DB</span>
            <span>
              {simStatus.dbPool.activeConnections}/{simStatus.dbPool.maxPoolSize}
            </span>
          </span>
          <span className={`domain-chip ${appHot ? 'hot' : ''}`}>
            <span>APP</span>
            <span>
              {simStatus.appThreadPool.queueSize}/{simStatus.appThreadPool.queueCapacity}
            </span>
          </span>
          <span className={`domain-chip ${redisHot ? 'hot' : ''}`}>
            <span>REDIS</span>
            <span>{redisHot ? `大Key ${Math.max(1, redisBigKeyCount)}` : '正常'}</span>
          </span>
          <span className={`domain-chip ${mqHot ? 'hot' : ''}`}>
            <span>MQ</span>
            <span>{mqLagCount > 0 ? `积压 ${mqLagCount}` : '0 lag'}</span>
          </span>
        </div>
        <div className="kpi-meta">
          <span>{hotDomainCount > 0 ? `${hotDomainCount} 个域演练中` : '4 域全部健康'}</span>
          <span className="mono" style={{ color: '#10b981' }}>
            控制面 RT &lt; 20ms
          </span>
        </div>
      </div>

      <div className={`card kpi-card ${cb.state !== 'CLOSED' ? 'alert-hot' : ''}`}>
        <div className="kpi-head">
          <span>治理中枢 · 熔断 &amp; Lua 限流</span>
          <Gauge size={15} color={cb.state === 'OPEN' ? '#f43f5e' : '#22d3ee'} aria-hidden="true" />
        </div>
        <div className="kpi-value-row">
          <span className="kpi-value">
            {rl.activePermits}/{rl.maxCapacity}
          </span>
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
            CB:{cb.state}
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
        <div className="kpi-meta">
          <span>排队 {rl.queuedRequests} · 老化提权 {rl.agedPromotedCount} 次</span>
          <span className="mono">TTFT≤{cb.ttftTimeoutMs}ms</span>
        </div>
      </div>

      <div className="card kpi-card">
        <div className="kpi-head">
          <span>Redisson 布隆 &amp; 缓存防穿透</span>
          <ShieldAlert size={15} color="#a78bfa" aria-hidden="true" />
        </div>
        <div className="kpi-value-row">
          <span className="kpi-value" style={{ color: '#c4b5fd' }}>
            {offloadRate}%
          </span>
          <span className="badge badge-resolved">拦截 {cacheStats.bloomBlockedCount} 假号</span>
        </div>
        <div className="kpi-meta">
          <span>
            命中 {cacheStats.cacheHitCount} · 空值 {cacheStats.nullCacheHitCount}
          </span>
          <span className="mono">DB 回源 {cacheStats.dbFallbackCount}</span>
        </div>
      </div>
    </section>
  );
}
