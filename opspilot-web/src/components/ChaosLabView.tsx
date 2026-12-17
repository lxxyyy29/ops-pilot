import { ArrowRight, RotateCcw } from 'lucide-react';
import type { FaultDomain, SimFaultDomain, SimulatorStatus } from '../types/opspilot';
import { AnimatedNumber } from './AnimatedNumber';
import { PageHeader } from './PageHeader';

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

  const modules = [
    {
      index: '01',
      domain: 'DB' as SimFaultDomain,
      title: '数据库连接被占满',
      subtitle: 'DB 慢 SQL / HikariCP',
      desc: '向模拟业务库灌入 5 条长耗时慢 SQL，瞬间占满全部连接，模拟线上数据库连接耗尽与请求超时。',
      hot: dbHot,
      statusText: dbHot ? '故障注入中' : '运行正常',
      readoutValue: simStatus.dbPool.activeConnections,
      readoutMax: simStatus.dbPool.maxPoolSize,
      unitLabel: '连接池占用',
      pct: dbPct,
      metaLeft: `活跃慢 SQL ${simStatus.activeSlowSqlCount} 条`,
      metaRight: `等待线程 ${simStatus.dbPool.threadsAwaitingConnection}`,
      triggerLabel: '制造慢 SQL 故障',
      investigateLabel: '让 AI 排查 DB',
    },
    {
      index: '02',
      domain: 'APP' as SimFaultDomain,
      title: '网站接口报错 + 请求堵车',
      subtitle: 'APP 空指针 NPE / 线程池饱和',
      desc: '模拟订单接口代码报错，同时把后台处理队列塞满（20/20），验证业务请求大面积拒绝时的定位能力。',
      hot: appHot,
      statusText: appHot ? '故障注入中' : '运行正常',
      readoutValue: simStatus.appThreadPool.queueSize,
      readoutMax: simStatus.appThreadPool.queueCapacity,
      unitLabel: '线程池队列',
      pct: appPct,
      metaLeft: `累计拒绝 ${simStatus.appThreadPool.rejectedCount} 次`,
      metaRight: `活跃线程 ${simStatus.appThreadPool.activeCount}/${simStatus.appThreadPool.maxPoolSize}`,
      triggerLabel: '制造 APP 报错故障',
      investigateLabel: '让 AI 排查 APP',
    },
    {
      index: '03',
      domain: 'REDIS' as SimFaultDomain,
      title: '缓存写入超大数据导致变慢',
      subtitle: 'Redis 大 Key / 慢查询',
      desc: '向隔离测试缓存写入多个 512KB 超大 Key 拖慢响应，验证自动扫描定位与白名单安全清理。',
      hot: redisHot,
      statusText: redisHot ? `故障注入中 · ${Math.max(1, redisBigKeyCount)} 个` : '运行正常',
      readoutValue: redisBigKeyCount,
      readoutMax: undefined as number | undefined,
      unitLabel: '大 Key',
      pct: redisPct,
      metaLeft: `扫描命中 ${redisBigKeyCount} 个`,
      metaRight: '安全边界 sim:biz:*',
      triggerLabel: '制造 Redis 大 Key',
      investigateLabel: '让 AI 排查 Redis',
    },
    {
      index: '04',
      domain: 'MQ' as SimFaultDomain,
      title: '消息队列暂停导致大量积压',
      subtitle: 'RocketMQ 消费积压 / 死信 DLQ',
      desc: '暂停模拟订单消费组并灌入 5000 条消息，模拟下游通知阻塞、消息积压与死信激增。',
      hot: mqHot,
      statusText: mqHot ? '故障注入中' : '运行正常',
      readoutValue: mqLag,
      readoutMax: undefined as number | undefined,
      unitLabel: '积压条数',
      pct: mqPct,
      metaLeft: `死信样本 ${mqDlq} 条`,
      metaRight: mqPaused ? '消费组已暂停' : '消费组正常',
      triggerLabel: '制造 MQ 积压故障',
      investigateLabel: '让 AI 排查 MQ',
    },
  ];

  return (
    <div className="flex flex-col gap-4">
      <PageHeader
        eyebrow="02 / CHAOS SANDBOX"
        title="故障模拟实验室"
        lead="四域物理隔离靶场：放心制造 DB / APP / Redis / MQ 故障，绝不影响平台控制面与真实业务。"
        action={
          <button
            type="button"
            className="ops-btn-ghost"
            disabled={busyAction !== null && busyAction !== 'RECOVER'}
            onClick={() => onRecoverFault('ALL')}
          >
            <RotateCcw size={14} aria-hidden="true" />
            <span>{busyAction === 'RECOVER' ? '恢复中...' : '一键全部恢复正常'}</span>
          </button>
        }
      />

      {/* 四域故障仪表面板 2x2 栅格 */}
      <section className="ops-stagger grid grid-cols-1 lg:grid-cols-2 gap-4" aria-label="四域故障靶场">
        {modules.map((mod) => (
          <article key={mod.domain} className={`ops-chaos-card ${mod.hot ? 'hot' : ''}`}>
            <div className="flex items-start justify-between gap-4">
              <div className="flex items-start gap-3.5 min-w-0">
                <span className="ops-outline-num" aria-hidden="true">
                  {mod.index}
                </span>
                <div className="flex flex-col gap-1.5 min-w-0">
                  <div className="flex items-center gap-2 flex-wrap">
                    <h2 className="m-0 ops-display text-[16px] font-semibold text-ink-1 leading-snug">
                      {mod.title}
                    </h2>
                  </div>
                  <div className="flex items-center gap-2 flex-wrap">
                    <span className={`ops-badge ${mod.hot ? 'ops-badge-danger' : 'ops-badge-ok'}`}>
                      <span
                        className={`ops-dot ${
                          mod.hot ? 'ops-dot-flame ops-dot-pulse-flame' : 'ops-dot-mint'
                        } !w-1.5 !h-1.5`}
                        aria-hidden="true"
                      />
                      <span>{mod.statusText}</span>
                    </span>
                    <span className="ops-mono text-[11px] text-ink-4">{mod.subtitle}</span>
                  </div>
                </div>
              </div>

              <div className="text-right shrink-0">
                <div className={`ops-chaos-readout ${mod.hot ? 'text-flame' : 'text-ink-1'}`}>
                  <AnimatedNumber value={mod.readoutValue} />
                  {mod.readoutMax !== undefined && <>/{mod.readoutMax}</>}
                </div>
                <div className="ops-mono text-[11px] text-ink-3 mt-1">{mod.unitLabel}</div>
              </div>
            </div>

            <p className="m-0 text-[13px] text-ink-3 leading-relaxed">{mod.desc}</p>

            <div className="flex flex-col gap-2">
              <div className="ops-gauge-track">
                <div
                  className={`ops-gauge-fill ${mod.hot ? 'is-hot' : ''}`}
                  style={{
                    inlineSize: `${mod.pct}%`,
                    backgroundColor: mod.hot ? 'var(--accent-flame)' : 'var(--accent-volt)',
                  }}
                />
              </div>
              <div className="flex items-center justify-between gap-2 ops-mono text-[11px] text-ink-3">
                <span>{mod.metaLeft}</span>
                <span>{mod.metaRight}</span>
              </div>
            </div>

            <div className="flex items-center justify-between gap-2 pt-3 mt-auto border-t border-line-1 flex-wrap">
              <div className="flex items-center gap-2">
                <button
                  type="button"
                  className="ops-btn-flame !min-h-[32px]"
                  disabled={busyAction !== null && busyAction !== mod.domain}
                  onClick={() => onTriggerFault(mod.domain)}
                >
                  {busyAction === mod.domain ? '注入中...' : mod.triggerLabel}
                </button>
                <button
                  type="button"
                  className="ops-btn-text !min-h-[32px]"
                  disabled={busyAction !== null}
                  onClick={() => onRecoverFault(mod.domain)}
                >
                  恢复正常
                </button>
              </div>

              <button
                type="button"
                className="ops-btn-volt-link !min-h-[32px]"
                disabled={busyAction !== null}
                onClick={() => onJumpToInvestigate(mod.domain)}
              >
                <span>{mod.investigateLabel}</span>
                <ArrowRight size={14} className="ops-arrow-shift" aria-hidden="true" />
              </button>
            </div>
          </article>
        ))}
      </section>

      {/* 渐进披露：三面物理隔离参数 */}
      <details className="ops-disclosure">
        <summary>查看技术原理：为什么靶场打满时，OpsPilot 自身不会跟着崩溃？（三面物理隔离参数）</summary>
        <div className="ops-disclosure-body">
          <div className="grid grid-cols-1 md:grid-cols-3 divide-y md:divide-y-0 md:divide-x divide-line-1">
            <div className="py-2 md:py-0 md:pr-4 flex flex-col gap-1">
              <span className="ops-eyebrow text-ink-3">CONTROL PLANE · 控制面</span>
              <span className="ops-mono text-xs text-mint">
                opspilot-control-pool (max=15) · 靶场打满时读写 RT 稳守 &lt; 20ms
              </span>
            </div>
            <div className="py-2 md:py-0 md:px-4 flex flex-col gap-1">
              <span className="ops-eyebrow text-ink-3">PROBE PLANE · 探针面</span>
              <span className="ops-mono text-xs text-volt">
                opspilot-probe-pool (readOnly=true, max=3) · 六边形 SPI 解耦
              </span>
            </div>
            <div className="py-2 md:py-0 md:pl-4 flex flex-col gap-1">
              <span className="ops-eyebrow text-ink-3">DATA PLANE · 数据面</span>
              <span className="ops-mono text-xs text-flame">
                sim-target-pool (max=5) + sim-biz- 线程池 + sim:biz:* / SIM_* 隔离前缀
              </span>
            </div>
          </div>
        </div>
      </details>
    </div>
  );
}
