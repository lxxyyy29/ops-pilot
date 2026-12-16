import { AlertTriangle, Database, Flame, HardDrive, MailWarning, RotateCcw, Send, Zap } from 'lucide-react';
import { useState } from 'react';
import type { FaultDomain, OpsTicket, SimFaultDomain, SimulatorStatus } from '../types/opspilot';

interface TicketQueuePanelProps {
  tickets: OpsTicket[];
  selectedTicketId: number | null;
  simStatus: SimulatorStatus;
  busyAction: string | null;
  onSelectTicket: (id: number) => void;
  onTriggerFault: (domain: SimFaultDomain) => void;
  onRecoverAll: () => void;
  onDispatchAlert: (domain: FaultDomain, stormBurst?: boolean) => void;
}

function statusBadgeClass(status: string): string {
  if (status === 'RESOLVED' || status === 'DEGRADED_DONE') return 'badge-resolved';
  if (status === 'PENDING_APPROVAL') return 'badge-approval';
  if (status === 'FAILED' || status === 'EXEC_FAILED' || status === 'MANUAL_REQUIRED' || status === 'REJECTED') {
    return 'badge-failed';
  }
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
  const [domainFilter, setDomainFilter] = useState<'ALL' | SimFaultDomain>('ALL');

  const filtered = tickets.filter((t) => domainFilter === 'ALL' || t.faultDomain === domainFilter);

  const redisActive = Boolean(simStatus.simulator.redisFaultActive) || (simStatus.redisBigKeyCount ?? 0) > 0;
  const mqActive =
    Boolean(simStatus.simulator.mqConsumerPaused) ||
    (simStatus.mqLag?.consumerLag ?? simStatus.simulator.mqConsumerLag ?? 0) > 0;

  const activeFaultDomains: SimFaultDomain[] = [];
  if (simStatus.simulator.dbFaultActive) activeFaultDomains.push('DB');
  if (simStatus.simulator.appNpeEnabled || simStatus.simulator.appPoolSaturated) activeFaultDomains.push('APP');
  if (redisActive) activeFaultDomains.push('REDIS');
  if (mqActive) activeFaultDomains.push('MQ');

  const dispatchTargetDomain: FaultDomain =
    activeFaultDomains.length > 1
      ? 'UNKNOWN'
      : activeFaultDomains.length === 1
        ? activeFaultDomains[0]
        : 'DB';

  const dispatchLabel =
    activeFaultDomains.length > 1
      ? `复合排障 (${activeFaultDomains.join('+')})`
      : `发起 ${dispatchTargetDomain} 排障`;

  return (
    <aside className="card panel" aria-label="故障靶场速控与工单队列">
      <div className="panel-header">
        <h2 className="panel-title" style={{ margin: 0 }}>
          <Flame size={15} color="#f59e0b" aria-hidden="true" /> 四域靶场速控 &amp; 工单队列
        </h2>
        <button
          type="button"
          className="btn btn-sm btn-emerald"
          disabled={busyAction !== null}
          onClick={onRecoverAll}
        >
          <RotateCcw size={12} aria-hidden="true" /> 一键全复原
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
            <Database size={13} aria-hidden="true" />
            {simStatus.simulator.dbFaultActive ? 'DB 慢SQL已点燃' : '点燃 DB 慢SQL'}
          </button>
          <button
            type="button"
            className="btn btn-amber"
            disabled={busyAction !== null}
            onClick={() => onTriggerFault('APP')}
          >
            <AlertTriangle size={13} aria-hidden="true" />
            {simStatus.simulator.appNpeEnabled ? 'APP 故障已点燃' : '点燃 APP 故障'}
          </button>
        </div>

        <div className="chaos-row">
          <button
            type="button"
            className="btn btn-violet"
            disabled={busyAction !== null}
            onClick={() => onTriggerFault('REDIS')}
          >
            <HardDrive size={13} aria-hidden="true" />
            {redisActive ? 'REDIS 大Key已点燃' : '点燃 REDIS 大Key'}
          </button>
          <button
            type="button"
            className="btn btn-blue"
            disabled={busyAction !== null}
            onClick={() => onTriggerFault('MQ')}
          >
            <MailWarning size={13} aria-hidden="true" />
            {mqActive ? 'MQ 积压已点燃' : '点燃 MQ 积压'}
          </button>
        </div>

        <div className="chaos-row">
          <button
            type="button"
            className="btn btn-cyan"
            disabled={busyAction !== null}
            onClick={() => onDispatchAlert(dispatchTargetDomain, false)}
          >
            <Send size={13} aria-hidden="true" /> {dispatchLabel}
          </button>
          <button
            type="button"
            className="btn"
            disabled={busyAction !== null}
            onClick={() => onDispatchAlert('DB', true)}
          >
            <Zap size={13} color="#22d3ee" aria-hidden="true" /> 模拟 100 并发风暴
          </button>
        </div>
      </div>

      <div className="panel-header" style={{ padding: '8px 12px' }}>
        <div style={{ display: 'flex', gap: 5, flexWrap: 'wrap' }} role="group" aria-label="按故障域筛选工单">
          {(['ALL', 'DB', 'APP', 'REDIS', 'MQ'] as const).map((d) => (
            <button
              key={d}
              type="button"
              className={`btn btn-sm ${domainFilter === d ? 'btn-cyan' : ''}`}
              aria-pressed={domainFilter === d}
              onClick={() => setDomainFilter(d)}
            >
              {d === 'ALL' ? `全部 (${tickets.length})` : d}
            </button>
          ))}
        </div>
      </div>

      <div className="ticket-list scroller">
        {filtered.length === 0 ? (
          <div style={{ padding: 24, textAlign: 'center', color: '#94a3b8', fontSize: 12 }}>
            暂无符合条件的工单，点击上方按钮点燃靶场并发起演练。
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
                aria-pressed={ticket.id === selectedTicketId}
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
