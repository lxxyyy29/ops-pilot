import { Table } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  AlertOctagon,
  RefreshCw,
  RotateCcw,
  Shield,
  ShieldCheck,
  ShieldOff,
  Zap,
} from 'lucide-react';
import { useMemo, type CSSProperties } from 'react';
import type { CacheStats, GovernanceStatus } from '../types/opspilot';
import { AnimatedNumber } from './AnimatedNumber';
import { PageHeader } from './PageHeader';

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

interface RedisTtlRule {
  keyPattern: string;
  plane: string;
  ttl: string;
  eviction: string;
  codeLocation: string;
}

const REDIS_TTL_RULES: RedisTtlRule[] = [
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

const REDIS_TTL_COLUMNS: ColumnsType<RedisTtlRule> = [
  {
    title: 'Redis Key 模式',
    dataIndex: 'keyPattern',
    key: 'keyPattern',
    width: 240,
    render: (val: string) => <span className="ops-mono text-xs text-volt font-medium">{val}</span>,
  },
  {
    title: '用途',
    dataIndex: 'plane',
    key: 'plane',
    width: 140,
    render: (val: string) => <span className="text-xs text-ink-1">{val}</span>,
  },
  {
    title: 'TTL 策略',
    dataIndex: 'ttl',
    key: 'ttl',
    width: 150,
    render: (val: string) => <span className="ops-mono text-xs text-ink-2">{val}</span>,
  },
  {
    title: '淘汰与一致性约束',
    dataIndex: 'eviction',
    key: 'eviction',
    render: (val: string) => <span className="text-xs text-ink-2">{val}</span>,
  },
  {
    title: '对应 Java 类',
    dataIndex: 'codeLocation',
    key: 'codeLocation',
    width: 190,
    render: (val: string) => <span className="ops-mono text-xs text-ink-3">{val}</span>,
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
  const failureRatePct = Math.round((cb.windowFailureRate || 0) * 1000) / 10;

  // Circuit breaker ring gauge math (radius = 26 -> circumference ~ 163.36)
  const ringRadius = 26;
  const circumference = 2 * Math.PI * ringRadius;
  const ringRatio =
    cb.state === 'OPEN'
      ? Math.max(0.25, Math.min(1, cb.windowFailureRate || 0.7))
      : cb.state === 'HALF_OPEN'
        ? 0.55
        : Math.max(0.18, 1 - (cb.windowFailureRate || 0));
  const ringOffset = circumference * (1 - ringRatio);
  const ringStroke =
    cb.state === 'OPEN'
      ? 'var(--accent-flame)'
      : cb.state === 'HALF_OPEN'
        ? 'var(--accent-amber)'
        : 'var(--accent-volt)';

  // Priority lanes proportional fill
  const maxLane = Math.max(1, rl.p0Granted, rl.p1Granted, rl.p2Granted);
  const lanes = [
    {
      label: 'P0',
      desc: '紧急 100%',
      count: rl.p0Granted,
      pct: Math.round((rl.p0Granted / maxLane) * 100),
      tagCls: 'text-flame',
      fillColor: 'var(--accent-flame)',
    },
    {
      label: 'P1',
      desc: '重要 70%',
      count: rl.p1Granted,
      pct: Math.round((rl.p1Granted / maxLane) * 100),
      tagCls: 'text-amber',
      fillColor: 'var(--accent-amber)',
    },
    {
      label: 'P2',
      desc: '普通 40%',
      count: rl.p2Granted,
      pct: Math.round((rl.p2Granted / maxLane) * 100),
      tagCls: 'text-ink-3',
      fillColor: 'var(--text-muted)',
    },
  ];

  // Deterministic 10x6 Bloom filter bit array reflecting actual bloomBlockedCount & cacheHitCount
  const bloomDots = useMemo(() => {
    const totalBits = 60;
    const totalActivity = cacheStats.bloomBlockedCount + cacheStats.cacheHitCount;
    if (totalActivity <= 0) {
      return Array.from({ length: totalBits }, () => false);
    }
    const hitCount = Math.min(48, Math.max(4, Math.round(Math.log2(totalActivity + 1) * 4.5)));
    const active = new Set<number>();
    const seed = cacheStats.bloomBlockedCount * 13 + cacheStats.cacheHitCount * 7;
    for (let i = 0; i < hitCount; i++) {
      const idx = (seed + i * 17 + i * i * 3) % totalBits;
      active.add(idx);
    }
    return Array.from({ length: totalBits }, (_, idx) => active.has(idx));
  }, [cacheStats.bloomBlockedCount, cacheStats.cacheHitCount]);

  return (
    <div className="flex flex-col gap-4">
      <PageHeader
        eyebrow="03 / SYSTEM GUARDRAIL"
        title="系统安全防护"
        lead="三大高可用护栏：AI 超时自动熔断降级、高并发分级老化防饥饿限流、布隆过滤器防刷库穿透。"
      />

      {/* SYSTEM GUARDRAIL 状态横幅 */}
      <section className="ops-guard-banner" aria-label="系统自我保护机制概览">
        <div className="flex items-center gap-3 min-w-0">
          <div className="w-9 h-9 rounded-[10px] border border-line-2 bg-surface-2 grid place-items-center text-volt shrink-0">
            <Shield size={17} aria-hidden="true" />
          </div>
          <div className="flex flex-col gap-0.5 min-w-0">
            <span className="ops-eyebrow text-volt">SYSTEM GUARDRAIL</span>
            <h2 className="m-0 text-[14.5px] font-semibold text-ink-1 leading-snug">
              系统自我保护机制 · 防雪崩 / 防饿死 / 防刷库
            </h2>
          </div>
        </div>

        <button
          type="button"
          className="ops-btn-ghost"
          disabled={govBusy}
          onClick={onRefreshGovernance}
        >
          <RefreshCw size={13} className={govBusy ? 'motion-safe:animate-spin' : ''} aria-hidden="true" />
          <span>{govBusy ? '同步中...' : '刷新最新数据'}</span>
        </button>
      </section>

      {/* GUARD 01 · 大模型三态熔断 */}
      <article className={`ops-guard-card ${cb.state !== 'CLOSED' ? 'hot' : ''}`}>
        <div className="flex items-start justify-between gap-3 flex-wrap">
          <div className="flex flex-col gap-1 min-w-0">
            <span className="ops-eyebrow">GUARD 01 · TTFT CIRCUIT BREAKER</span>
            <h3 className="m-0 ops-display text-[16px] font-semibold text-ink-1">
              防卡死：AI 故障时自动切到备用规则引擎
            </h3>
            <p className="m-0 text-[13px] text-ink-3 leading-relaxed">
              外部大模型连续 3 次首包超时（TTFT &gt; {cb.ttftTimeoutMs}ms）或异常时自动跳闸熔断，立即切换本地确定性规则引擎出报告。
            </p>
          </div>
          <span
            className={`ops-badge shrink-0 ${
              cb.state === 'OPEN'
                ? 'ops-badge-danger'
                : cb.state === 'HALF_OPEN'
                  ? 'ops-badge-warn'
                  : 'ops-badge-ok'
            }`}
          >
            {cb.state === 'OPEN' ? (
              <ShieldOff size={12} aria-hidden="true" />
            ) : (
              <ShieldCheck size={12} aria-hidden="true" />
            )}
            <span>
              {cb.state === 'OPEN'
                ? '已保护 · 备用规则运行中 (OPEN)'
                : cb.state === 'HALF_OPEN'
                  ? '正在尝试恢复 AI (HALF_OPEN)'
                  : 'AI 正常连接 (CLOSED)'}
            </span>
          </span>
        </div>

        <div className="flex flex-col sm:flex-row sm:items-center gap-6 py-2">
          {/* 64px SVG 环形状态表 */}
          <svg
            width="64"
            height="64"
            viewBox="0 0 64 64"
            role="img"
            aria-label={`熔断器状态 ${cb.state}`}
            className="shrink-0"
          >
            <circle
              cx="32"
              cy="32"
              r={ringRadius}
              fill="none"
              stroke="rgba(255,255,255,0.08)"
              strokeWidth="4"
            />
            {/* 旋转刻度环：让仪表在正常状态下也有「在巡检」的活体感 */}
            <g className="ops-ring-ticks">
              <circle
                cx="32"
                cy="32"
                r="30.4"
                fill="none"
                stroke="rgba(255,255,255,0.20)"
                strokeWidth="1.2"
                strokeDasharray="1.4 5.2"
              />
            </g>
            <circle
              cx="32"
              cy="32"
              r={ringRadius}
              fill="none"
              stroke={ringStroke}
              strokeWidth="4"
              strokeLinecap="round"
              strokeDasharray={circumference}
              strokeDashoffset={ringOffset}
              transform="rotate(-90 32 32)"
              className={`ops-ring-progress ${
                cb.state === 'OPEN' ? 'is-open' : cb.state === 'HALF_OPEN' ? 'is-half' : 'is-closed'
              }`}
              style={{ transition: 'stroke-dashoffset 420ms var(--ease-out), stroke 240ms var(--ease-out)' }}
            />
            <text
              x="32"
              y="35"
              textAnchor="middle"
              fill={cb.state === 'OPEN' ? '#FF5B33' : cb.state === 'HALF_OPEN' ? '#FFB224' : '#F4F2EC'}
              fontFamily="var(--font-mono)"
              fontSize="9.5"
              fontWeight="600"
            >
              {cb.state === 'HALF_OPEN' ? 'HALF' : cb.state}
            </text>
          </svg>

          {/* 3 格竖线分隔统计 */}
          <div className="ops-stat-rail">
            <div className="ops-stat-cell">
              <span
                className={`ops-display text-[28px] font-semibold ops-tabular leading-none ${
                  failureRatePct >= 50 ? 'text-flame' : 'text-mint'
                }`}
              >
                <AnimatedNumber value={failureRatePct} />%
              </span>
              <span className="text-[11px] text-ink-3">近期失败率（≥50% 跳闸）</span>
            </div>
            <div className="ops-stat-cell">
              <span className="ops-display text-[28px] font-semibold ops-tabular leading-none text-ink-1">
                <AnimatedNumber value={cb.consecutiveFailures} />
                <span className="ops-mono text-xs font-normal text-ink-3 ml-1.5">
                  / {cb.windowSamples} 样本
                </span>
              </span>
              <span className="text-[11px] text-ink-3">连续失败次数（达 3 次跳闸）</span>
            </div>
            <div className="ops-stat-cell">
              <span className="ops-display text-[28px] font-semibold ops-tabular leading-none text-amber">
                <AnimatedNumber value={cb.totalTrips} />
                <span className="ops-mono text-xs font-normal text-ink-3 ml-1">次</span>
              </span>
              <span className="text-[11px] text-ink-3">累计触发熔断次数</span>
            </div>
          </div>
        </div>

        {cb.lastTripReason && (
          <div className="rounded-[10px] bg-[rgba(255,91,51,0.10)] border border-[rgba(255,91,51,0.32)] px-3.5 py-2 text-xs text-flame">
            最近跳闸原因：{cb.lastTripReason}（此时去「智能排障台」发起排障，会自动走本地规则兜底）
          </div>
        )}

        <div className="flex items-center gap-2 pt-3 border-t border-line-1 flex-wrap">
          {mode === 'demo' && (
            <button
              type="button"
              className="ops-btn-flame !min-h-[32px]"
              disabled={govBusy}
              onClick={onSimulateCircuitTrip}
            >
              <AlertOctagon size={13} aria-hidden="true" />
              <span>模拟 AI 接口卡死（测试切备用）</span>
            </button>
          )}
          <button
            type="button"
            className="ops-btn-ghost !min-h-[32px]"
            disabled={govBusy}
            onClick={onResetCircuit}
          >
            <RotateCcw size={13} aria-hidden="true" />
            <span>恢复正常连接</span>
          </button>
        </div>
      </article>

      {/* GUARD 02 & GUARD 03 两列仪表卡 */}
      <div className="ops-stagger grid grid-cols-1 lg:grid-cols-2 gap-4">
        {/* GUARD 02 · 分级限流车道 */}
        <article className="ops-guard-card">
          <div className="flex items-start justify-between gap-3 flex-wrap">
            <div className="flex flex-col gap-1 min-w-0">
              <span className="ops-eyebrow">GUARD 02 · PRIORITY AGING LIMITER</span>
              <h3 className="m-0 ops-display text-[16px] font-semibold text-ink-1">
                防拥堵：紧急故障优先通道
              </h3>
            </div>
            <span className="ops-mono text-xs text-volt ops-tabular shrink-0">
              繁忙度 <AnimatedNumber value={rl.activePermits} /> / {rl.maxCapacity}
            </span>
          </div>

          <p className="m-0 text-[13px] text-ink-3 leading-relaxed">
            并发突增时优先放行高危故障（P0 100% / P1 70% / P2 40% 水位预留），低优先级等待超时会自动老化提权，避免饿死。
          </p>

          {/* P0 / P1 / P2 三条车道 */}
          <div className="flex flex-col gap-3.5 py-1">
            {lanes.map((lane) => (
              <div key={lane.label} className="flex items-center gap-3">
                <span className={`ops-mono text-xs font-semibold w-8 shrink-0 ${lane.tagCls}`}>
                  {lane.label}
                </span>
                <div className="ops-lane-track">
                  <div
                    className={`ops-lane-fill ${lane.count > 0 ? 'is-flow' : ''}`}
                    style={{
                      inlineSize: `${Math.max(4, lane.pct)}%`,
                      backgroundColor: lane.fillColor,
                    }}
                  />
                </div>
                <span className="ops-mono text-[16px] font-semibold text-ink-1 ops-tabular w-12 text-right shrink-0">
                  <AnimatedNumber value={lane.count} />
                </span>
              </div>
            ))}
          </div>

          <div className="pt-3 mt-auto border-t border-line-1 ops-mono text-[11.5px] text-ink-3 flex items-center justify-between gap-2 flex-wrap">
            <span>
              已自动老化提权{' '}
              <strong className="text-mint font-semibold">
                <AnimatedNumber value={rl.agedPromotedCount} />
              </strong>{' '}
              次
            </span>
            <span>
              排队 <AnimatedNumber value={rl.queuedRequests} /> · 超时拒绝{' '}
              <AnimatedNumber value={rl.rejectedCount} />
            </span>
          </div>
        </article>

        {/* GUARD 03 · 布隆过滤器点阵 */}
        <article className="ops-guard-card">
          <div className="flex items-start justify-between gap-3 flex-wrap">
            <div className="flex flex-col gap-1 min-w-0">
              <span className="ops-eyebrow">GUARD 03 · BLOOM SHIELD</span>
              <h3 className="m-0 ops-display text-[16px] font-semibold text-ink-1">
                防刷库：拦截假单号穿透扫描
              </h3>
            </div>
            {/* 本页唯一青柠实心主按钮 */}
            <button
              type="button"
              className="ops-btn-volt !min-h-[34px] shrink-0"
              disabled={scanning}
              onClick={onRunBloomScan}
            >
              <Zap size={13} aria-hidden="true" />
              <span>{scanning ? '模拟攻击中...' : '模拟 20 次假单号扫描'}</span>
            </button>
          </div>

          <p className="m-0 text-[13px] text-ink-3 leading-relaxed">
            模拟随机伪造 20 个不存在的工单编号并发查询，验证内存层 Redisson 布隆过滤器直接拦截，0 穿透直达 MySQL。
          </p>

          <div className="flex items-center gap-5 flex-wrap py-1">
            {/* 10x6 布隆位点阵 */}
            <div
              className={`ops-bloom-grid ${scanning ? 'is-scanning' : ''}`}
              role="img"
              aria-label={`布隆过滤器位点阵：已拦截 ${cacheStats.bloomBlockedCount} 次无效查询`}
            >
              {bloomDots.map((hit, idx) => (
                <span
                  key={idx}
                  className={`ops-bloom-dot ${hit ? 'hit' : ''}`}
                  style={{ '--i': idx } as CSSProperties}
                />
              ))}
            </div>

            <div className="flex-1 min-w-[160px] flex flex-col gap-3">
              <div className="flex flex-col gap-0.5">
                <span className="ops-display text-[28px] font-semibold ops-tabular leading-none text-volt">
                  <AnimatedNumber value={cacheStats.bloomBlockedCount} />
                  <span className="ops-mono text-xs font-normal text-ink-3 ml-1.5">次</span>
                </span>
                <span className="text-[11px] text-ink-3">已在内存外层直接拦截</span>
              </div>
              <div className="pt-2.5 border-t border-line-1 flex flex-col gap-0.5">
                <span className="ops-display text-[22px] font-semibold ops-tabular leading-none text-mint">
                  <AnimatedNumber value={cacheStats.cacheHitCount} />
                  <span className="ops-mono text-xs font-normal text-ink-3 ml-1.5">
                    / {cacheStats.dbFallbackCount} 查库
                  </span>
                </span>
                <span className="text-[11px] text-ink-3">正常缓存命中 / 实际回源查库</span>
              </div>
            </div>
          </div>

          {lastScanSummary && (
            <div className="rounded-[10px] bg-[rgba(89,227,161,0.10)] border border-[rgba(89,227,161,0.28)] px-3.5 py-2 text-xs text-mint">
              {lastScanSummary}
            </div>
          )}
        </article>
      </div>

      {/* 底层架构规范折叠区 */}
      <details className="ops-disclosure">
        <summary>查看底层架构规范（Redis Key 过期治理表 &amp; RocketMQ 事务租约细节）</summary>
        <div className="ops-disclosure-body flex flex-col gap-3">
          <div
            tabIndex={0}
            role="region"
            aria-label="Redis 键 TTL 治理规范表"
            className="ops-table-wrap scroller"
          >
            <Table<RedisTtlRule>
              className="ops-antd-table"
              rowKey="keyPattern"
              size="small"
              pagination={false}
              columns={REDIS_TTL_COLUMNS}
              dataSource={REDIS_TTL_RULES}
              scroll={{ x: 760 }}
            />
          </div>

          <pre className="ops-code-block">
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
