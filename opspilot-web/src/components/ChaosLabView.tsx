import {
  AlertTriangle,
  CheckCircle2,
  Cpu,
  Database,
  Eye,
  HardDrive,
  MailWarning,
  RotateCcw,
  Shield,
} from 'lucide-react';
import type { SimFaultDomain, SimulatorStatus } from '../types/opspilot';

interface ChaosLabViewProps {
  simStatus: SimulatorStatus;
  busyAction: string | null;
  onTriggerFault: (domain: SimFaultDomain) => void;
  onRecoverFault: (domain: SimFaultDomain | 'ALL') => void;
}

export function ChaosLabView({ simStatus, busyAction, onTriggerFault, onRecoverFault }: ChaosLabViewProps) {
  const dbPct = Math.min(
    100,
    Math.round((simStatus.dbPool.activeConnections / Math.max(1, simStatus.dbPool.maxPoolSize)) * 100),
  );
  const appPct = Math.min(
    100,
    Math.round((simStatus.appThreadPool.queueSize / Math.max(1, simStatus.appThreadPool.queueCapacity)) * 100),
  );
  const redisBigKeyCount = simStatus.redisBigKeyCount ?? 0;
  const redisActive = Boolean(simStatus.simulator.redisFaultActive) || redisBigKeyCount > 0;
  const redisPct = redisActive ? Math.min(100, Math.max(60, redisBigKeyCount * 33)) : 0;

  const mqLag = simStatus.mqLag?.consumerLag ?? simStatus.simulator.mqConsumerLag ?? 0;
  const mqDlq = simStatus.mqLag?.dlqCount ?? simStatus.simulator.mqDlqCount ?? 0;
  const mqPaused = Boolean(simStatus.mqLag?.paused ?? simStatus.simulator.mqConsumerPaused);
  const mqPct = mqPaused || mqLag > 0 ? Math.min(100, Math.max(25, Math.round((mqLag / 5000) * 100))) : 0;

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
      <section className="card" style={{ padding: 16 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10 }}>
          <div>
            <h2 style={{ margin: 0, fontSize: 15 }}>控制面 / 探针面 / 四域数据面 · 物理隔离故障靶场</h2>
            <p style={{ margin: '4px 0 0', color: '#94a3b8', fontSize: 12.5 }}>
              支持一键点燃 DB / APP / REDIS / MQ 四域故障或复合故障，靶场与平台连接池、线程池、Redis 键空间、MQ Topic 严格隔离，控制面读写 RT 稳守 &lt; 20ms。
            </p>
          </div>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <button type="button" className="btn btn-danger" disabled={busyAction !== null} onClick={() => onTriggerFault('DB')}>
              <Database size={13} aria-hidden="true" /> DB 慢SQL
            </button>
            <button type="button" className="btn btn-amber" disabled={busyAction !== null} onClick={() => onTriggerFault('APP')}>
              <AlertTriangle size={13} aria-hidden="true" /> APP 线程池+NPE
            </button>
            <button type="button" className="btn btn-violet" disabled={busyAction !== null} onClick={() => onTriggerFault('REDIS')}>
              <HardDrive size={13} aria-hidden="true" /> REDIS 大Key
            </button>
            <button type="button" className="btn btn-blue" disabled={busyAction !== null} onClick={() => onTriggerFault('MQ')}>
              <MailWarning size={13} aria-hidden="true" /> MQ 积压+DLQ
            </button>
            <button type="button" className="btn btn-emerald" disabled={busyAction !== null} onClick={() => onRecoverFault('ALL')}>
              <RotateCcw size={13} aria-hidden="true" /> 全部一键复原
            </button>
          </div>
        </div>
      </section>

      <section className="grid-2">
        <article className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <h3 className="panel-title" style={{ margin: 0 }}>
              <Shield size={15} color="#10b981" aria-hidden="true" /> 控制面 · Control Plane
            </h3>
            <span className="badge badge-resolved">
              <CheckCircle2 size={11} aria-hidden="true" /> 隔离健康
            </span>
          </div>
          <div className="mono" style={{ fontSize: 12, color: '#94a3b8' }}>
            <div>DataSource: opspilot-control-pool (@Primary · MySQL opspilot · max=15)</div>
            <div>Executor: investigationExecutor (ops-inv-*) + TraceTaskDecorator MDC 透传</div>
            <div>Redis 控制面: opspilot:alert:* / opspilot:bf:* / opspilot:rl:* / opspilot:cb:*</div>
            <div>MQ 控制面: OPSPILOT_ALERT_INVESTIGATE / OPSPILOT_APPROVAL_TIMEOUT</div>
          </div>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: '14%', background: '#10b981' }} />
          </div>
          <div className="kpi-meta">
            <span>压测稳态 RT</span>
            <span className="mono" style={{ color: '#10b981' }}>
              4 ~ 14 ms (&lt; 20ms 红线)
            </span>
          </div>
        </article>

        <article className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
            <h3 className="panel-title" style={{ margin: 0 }}>
              <Eye size={15} color="#22d3ee" aria-hidden="true" /> 探针面 · Probe Plane (只读 SPI)
            </h3>
            <span className="badge badge-active">readOnly=true</span>
          </div>
          <div className="mono" style={{ fontSize: 12, color: '#94a3b8' }}>
            <div>DataSource: opspilot-probe-pool (独立只读 · maxPoolSize=3)</div>
            <div>SPI 端口: TargetProbePort / TargetRemediationPort (六边形零循环)</div>
            <div>当前捕获慢 SQL: {simStatus.activeSlowSqlCount} 条 · Redis 大 Key: {redisBigKeyCount} 个</div>
            <div>MQ 探针观测: lag={mqLag} · DLQ={mqDlq}</div>
          </div>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: '25%', background: '#22d3ee' }} />
          </div>
          <div className="kpi-meta">
            <span>洋葱安全截断</span>
            <span className="mono" style={{ color: '#22d3ee' }}>
              单次工具出参 ≤ 4KB + 敏感信息脱敏
            </span>
          </div>
        </article>
      </section>

      <section className="grid-2">
        <article
          className={`card ${dbPct >= 80 || simStatus.simulator.dbFaultActive ? 'alert-hot' : ''}`}
          style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}
        >
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
            <h3 className="panel-title" style={{ margin: 0 }}>
              <Database size={15} color="#f43f5e" aria-hidden="true" /> DB 靶场 · 连接池与慢 SQL
            </h3>
            <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
              <span className={`badge ${dbPct >= 80 ? 'badge-p0' : 'badge-resolved'}`}>
                {dbPct >= 80 ? '满载演练中' : '空闲'}
              </span>
              <button
                type="button"
                className="btn btn-sm btn-emerald"
                disabled={busyAction !== null}
                onClick={() => onRecoverFault('DB')}
              >
                恢复 DB
              </button>
            </div>
          </div>
          <div className="mono" style={{ fontSize: 12, color: '#94a3b8' }}>
            <div>
              DB Pool: {simStatus.dbPool.poolName} ({simStatus.dbPool.activeConnections}/{simStatus.dbPool.maxPoolSize})
            </div>
            <div>等待线程: {simStatus.dbPool.threadsAwaitingConnection} · 活跃慢 SQL: {simStatus.activeSlowSqlCount}</div>
            <div>超时策略: connectionTimeout=2000ms 快速失败</div>
          </div>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: `${dbPct}%`, background: dbPct >= 80 ? '#f43f5e' : '#10b981' }} />
          </div>
          <div className="kpi-meta">
            <span>纵深白名单标签</span>
            <span className="mono" style={{ color: '#fda4af' }}>
              opspilot_sim + /* opspilot-sim-slow-sql */
            </span>
          </div>
        </article>

        <article
          className={`card ${appPct >= 50 || simStatus.simulator.appNpeEnabled ? 'alert-hot' : ''}`}
          style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}
        >
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
            <h3 className="panel-title" style={{ margin: 0 }}>
              <Cpu size={15} color="#f59e0b" aria-hidden="true" /> APP 靶场 · 线程池与 NPE 缺陷
            </h3>
            <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
              <span className={`badge ${simStatus.simulator.appNpeEnabled || appPct >= 50 ? 'badge-p1' : 'badge-resolved'}`}>
                {simStatus.simulator.appNpeEnabled || appPct >= 50 ? '故障激活' : '空闲'}
              </span>
              <button
                type="button"
                className="btn btn-sm btn-emerald"
                disabled={busyAction !== null}
                onClick={() => onRecoverFault('APP')}
              >
                恢复 APP
              </button>
            </div>
          </div>
          <div className="mono" style={{ fontSize: 12, color: '#94a3b8' }}>
            <div>
              APP Pool: {simStatus.appThreadPool.poolName} (活跃 {simStatus.appThreadPool.activeCount}/
              {simStatus.appThreadPool.maxPoolSize} · 队列 {simStatus.appThreadPool.queueSize}/
              {simStatus.appThreadPool.queueCapacity})
            </div>
            <div>
              累计拒绝: {simStatus.appThreadPool.rejectedCount} · 环形缓冲日志: {simStatus.simulator.bufferedErrorLogs}
            </div>
            <div>
              NPE 开关: {simStatus.simulator.appNpeEnabled ? 'ON' : 'OFF'} · 降级开关:{' '}
              {simStatus.simulator.degradeSwitches['/api/simulator/order'] ? 'DEGRADED_OK' : 'NORMAL'}
            </div>
          </div>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: `${appPct}%`, background: appPct >= 75 ? '#f43f5e' : '#f59e0b' }} />
          </div>
          <div className="kpi-meta">
            <span>安全修复白名单</span>
            <span className="mono" style={{ color: '#fcd34d' }}>
              toggleDegradeSwitch(/api/simulator/order)
            </span>
          </div>
        </article>

        <article
          className={`card ${redisActive ? 'alert-hot' : ''}`}
          style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}
        >
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
            <h3 className="panel-title" style={{ margin: 0 }}>
              <HardDrive size={15} color="#a78bfa" aria-hidden="true" /> REDIS 靶场 · 大 Key 与慢日志
            </h3>
            <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
              <span className={`badge ${redisActive ? 'badge-p0' : 'badge-resolved'}`}>
                {redisActive ? `大Key ${Math.max(1, redisBigKeyCount)} 个` : '空闲'}
              </span>
              <button
                type="button"
                className="btn btn-sm btn-emerald"
                disabled={busyAction !== null}
                onClick={() => onRecoverFault('REDIS')}
              >
                恢复 REDIS
              </button>
            </div>
          </div>
          <div className="mono" style={{ fontSize: 12, color: '#94a3b8' }}>
            <div>隔离键空间: sim:biz:bigkey:* (强制 30min TTL，与 opspilot:* 物理隔离)</div>
            <div>当前扫描大 Key 数: {redisBigKeyCount} (单 Key 512KB 模拟阻塞)</div>
            <div>高危工具护栏: deleteOrExpireKey 严禁触碰任何 opspilot:* 控制面键</div>
          </div>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: `${redisPct}%`, background: redisActive ? '#a78bfa' : '#10b981' }} />
          </div>
          <div className="kpi-meta">
            <span>纵深白名单前缀</span>
            <span className="mono" style={{ color: '#ddd6fe' }}>
              仅允许 UNLINK sim:biz:*
            </span>
          </div>
        </article>

        <article
          className={`card ${mqPaused || mqLag > 0 ? 'alert-hot' : ''}`}
          style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 10 }}
        >
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 8 }}>
            <h3 className="panel-title" style={{ margin: 0 }}>
              <MailWarning size={15} color="#3b82f6" aria-hidden="true" /> MQ 靶场 · 消费暂停积压与死信
            </h3>
            <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
              <span className={`badge ${mqPaused || mqLag > 0 ? 'badge-p0' : 'badge-resolved'}`}>
                {mqPaused ? '消费组暂停' : mqLag > 0 ? `积压 ${mqLag}` : '空闲'}
              </span>
              <button
                type="button"
                className="btn btn-sm btn-emerald"
                disabled={busyAction !== null}
                onClick={() => onRecoverFault('MQ')}
              >
                恢复 MQ
              </button>
            </div>
          </div>
          <div className="mono" style={{ fontSize: 12, color: '#94a3b8' }}>
            <div>Topic: {simStatus.mqLag?.topic ?? 'SIM_ORDER_EVENT_TOPIC'}</div>
            <div>Group: {simStatus.mqLag?.consumerGroup ?? 'SIM_ORDER_CONSUMER_GROUP'}</div>
            <div>
              当前积压 (Lag): {mqLag} · 死信样本 (DLQ): {mqDlq} · 消费态: {mqPaused ? 'PAUSED' : 'RUNNING'}
            </div>
          </div>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: `${mqPct}%`, background: mqPct > 0 ? '#3b82f6' : '#10b981' }} />
          </div>
          <div className="kpi-meta">
            <span>纵深白名单消费组</span>
            <span className="mono" style={{ color: '#93c5fd' }}>
              仅允许恢复 SIM_*（绝不碰 OPSPILOT_*）
            </span>
          </div>
        </article>
      </section>
    </div>
  );
}
