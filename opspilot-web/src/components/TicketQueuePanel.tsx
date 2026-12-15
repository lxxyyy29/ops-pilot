import { AlertTriangle, Database, Flame, RotateCcw, Send, Zap } from 'lucide-react';
import { useState } from 'react';
import type { FaultDomain, OpsTicket, SimulatorStatus } from '../types/opspilot';

interface TicketQueuePanelProps {
  tickets: OpsTicket[];
  selectedTicketId: number | null;
  simStatus: SimulatorStatus;
  busyAction: string | null;
  onSelectTicket: (id: number) => void;
  onTriggerFault: (domain: 'DB' | 'APP') => void;
  onRecoverAll: () => void;
  onDispatchAlert: (domain: FaultDomain, stormBurst?: boolean) => void;
}

function statusBadgeClass(status: string): string {
  if (status === 'RESOLVED' || status === 'DEGRADED_DONE') return 'badge-resolved';
  if (status === 'PENDING_APPROVAL') return 'badge-approval';
  if (status === 'FAILED' || status === 'EXEC_FAILED' || status === 'MANUAL_REQUIRED') return 'badge-failed';
  return 'badge-active';
}

export function TicketQueuePanel({
  tickets,
  selectedTicketId,
  simStatus,
  busyAction,
  onSelectTicket,
  onTriggerFault,
  onRecoverAll,
  onDispatchAlert,
}: TicketQueuePanelProps) {
  const [domainFilter, setDomainFilter] = useState<'ALL' | FaultDomain>('ALL');

  const filtered = tickets.filter((t) => domainFilter === 'ALL' || t.faultDomain === domainFilter);

  return (
    <aside className="card panel">
      <div className="panel-header">
        <span className="panel-title">
          <Flame size={15} color="#f59e0b" /> 故障靶场速控 &amp; 工单队列
        </span>
        <button
          type="button"
          className="btn btn-sm btn-emerald"
          disabled={busyAction !== null}
          onClick={onRecoverAll}
        >
          <RotateCcw size={12} /> 一键复原
        </button>
      </div>

      <div className="chaos-box">
        <div className="chaos-row">
          <button
            type="button"
            className="btn btn-danger"
            disabled={busyAction !== null}
            onClick={() => onTriggerFault('DB')}
          >
            <Database size={13} />
            {simStatus.simulator.dbFaultActive ? 'DB 慢SQL已点燃' : '点燃 DB 慢SQL'}
          </button>
          <button
            type="button"
            className="btn btn-amber"
            disabled={busyAction !== null}
            onClick={() => onTriggerFault('APP')}
          >
            <AlertTriangle size={13} />
            {simStatus.simulator.appNpeEnabled ? 'APP 故障已点燃' : '点燃 APP 故障'}
          </button>
        </div>

        <div className="chaos-row">
          <button
            type="button"
            className="btn btn-cyan"
            disabled={busyAction !== null}
            onClick={() => onDispatchAlert(simStatus.simulator.appNpeEnabled ? 'APP' : 'DB', false)}
          >
            <Send size={13} /> 发起 P0 智能排障
          </button>
          <button
            type="button"
            className="btn"
            disabled={busyAction !== null}
            onClick={() => onDispatchAlert('DB', true)}
          >
            <Zap size={13} color="#22d3ee" /> 模拟 100 并发风暴
          </button>
        </div>
      </div>

      <div className="panel-header" style={{ padding: '8px 12px' }}>
        <div style={{ display: 'flex', gap: 5, flexWrap: 'wrap' }}>
          {(['ALL', 'DB', 'APP'] as const).map((d) => (
            <button
              key={d}
              type="button"
              className={`btn btn-sm ${domainFilter === d ? 'btn-cyan' : ''}`}
              onClick={() => setDomainFilter(d)}
            >
              {d === 'ALL' ? `全部 (${tickets.length})` : d}
            </button>
          ))}
        </div>
        <span className="mono" style={{ fontSize: 11, color: '#64748b' }}>
          按最新排序
        </span>
      </div>

      <div className="ticket-list scroller">
        {filtered.length === 0 ? (
          <div style={{ padding: 24, textAlign: 'center', color: '#64748b', fontSize: 12 }}>
            暂无符合条件的工单，点击上方按钮发起一次演练。
          </div>
        ) : (
          filtered.map((ticket) => {
            let summary = ticket.alertFingerprint;
            try {
              const parsed = JSON.parse(ticket.alertPayload || '{}') as { summary?: string; alertName?: string };
              summary = parsed.summary || parsed.alertName || ticket.alertFingerprint;
            } catch {
              // ignore malformed payload
            }

            return (
              <button
                key={ticket.id}
                type="button"
                className={`ticket-item ${ticket.id === selectedTicketId ? 'selected' : ''}`}
                onClick={() => onSelectTicket(ticket.id)}
              >
                <div className="ticket-top">
                  <span className="ticket-no">{ticket.ticketNo}</span>
                  <span className={`badge ${statusBadgeClass(ticket.status)}`}>{ticket.status}</span>
                </div>
                <div className="ticket-summary" title={summary}>
                  {summary}
                </div>
                <div className="ticket-meta">
                  <span style={{ display: 'inline-flex', gap: 5 }}>
                    <span className={`badge badge-${ticket.severity.toLowerCase()}`}>{ticket.severity}</span>
                    <span className="badge badge-domain">{ticket.faultDomain}</span>
                  </span>
                  <span>收敛 ×{ticket.alertCount}</span>
                </div>
              </button>
            );
          })
        )}
      </div>
    </aside>
  );
}
