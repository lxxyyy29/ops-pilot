import { useEffect, useRef, useState, type CSSProperties } from 'react';
import type { OpsTicket } from '../types/opspilot';
import { AnimatedNumber } from './AnimatedNumber';
import { DashboardEmptyState, TicketListSkeleton } from './UiStates';

interface TicketQueuePanelProps {
  tickets: OpsTicket[];
  totalCount?: number;
  selectedTicketId: number | null;
  mode?: 'live' | 'demo';
  liveScope?: 'projects' | 'real';
  loading?: boolean;
  hasActiveFilter?: boolean;
  onSelectTicket: (id: number) => void;
  onResetFilters?: () => void;
  onSimulateFault?: () => void;
  onGoProjects?: () => void;
}

export const DOMAIN_NAMES: Record<string, string> = {
  ALL: '全部类型',
  DB: '数据库',
  APP: '网站 / 接口',
  REDIS: '缓存',
  MQ: '消息队列',
  UNKNOWN: '多项并发故障',
};

const DOMAIN_SHORT: Record<string, string> = {
  DB: 'DB',
  APP: 'APP',
  REDIS: 'REDIS',
  MQ: 'MQ',
  UNKNOWN: 'MULTI',
};

export function formatStatusLabel(status: string): { text: string; badgeClass: string } {
  switch (status) {
    case 'PENDING':
      return { text: '已收到故障', badgeClass: 'ops-badge-volt' };
    case 'INVESTIGATING':
      return { text: 'AI 排查中', badgeClass: 'ops-badge-volt' };
    case 'PENDING_APPROVAL':
      return { text: '等你确认', badgeClass: 'ops-badge-warn' };
    case 'EXECUTING':
      return { text: '正在修复', badgeClass: 'ops-badge-volt' };
    case 'VERIFYING':
      return { text: '正在复查', badgeClass: 'ops-badge-volt' };
    case 'RESOLVED':
      return { text: '已解决', badgeClass: 'ops-badge-ok' };
    case 'DEGRADED_DONE':
      return { text: '规则兜底完成', badgeClass: 'ops-badge-ok' };
    case 'REJECTED':
      return { text: '已取消修复', badgeClass: 'ops-badge-danger' };
    case 'TIMEOUT_CLOSED':
      return { text: '超时已关闭', badgeClass: 'ops-badge-neutral' };
    case 'FAILED':
    case 'EXEC_FAILED':
    case 'MANUAL_REQUIRED':
      return { text: '需人工处理', badgeClass: 'ops-badge-danger' };
    default:
      return { text: status, badgeClass: 'ops-badge-neutral' };
  }
}

export function getStatusVisual(status: string): {
  dotClass: string;
  glowClass: string;
  textClass: string;
} {
  switch (status) {
    case 'PENDING':
    case 'INVESTIGATING':
    case 'EXECUTING':
    case 'VERIFYING':
      return { dotClass: 'ops-dot-volt', glowClass: 'ops-dot-glow-volt', textClass: 'text-volt' };
    case 'PENDING_APPROVAL':
      return { dotClass: 'ops-dot-amber', glowClass: 'ops-dot-glow-amber', textClass: 'text-amber' };
    case 'RESOLVED':
    case 'DEGRADED_DONE':
      return { dotClass: 'ops-dot-mint', glowClass: 'ops-dot-glow-mint', textClass: 'text-mint' };
    case 'REJECTED':
    case 'FAILED':
    case 'EXEC_FAILED':
    case 'MANUAL_REQUIRED':
      return { dotClass: 'ops-dot-flame', glowClass: 'ops-dot-glow-flame', textClass: 'text-flame' };
    default:
      return { dotClass: 'ops-dot-muted', glowClass: '', textClass: 'text-ink-3' };
  }
}

