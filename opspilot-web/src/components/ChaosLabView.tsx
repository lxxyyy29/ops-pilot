import { AlertTriangle, Cpu, Database, Eye, RotateCcw, Shield } from 'lucide-react';
import type { SimulatorStatus } from '../types/opspilot';

interface ChaosLabViewProps {
  simStatus: SimulatorStatus;
  busyAction: string | null;
  onTriggerFault: (domain: 'DB' | 'APP') => void;
  onRecoverFault: (domain: 'DB' | 'APP' | 'ALL') => void;
}

export function ChaosLabView({ simStatus, busyAction, onTriggerFault, onRecoverFault }: ChaosLabViewProps) {
  const dbPct = Math.round(
    (simStatus.dbPool.activeConnections / Math.max(1, simStatus.dbPool.maxPoolSize)) * 100,
  );
  const appPct = Math.round(
    (simStatus.appThreadPool.queueSize / Math.max(1, simStatus.appThreadPool.queueCapacity)) * 100,
  );

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
      <section className="card" style={{ padding: 16 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10 }}>
          <div>
            <h2 style={{ margin: 0, fontSize: 15 }}>控制面 / 探针面 / 数据面 · 三面物理隔离沙箱</h2>
            <p style={{ margin: '4px 0 0', color: '#94a3b8', fontSize: 12.5 }}>
              故意把数据面连接池（pool=5）和线程池（queue=20）打满，证明控制面工单库（RT &lt; 20ms）与只读探针池零阻塞。
            </p>
          </div>
          <div style={{ display: 'flex', gap: 8 }}>
            <button type="button" className="btn btn-danger" disabled={busyAction !== null} onClick={() => onTriggerFault('DB')}>
              <Database size={13} /> 打满 DB 连接池
            </button>
            <button type="button" className="btn btn-amber" disabled={busyAction !== null} onClick={() => onTriggerFault('APP')}>
              <AlertTriangle size={13} /> 塞满 APP 线程池 + NPE
            </button>
            <button type="button" className="btn btn-emerald" disabled={busyAction !== null} onClick={() => onRecoverFault('ALL')}>
              <RotateCcw size={13} /> 全部一键复原
            </button>
          </div>
        </div>
      </section>

      <section className="grid-3">
        <article className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <span className="panel-title">
              <Shield size={15} color="#10b981" /> 控制面 · Control Plane
            </span>
            <span className="badge badge-resolved">隔离健康</span>
          </div>
          <div className="mono" style={{ fontSize: 12, color: '#94a3b8' }}>
            <div>DataSource: opspilot-control-pool (@Primary)</div>
            <div>MySQL DB: opspilot · maxPoolSize=15</div>
            <div>Executor: investigationExecutor (ops-inv-*)</div>
            <div>MDC 透传: TraceTaskDecorator + finally 清理</div>
          </div>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: '14%', background: '#10b981' }} />
          </div>
          <div className="kpi-meta">
            <span>压测稳态 RT</span>
            <span className="mono" style={{ color: '#10b981' }}>4 ~ 14 ms (&lt; 20ms 红线)</span>
          </div>
        </article>

        <article className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <span className="panel-title">
              <Eye size={15} color="#22d3ee" /> 探针面 · Probe Plane
            </span>
            <span className="badge badge-active">readOnly=true</span>
          </div>
          <div className="mono" style={{ fontSize: 12, color: '#94a3b8' }}>
            <div>DataSource: opspilot-probe-pool (独立只读)</div>
            <div>MySQL DB: opspilot_sim · maxPoolSize=3</div>
            <div>SPI 契约: TargetProbePort (六边形端口)</div>
            <div>当前捕获慢 SQL: {simStatus.activeSlowSqlCount} 条</div>
          </div>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: '25%', background: '#22d3ee' }} />
          </div>
          <div className="kpi-meta">
            <span>SHOW FULL PROCESSLIST</span>
            <span className="mono" style={{ color: '#22d3ee' }}>512 字符截断防 Token 爆炸</span>
          </div>
        </article>

        <article
          className={`card ${dbPct >= 80 || appPct >= 50 ? 'alert-hot' : ''}`}
          style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}
        >
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <span className="panel-title">
              <Cpu size={15} color="#f43f5e" /> 数据面 · FaultSimulator 靶场
            </span>
            <span className={`badge ${dbPct >= 80 || appPct >= 50 ? 'badge-p0' : 'badge-resolved'}`}>
              {dbPct >= 80 || appPct >= 50 ? '故障演练中' : '空闲'}
            </span>
          </div>
          <div className="mono" style={{ fontSize: 12, color: '#94a3b8' }}>
            <div>DB Pool: {simStatus.dbPool.poolName} ({simStatus.dbPool.activeConnections}/{simStatus.dbPool.maxPoolSize})</div>
            <div>超时策略: connectionTimeout=2000ms 快速失败</div>
            <div>APP Pool: sim-biz- (队列 {simStatus.appThreadPool.queueSize}/{simStatus.appThreadPool.queueCapacity})</div>
            <div>累计拒绝: {simStatus.appThreadPool.rejectedCount} · 缓冲日志: {simStatus.simulator.bufferedErrorLogs}</div>
          </div>
          <div className="meter-track">
            <div
              className="meter-fill"
              style={{ width: `${Math.max(dbPct, appPct)}%`, background: Math.max(dbPct, appPct) >= 80 ? '#f43f5e' : '#f59e0b' }}
            />
          </div>
          <div className="kpi-meta">
            <span>白名单标签</span>
            <span className="mono" style={{ color: '#fda4af' }}>/* opspilot-sim-slow-sql */</span>
          </div>
        </article>
      </section>
    </div>
  );
}
