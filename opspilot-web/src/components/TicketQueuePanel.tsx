import { ClipboardList } from 'lucide-react';
import { useState } from 'react';
import type { OpsTicket, SimFaultDomain } from '../types/opspilot';

interface TicketQueuePanelProps {
  tickets: OpsTicket[];
  selectedTicketId: number | null;
  onSelectTicket: (id: number) => void;
}

const DOMAIN_NAMES: Record<string, string> = {
  ALL: '全部',
  DB: '数据库',
  APP: '应用',
  REDIS: 'Redis',
  MQ: '消息队列',
  UNKNOWN: '复合故障',
};

export function formatStatusLabel(status: string): { text: string; badgeClass: string } {
  switch (status) {
    case 'PENDING':
      return { text: '已建单', badgeClass: 'badge-info' };
    case 'INVESTIGATING':
      return { text: 'AI 排查中', badgeClass: 'badge-info' };
    case 'PENDING_APPROVAL':
      return { text: '待你审批', badgeClass: 'badge-warn' };
    case 'EXECUTING':
      return { text: '执行修复中', badgeClass: 'badge-info' };
    case 'VERIFYING':
      return { text: '回归复查中', badgeClass: 'badge-info' };
    case 'RESOLVED':
      return { text: '已解决', badgeClass: 'badge-ok' };
    case 'DEGRADED_DONE':
      return { text: '规则降级完成', badgeClass: 'badge-ok' };
    case 'REJECTED':
      return { text: '已驳回', badgeClass: 'badge-danger' };
    case 'TIMEOUT_CLOSED':
      return { text: '超时关闭', badgeClass: 'badge-neutral' };
    case 'FAILED':
    case 'EXEC_FAILED':
    case 'MANUAL_REQUIRED':
      return { text: '需人工介入', badgeClass: 'badge-danger' };
    default:
      return { text: status, badgeClass: 'badge-neutral' };
  }
}

export function TicketQueuePanel({ tickets, selectedTicketId, onSelectTicket }: TicketQueuePanelProps) {
  const [domainFilter, setDomainFilter] = useState<'ALL' | SimFaultDomain>('ALL');

  const filtered = tickets.filter((t) => domainFilter === 'ALL' || t.faultDomain === domainFilter);

  return (
    <aside className="card panel" aria-label="故障工单列表">
      <div className="panel-header">
        <h2 className="panel-title">
          <ClipboardList size={16} color="#22d3ee" aria-hidden="true" />
          故障工单 ({tickets.length})
        </h2>
        <span className="ticket-sub">点击工单查看排障详情</span>
      </div>

      <div className="filter-row" role="group" aria-label="按故障类型筛选">
        {(['ALL', 'DB', 'APP', 'REDIS', 'MQ'] as const).map((d) => (
          <button
            key={d}
            type="button"
            className={`btn btn-sm ${domainFilter === d ? 'btn-cyan' : ''}`}
            aria-pressed={domainFilter === d}
            onClick={() => setDomainFilter(d)}
          >
            {DOMAIN_NAMES[d]}
          </button>
        ))}
      </div>

      <div className="ticket-list scroller">
        {filtered.length === 0 ? (
          <div style={{ padding: 28, textAlign: 'center', color: '#94a3b8', fontSize: 13 }}>
            当前分类暂无工单，点击上方任意「一键体验场景」即可生成。
          </div>
        ) : (
          filtered.map((ticket) => {
            let summary = ticket.alertFingerprint;
            try {
              const parsed = JSON.parse(ticket.alertPayload || '{}') as { summary?: string; alertName?: string };
              summary = parsed.summary || parsed.alertName || ticket.alertFingerprint;
            } catch {
              // ignore malformed json
            }
            const statusInfo = formatStatusLabel(ticket.status);

            return (
              <button
                key={ticket.id}
                type="button"
                className={`ticket-item ${ticket.id === selectedTicketId ? 'selected' : ''}`}
                aria-pressed={ticket.id === selectedTicketId}
                onClick={() => onSelectTicket(ticket.id)}
              >
                <div className="ticket-row">
                  <span className="badge badge-neutral">{DOMAIN_NAMES[ticket.faultDomain] ?? ticket.faultDomain}</span>
                  <span className={`badge ${statusInfo.badgeClass}`}>{statusInfo.text}</span>
                </div>
                <div className="ticket-title">{summary}</div>
                <div className="ticket-row ticket-sub">
                  <span className="mono">{ticket.ticketNo}</span>
                  <span>合并 {ticket.alertCount} 条告警</span>
                </div>
              </button>
            );
          })
        )}
      </div>
    </aside>
  );
}