export function TicketQueuePanel({
  tickets,
  totalCount,
  selectedTicketId,
  mode = 'demo',
  liveScope = 'projects',
  loading = false,
  hasActiveFilter = false,
  onSelectTicket,
  onResetFilters,
  onSimulateFault,
  onGoProjects,
}: TicketQueuePanelProps) {
  const total = totalCount ?? tickets.length;
  const isDemoMode = mode === 'demo';

  // 新到达的工单在列表里做一次青柠扫光提示（首次加载不算）。
  const seenIdsRef = useRef<Set<number> | null>(null);
  const [freshIds, setFreshIds] = useState<Set<number>>(() => new Set());

  useEffect(() => {
    const ids = tickets.map((t) => t.id);
    if (seenIdsRef.current === null) {
      seenIdsRef.current = new Set(ids);
      return;
    }
    const fresh = ids.filter((id) => !seenIdsRef.current!.has(id));
    ids.forEach((id) => seenIdsRef.current!.add(id));
    if (fresh.length === 0) return;
    setFreshIds((prev) => {
      const next = new Set(prev);
      fresh.forEach((id) => next.add(id));
      return next;
    });
    const timer = window.setTimeout(() => {
      setFreshIds((prev) => {
        const next = new Set(prev);
        fresh.forEach((id) => next.delete(id));
        return next;
      });
    }, 2000);
    return () => window.clearTimeout(timer);
  }, [tickets]);

  return (
    <aside
      className={`ops-panel ${isDemoMode ? 'border-[rgba(245,165,36,0.22)]' : 'border-[rgba(63,207,142,0.18)]'}`}
      aria-label={isDemoMode ? '演示故障工单列表' : '真实故障工单列表'}
      data-testid="ticket-queue-panel"
    >
      <div className="ops-panel-header flex-col !items-stretch gap-1.5">
        <div className="flex items-center justify-between gap-2 w-full">
          <h2 className="m-0 ops-eyebrow text-ink-3 flex items-center gap-1.5">
            <span>{isDemoMode ? '演示工单' : '真实工单'}</span>
            <span className="text-ink-4" aria-hidden="true">·</span>
            <span className="text-ink-1 ops-tabular" data-testid="ticket-queue-count">
              {hasActiveFilter ? (
                <>
                  <AnimatedNumber value={tickets.length} />
                  /{total}
                </>
              ) : (
                <AnimatedNumber value={total} />
              )}
            </span>
          </h2>
          <span
            className={`ops-badge ${isDemoMode ? 'ops-badge-warn' : 'ops-badge-ok'} !text-[10.5px] !py-0.5 !px-1.5`}
            data-testid="ticket-queue-source-badge"
          >
            {isDemoMode ? '仅模拟数据' : liveScope === 'projects' ? '仅已接入项目' : '含未归属告警'}
          </span>
        </div>
        <span className="text-[11px] text-ink-4">
          {isDemoMode ? '离线模拟样本，切到「直连后端」即换成真实项目工单' : '仅展示真实后端记录，已排除全部演示样本'}
        </span>
      </div>

      {loading ? (
        <TicketListSkeleton count={4} />
      ) : tickets.length === 0 ? (
        <DashboardEmptyState
          title={
            hasActiveFilter
              ? '没有匹配的故障工单'
              : isDemoMode
                ? '还没有演示工单'
                : liveScope === 'projects'
                  ? '暂无已接入项目工单'
                  : '暂无真实故障工单'
          }
          description={
            hasActiveFilter
              ? '当前条件下暂无匹配工单，可调整筛选或一键重置。'
              : isDemoMode
                ? '点下面按钮模拟一次故障，30 秒看完 AI 怎么排查、怎么等你确认。'
                : '接入服务并开启自动盯梢后，发现异常会自动在这里建单；也可以去「项目接入与通知」检查监控状态。'
          }
          actionLabel={
            hasActiveFilter && onResetFilters
              ? '重置筛选条件'
              : isDemoMode && onSimulateFault
                ? '模拟一次故障'
                : !isDemoMode && onGoProjects
                  ? '查看已接入项目'
                  : undefined
          }
          onAction={hasActiveFilter ? onResetFilters : isDemoMode ? onSimulateFault : onGoProjects}
          actionPrimary={!hasActiveFilter}
        />
      ) : (
        <div className="ops-ticket-list scroller">
          {tickets.map((ticket, idx) => {
            let summary = ticket.alertFingerprint;
            try {
              const parsed = JSON.parse(ticket.alertPayload || '{}') as {
                summary?: string;
                alertName?: string;
              };
              summary = parsed.summary || parsed.alertName || ticket.alertFingerprint;
            } catch {
              // ignore malformed json
            }
            const statusInfo = formatStatusLabel(ticket.status);
            const visual = getStatusVisual(ticket.status);
            const isSelected = ticket.id === selectedTicketId;
            const isFresh = freshIds.has(ticket.id);
            const isPendingApproval = ticket.status === 'PENDING_APPROVAL';
            const isLiveCycle =
              ticket.status === 'INVESTIGATING' ||
              ticket.status === 'EXECUTING' ||
              ticket.status === 'VERIFYING';

            return (
              <button
                key={ticket.id}
                type="button"
                className={`ops-ticket-row ${isSelected ? 'selected' : ''} ${isFresh ? 'fresh' : ''}`}
                style={{ '--row-i': Math.min(idx, 8) } as CSSProperties}
                aria-pressed={isSelected}
                onClick={() => onSelectTicket(ticket.id)}
              >
                <div className="flex items-center justify-between gap-2 w-full min-w-0">
                  <div className="flex items-center gap-1.5 min-w-0">
                    <span className="ops-domain-code">
                      {DOMAIN_SHORT[ticket.faultDomain] ?? ticket.faultDomain}
                    </span>
                    {(isDemoMode || ticket.isDemo) && (
                      <span className="ops-badge ops-badge-warn !text-[10px] !py-0 !px-1 shrink-0">
                        演示
                      </span>
                    )}
                    <span className="ops-mono text-[11px] text-ink-4 truncate">
                      {ticket.ticketNo}
                    </span>
                  </div>
                  <span
                    className={`inline-flex items-center gap-1.5 text-[11.5px] font-medium shrink-0 ${visual.textClass}`}
                  >
                    <span
                      className={`ops-dot ${visual.dotClass} ${isSelected ? visual.glowClass : ''} ${
                        isPendingApproval ? 'ops-dot-wait-ring' : ''
                      } ${isLiveCycle && isSelected ? 'ops-dot-live-pulse' : ''}`}
                      aria-hidden="true"
                    />
                    <span>{statusInfo.text}</span>
                  </span>
                </div>

                <div className="text-[13px] font-medium text-ink-1 leading-[1.45] ops-line-clamp-2 w-full shrink-0">
                  {summary}
                </div>

                <div className="flex items-center justify-between gap-2 w-full ops-mono text-[11px] text-ink-3">
                  <span>合并 {ticket.alertCount} 条</span>
                  <span className="text-ink-4 truncate">{ticket.serviceName}</span>
                </div>
              </button>
            );
          })}
        </div>
      )}
    </aside>
  );
}
