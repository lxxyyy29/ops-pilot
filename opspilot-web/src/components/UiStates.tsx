import { Radar } from 'lucide-react';
import type { ReactNode } from 'react';

interface DashboardEmptyStateProps {
  title: string;
  description?: string;
  actionLabel?: string;
  onAction?: () => void;
  actionPrimary?: boolean;
  extra?: ReactNode;
}

/**
 * Graphite v4 极简空状态（1px 虚线圆 + 单色雷达图标 + 13px 灰字）
 */
export function DashboardEmptyState({
  title,
  description,
  actionLabel,
  onAction,
  actionPrimary = false,
  extra,
}: DashboardEmptyStateProps) {
  return (
    <div className="flex flex-col items-center justify-center py-10 px-4 text-center gap-3">
      <div
        className="w-12 h-12 rounded-full border border-dashed border-line-2 grid place-items-center text-ink-3"
        aria-hidden="true"
      >
        <Radar size={18} strokeWidth={1.6} />
      </div>
      <div className="flex flex-col items-center gap-1">
        <span className="text-[13.5px] font-medium text-ink-2">{title}</span>
        {description && (
          <span className="text-[13px] text-ink-3 max-w-[360px] leading-relaxed">{description}</span>
        )}
      </div>
      {(actionLabel && onAction) || extra ? (
        <div className="flex items-center gap-2 mt-1">
          {actionLabel && onAction && (
            <button type="button" className={actionPrimary ? 'ops-btn-volt' : 'ops-btn-ghost'} onClick={onAction}>
              {actionLabel}
            </button>
          )}
          {extra}
        </div>
      ) : null}
    </div>
  );
}

/**
 * 工单列表骨架屏（--bg-surface-2 ↔ --bg-surface-3 1.4s shimmer, 8px 圆角）
 */
export function TicketListSkeleton({ count = 4 }: { count?: number }) {
  return (
    <div
      className="ops-skeleton flex flex-col"
      aria-busy="true"
      aria-hidden="true"
      {...({ inert: '' } as Record<string, string>)}
    >
      {Array.from({ length: count }).map((_, idx) => (
        <div
          key={idx}
          className="border-b border-line-1 px-4 py-3 flex flex-col gap-2"
        >
          <div className="flex items-center justify-between gap-2">
            <div className="ops-skel-bar h-4 w-24" />
            <div className="ops-skel-pill h-4 w-20" />
          </div>
          <div className="ops-skel-bar h-4 w-[90%]" />
          <div className="ops-skel-bar h-3.5 w-28" />
        </div>
      ))}
    </div>
  );
}

/**
 * 排障时间线骨架屏
 */
export function TimelineSkeleton({ count = 3 }: { count?: number }) {
  return (
    <div
      className="ops-skeleton flex flex-col gap-4 py-2"
      aria-busy="true"
      aria-hidden="true"
      {...({ inert: '' } as Record<string, string>)}
    >
      {Array.from({ length: count }).map((_, idx) => (
        <div
          key={idx}
          className="grid grid-cols-[56px_20px_minmax(0,1fr)] gap-3 items-start pb-3 border-b border-line-1"
        >
          <div className="ops-skel-bar h-3.5 w-12 ml-auto" />
          <div className="ops-skel-pill h-4 w-4 mx-auto" />
          <div className="flex flex-col gap-2">
            <div className="ops-skel-bar h-4 w-48" />
            <div className="ops-skel-bar h-3.5 w-full" />
            <div className="ops-skel-bar h-3.5 w-[72%]" />
          </div>
        </div>
      ))}
    </div>
  );
}

/**
 * 项目服务关系图表格/卡片骨架屏
 */
export function TopologyTableSkeleton({ rows = 4 }: { rows?: number }) {
  return (
    <div
      className="ops-skeleton ops-panel p-4 flex flex-col gap-3"
      aria-busy="true"
      aria-hidden="true"
      {...({ inert: '' } as Record<string, string>)}
    >
      <div className="grid grid-cols-5 gap-3 pb-2 border-b border-line-1">
        <div className="ops-skel-bar h-3.5 w-24" />
        <div className="ops-skel-bar h-3.5 w-20" />
        <div className="ops-skel-bar h-3.5 w-28" />
        <div className="ops-skel-bar h-3.5 w-20" />
        <div className="ops-skel-bar h-3.5 w-16 ml-auto" />
      </div>
      {Array.from({ length: rows }).map((_, idx) => (
        <div key={idx} className="grid grid-cols-5 gap-3 items-center py-2">
          <div className="ops-skel-bar h-4 w-[85%]" />
          <div className="ops-skel-pill h-5 w-24" />
          <div className="ops-skel-bar h-3.5 w-[90%]" />
          <div className="ops-skel-pill h-5 w-20" />
          <div className="ops-skel-bar h-6 w-20 ml-auto" />
        </div>
      ))}
    </div>
  );
}
