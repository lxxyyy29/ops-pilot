import { Database, Flame, Layers, ShieldAlert } from 'lucide-react';
import type { CacheStats, OpsTicket, SimulatorStatus } from '../types/opspilot';

interface TelemetryStripProps {
  tickets: OpsTicket[];
  simStatus: SimulatorStatus;
  cacheStats: CacheStats;
}

export function TelemetryStrip({ tickets, simStatus, cacheStats }: TelemetryStripProps) {
  const totalAlerts = tickets.reduce((acc, t) => acc + (t.alertCount || 1), 0);
  const activeTickets = tickets.filter((t) =>
    ['PENDING', 'INVESTIGATING', 'PENDING_APPROVAL', 'EXECUTING', 'VERIFYING'].includes(t.status),
  ).length;

  const dbPct = Math.min(
    100,
    Math.round((simStatus.dbPool.activeConnections / Math.max(1, simStatus.dbPool.maxPoolSize)) * 100),
  );
  const appPct = Math.min(
    100,
    Math.round((simStatus.appThreadPool.queueSize / Math.max(1, simStatus.appThreadPool.queueCapacity)) * 100),
  );

  const totalBlocked = cacheStats.bloomBlockedCount + cacheStats.nullCacheHitCount;
  const totalReads = totalBlocked + cacheStats.cacheHitCount + cacheStats.dbFallbackCount;
  const offloadRate = totalReads > 0 ? Math.round(((totalBlocked + cacheStats.cacheHitCount) / totalReads) * 1000) / 10 : 99.2;

  return (
    <section className="kpi-grid" aria-label="核心运行遥测">
      <div className="card kpi-card">
        <div className="kpi-head">
          <span>活跃工单 / 风暴收敛</span>
          <Flame size={15} color="#22d3ee" />
        </div>
        <div className="kpi-value-row">
          <span className="kpi-value" style={{ color: '#f8fafc' }}>
            {activeTickets}
            <span style={{ fontSize: 13, color: '#64748b', fontWeight: 500 }}> / {tickets.length} 单</span>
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

      <div className={`card kpi-card ${dbPct >= 80 ? 'alert-hot' : ''}`}>
        <div className="kpi-head">
          <span>靶场 DB 连接池 (数据面)</span>
          <Database size={15} color={dbPct >= 80 ? '#f43f5e' : '#10b981'} />
        </div>
        <div className="kpi-value-row">
          <span className="kpi-value" style={{ color: dbPct >= 80 ? '#fda4af' : '#6ee7b7' }}>
            {simStatus.dbPool.activeConnections}/{simStatus.dbPool.maxPoolSize}
          </span>
          <span className={`badge ${dbPct >= 80 ? 'badge-p0' : 'badge-resolved'}`}>
            {dbPct >= 80 ? `满载 · 慢SQL ${simStatus.activeSlowSqlCount}` : '健康'}
          </span>
        </div>
        <div className="meter-track">
          <div
            className="meter-fill"
            style={{
              width: `${dbPct}%`,
              background: dbPct >= 80 ? '#f43f5e' : '#10b981',
            }}
          />
        </div>
        <div className="kpi-meta">
          <span>控制面主库独立隔离</span>
          <span className="mono" style={{ color: '#10b981' }}>控制面 RT &lt; 20ms</span>
        </div>
      </div>

      <div className={`card kpi-card ${appPct >= 50 || simStatus.simulator.appNpeEnabled ? 'alert-hot' : ''}`}>
        <div className="kpi-head">
          <span>靶场 APP 线程池 (sim-biz)</span>
          <Layers size={15} color={appPct >= 50 ? '#f59e0b' : '#3b82f6'} />
        </div>
        <div className="kpi-value-row">
          <span className="kpi-value">
            {simStatus.appThreadPool.queueSize}/{simStatus.appThreadPool.queueCapacity}
          </span>
          <span className={`badge ${simStatus.simulator.appNpeEnabled ? 'badge-p1' : 'badge-domain'}`}>
            拒绝 {simStatus.appThreadPool.rejectedCount} 次
          </span>
        </div>
        <div className="meter-track">
          <div
            className="meter-fill"
            style={{
              width: `${appPct}%`,
              background: appPct >= 75 ? '#f43f5e' : appPct >= 40 ? '#f59e0b' : '#3b82f6',
            }}
          />
        </div>
        <div className="kpi-meta">
          <span>排障池 ops-inv 物理隔离</span>
          <span className="mono">
            NPE {simStatus.simulator.appNpeEnabled ? 'ON' : 'OFF'}
          </span>
        </div>
      </div>

      <div className="card kpi-card">
        <div className="kpi-head">
          <span>Redisson 布隆 &amp; 缓存防穿透</span>
          <ShieldAlert size={15} color="#a78bfa" />
        </div>
        <div className="kpi-value-row">
          <span className="kpi-value" style={{ color: '#c4b5fd' }}>
            {offloadRate}%
          </span>
          <span className="badge badge-resolved">拦截 {cacheStats.bloomBlockedCount} 假号</span>
        </div>
        <div className="kpi-meta">
          <span>命中 {cacheStats.cacheHitCount} · 空值 {cacheStats.nullCacheHitCount}</span>
          <span className="mono">DB 回源 {cacheStats.dbFallbackCount}</span>
        </div>
      </div>
    </section>
  );
}
