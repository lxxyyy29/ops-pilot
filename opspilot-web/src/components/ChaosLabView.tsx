import {
  AlertTriangle,
  CheckCircle2,
  Cpu,
  Database,
  HardDrive,
  MailWarning,
  Play,
  RotateCcw,
} from 'lucide-react';
import type { FaultDomain, SimFaultDomain, SimulatorStatus } from '../types/opspilot';

interface ChaosLabViewProps {
  simStatus: SimulatorStatus;
  busyAction: string | null;
  onTriggerFault: (domain: SimFaultDomain) => void;
  onRecoverFault: (domain: SimFaultDomain | 'ALL') => void;
  onJumpToInvestigate: (domain: FaultDomain) => void;
}

export function ChaosLabView({
  simStatus,
  busyAction,
  onTriggerFault,
  onRecoverFault,
  onJumpToInvestigate,
}: ChaosLabViewProps) {
  const dbPct = Math.min(
    100,
    Math.round((simStatus.dbPool.activeConnections / Math.max(1, simStatus.dbPool.maxPoolSize)) * 100),
  );
  const dbHot = simStatus.simulator.dbFaultActive || dbPct >= 80;

  const appPct = Math.min(
    100,
    Math.round((simStatus.appThreadPool.queueSize / Math.max(1, simStatus.appThreadPool.queueCapacity)) * 100),
  );
  const appHot = simStatus.simulator.appNpeEnabled || simStatus.simulator.appPoolSaturated || appPct >= 50;

  const redisBigKeyCount = simStatus.redisBigKeyCount ?? 0;
  const redisHot = Boolean(simStatus.simulator.redisFaultActive) || redisBigKeyCount > 0;
  const redisPct = redisHot ? Math.min(100, Math.max(60, redisBigKeyCount * 33)) : 0;

  const mqLag = simStatus.mqLag?.consumerLag ?? simStatus.simulator.mqConsumerLag ?? 0;
  const mqDlq = simStatus.mqLag?.dlqCount ?? simStatus.simulator.mqDlqCount ?? 0;
  const mqPaused = Boolean(simStatus.mqLag?.paused ?? simStatus.simulator.mqConsumerPaused);
  const mqHot = mqPaused || mqLag > 0;
  const mqPct = mqHot ? Math.min(100, Math.max(30, Math.round((mqLag / 5000) * 100))) : 0;

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      <section className="card" style={{ padding: 16 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 12 }}>
          <div>
            <h2 style={{ margin: 0, fontSize: 15 }}>内置安全演练沙箱（放心把目标搞崩，绝不拖垮平台）</h2>
            <p style={{ margin: '4px 0 0', color: '#94a3b8', fontSize: 13 }}>
              下面 4 个模块都是独立隔离的模拟故障靶场。你可以任意制造单域或组合故障，再点「让 AI 排查」去演练台看系统怎么定位根因。
            </p>
          </div>
          <button
            type="button"
            className="btn btn-emerald"
            disabled={busyAction !== null}
            onClick={() => onRecoverFault('ALL')}
          >
            <RotateCcw size={14} aria-hidden="true" /> 一键恢复全部 4 个靶场
          </button>
        </div>
      </section>

      <section className="grid-2">
        {/* DB */}
        <article className={`card ${dbHot ? 'card-hot' : ''}`} style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="timeline-head">
            <h3 className="panel-title">
              <Database size={16} color="#f43f5e" aria-hidden="true" /> 1. 数据库连接池打满 (DB)
            </h3>
            <span className={`badge ${dbHot ? 'badge-danger' : 'badge-ok'}`}>
              {dbHot ? <AlertTriangle size={12} aria-hidden="true" /> : <CheckCircle2 size={12} aria-hidden="true" />}
              {dbHot ? '故障演练中' : '运行正常'}
            </span>
          </div>
          <p style={{ margin: 0, fontSize: 13, color: '#cbd5e1' }}>
            向模拟业务库灌入 5 条长耗时慢 SQL，瞬间占满全部连接，模拟线上数据库连接耗尽、请求大面积超时。
          </p>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: `${dbPct}%`, background: dbHot ? '#f43f5e' : '#10b981' }} />
          </div>
          <div className="ticket-row ticket-sub">
            <span>
              连接池占用：<strong className="mono">{simStatus.dbPool.activeConnections}/{simStatus.dbPool.maxPoolSize}</strong>
            </span>
            <span>
              活跃慢 SQL：<strong className="mono">{simStatus.activeSlowSqlCount} 条</strong>
            </span>
          </div>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginTop: 2 }}>
            <button type="button" className="btn btn-danger btn-sm" disabled={busyAction !== null} onClick={() => onTriggerFault('DB')}>
              制造慢 SQL 故障
            </button>
            <button type="button" className="btn btn-sm" disabled={busyAction !== null} onClick={() => onRecoverFault('DB')}>
              恢复正常
            </button>
            <button type="button" className="btn btn-cyan btn-sm" disabled={busyAction !== null} onClick={() => onJumpToInvestigate('DB')}>
              <Play size={12} aria-hidden="true" /> 让 AI 排查 DB
            </button>
          </div>
        </article>

        {/* APP */}
        <article className={`card ${appHot ? 'card-hot' : ''}`} style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="timeline-head">
            <h3 className="panel-title">
              <Cpu size={16} color="#f59e0b" aria-hidden="true" /> 2. 应用接口报错 + 线程池塞满 (APP)
            </h3>
            <span className={`badge ${appHot ? 'badge-warn' : 'badge-ok'}`}>
              {appHot ? <AlertTriangle size={12} aria-hidden="true" /> : <CheckCircle2 size={12} aria-hidden="true" />}
              {appHot ? '故障演练中' : '运行正常'}
            </span>
          </div>
          <p style={{ margin: 0, fontSize: 13, color: '#cbd5e1' }}>
            开启订单接口空指针缺陷（NPE），同时把独立业务线程池队列塞满 20/20 触发拒绝策略，模拟服务 500 报错飙升。
          </p>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: `${appPct}%`, background: appHot ? '#f59e0b' : '#10b981' }} />
          </div>
          <div className="ticket-row ticket-sub">
            <span>
              线程池队列：<strong className="mono">{simStatus.appThreadPool.queueSize}/{simStatus.appThreadPool.queueCapacity}</strong>
            </span>
            <span>
              累计拒绝任务：<strong className="mono">{simStatus.appThreadPool.rejectedCount} 次</strong>
            </span>
          </div>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginTop: 2 }}>
            <button type="button" className="btn btn-amber btn-sm" disabled={busyAction !== null} onClick={() => onTriggerFault('APP')}>
              制造 APP 报错故障
            </button>
            <button type="button" className="btn btn-sm" disabled={busyAction !== null} onClick={() => onRecoverFault('APP')}>
              恢复正常
            </button>
            <button type="button" className="btn btn-cyan btn-sm" disabled={busyAction !== null} onClick={() => onJumpToInvestigate('APP')}>
              <Play size={12} aria-hidden="true" /> 让 AI 排查 APP
            </button>
          </div>
        </article>

        {/* REDIS */}
        <article className={`card ${redisHot ? 'card-hot' : ''}`} style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="timeline-head">
            <h3 className="panel-title">
              <HardDrive size={16} color="#a78bfa" aria-hidden="true" /> 3. Redis 大 Key 阻塞慢查询 (REDIS)
            </h3>
            <span className={`badge ${redisHot ? 'badge-danger' : 'badge-ok'}`}>
              {redisHot ? <AlertTriangle size={12} aria-hidden="true" /> : <CheckCircle2 size={12} aria-hidden="true" />}
              {redisHot ? `大 Key ${Math.max(1, redisBigKeyCount)} 个` : '运行正常'}
            </span>
          </div>
          <p style={{ margin: 0, fontSize: 13, color: '#cbd5e1' }}>
            在隔离前缀 <code className="mono">sim:biz:bigkey:*</code> 下写入多个 512KB 大 Key 与慢日志，测试缓存扫描与安全异步清理白名单。
          </p>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: `${redisPct}%`, background: redisHot ? '#a78bfa' : '#10b981' }} />
          </div>
          <div className="ticket-row ticket-sub">
            <span>
              当前扫描到大 Key：<strong className="mono">{redisBigKeyCount} 个</strong>
            </span>
            <span>安全边界：仅允许清理 sim:biz:*</span>
          </div>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginTop: 2 }}>
            <button type="button" className="btn btn-danger btn-sm" disabled={busyAction !== null} onClick={() => onTriggerFault('REDIS')}>
              制造 Redis 大 Key
            </button>
            <button type="button" className="btn btn-sm" disabled={busyAction !== null} onClick={() => onRecoverFault('REDIS')}>
              恢复正常
            </button>
            <button type="button" className="btn btn-cyan btn-sm" disabled={busyAction !== null} onClick={() => onJumpToInvestigate('REDIS')}>
              <Play size={12} aria-hidden="true" /> 让 AI 排查 Redis
            </button>
          </div>
        </article>

        {/* MQ */}
        <article className={`card ${mqHot ? 'card-hot' : ''}`} style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div className="timeline-head">
            <h3 className="panel-title">
              <MailWarning size={16} color="#3b82f6" aria-hidden="true" /> 4. RocketMQ 消费暂停与消息积压 (MQ)
            </h3>
            <span className={`badge ${mqHot ? 'badge-danger' : 'badge-ok'}`}>
              {mqHot ? <AlertTriangle size={12} aria-hidden="true" /> : <CheckCircle2 size={12} aria-hidden="true" />}
              {mqHot ? `积压 ${mqLag} 条` : '运行正常'}
            </span>
          </div>
          <p style={{ margin: 0, fontSize: 13, color: '#cbd5e1' }}>
            暂停模拟业务消费组 <code className="mono">SIM_ORDER_CONSUMER_GROUP</code> 并注入 5000 条积压消息与死信样本，不影响平台自身工单队列。
          </p>
          <div className="meter-track">
            <div className="meter-fill" style={{ width: `${mqPct}%`, background: mqHot ? '#3b82f6' : '#10b981' }} />
          </div>
          <div className="ticket-row ticket-sub">
            <span>
              当前消息积压：<strong className="mono">{mqLag} 条</strong>
            </span>
            <span>
              死信样本：<strong className="mono">{mqDlq} 条</strong>
            </span>
          </div>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginTop: 2 }}>
            <button type="button" className="btn btn-danger btn-sm" disabled={busyAction !== null} onClick={() => onTriggerFault('MQ')}>
              制造 MQ 积压故障
            </button>
            <button type="button" className="btn btn-sm" disabled={busyAction !== null} onClick={() => onRecoverFault('MQ')}>
              恢复正常
            </button>
            <button type="button" className="btn btn-cyan btn-sm" disabled={busyAction !== null} onClick={() => onJumpToInvestigate('MQ')}>
              <Play size={12} aria-hidden="true" /> 让 AI 排查 MQ
            </button>
          </div>
        </article>
      </section>

      <details className="disclosure">
        <summary>查看技术原理：为什么靶场打满时，OpsPilot 自身不会跟着崩溃？（三面物理隔离参数）</summary>
        <div className="disclosure-body">
          <div className="grid-3">
            <div className="stat-tile">
              <span className="stat-label">控制面（平台工单主库）</span>
              <div className="mono" style={{ fontSize: 12, color: '#6ee7b7', marginTop: 4 }}>
                opspilot-control-pool (max=15) · 靶场打满时读写 RT 稳守 &lt; 20ms
              </div>
            </div>
            <div className="stat-tile">
              <span className="stat-label">探针面（AI 只读采集专用）</span>
              <div className="mono" style={{ fontSize: 12, color: '#67e8f9', marginTop: 4 }}>
                opspilot-probe-pool (readOnly=true, max=3) · 六边形 SPI 解耦
              </div>
            </div>
            <div className="stat-tile">
              <span className="stat-label">数据面（故障靶场沙箱）</span>
              <div className="mono" style={{ fontSize: 12, color: '#fda4af', marginTop: 4 }}>
                sim-target-pool (max=5) + sim-biz- 线程池 + sim:biz:* / SIM_* 隔离前缀
              </div>
            </div>
          </div>
        </div>
      </details>
    </div>
  );
}
