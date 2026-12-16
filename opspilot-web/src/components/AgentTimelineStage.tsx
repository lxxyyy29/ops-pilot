import {
  Bot,
  CheckCircle2,
  ClipboardCheck,
  FileSearch,
  Lock,
  Radio,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  Terminal,
  WifiOff,
  Wrench,
  XCircle,
} from 'lucide-react';
import { useId, useMemo, useState } from 'react';
import type { EvidenceEntry, OpsTicket, OpsTicketAction, OpsTicketEvent } from '../types/opspilot';

interface AgentTimelineStageProps {
  ticket: OpsTicket | null;
  events: OpsTicketEvent[];
  actions: OpsTicketAction[];
  replaying: boolean;
  hitlBusy: boolean;
  onSimulateDisconnectReplay: () => void;
  onHitlDecision: (
    ticketId: number,
    actionId: string,
    decision: 'APPROVE' | 'REJECT',
    reason: string,
    operator: string,
  ) => void;
}

const PIPELINE_STEPS = ['PENDING', 'INVESTIGATING', 'PENDING_APPROVAL', 'VERIFYING', 'RESOLVED'] as const;

function parseJsonSafe(raw: string): Record<string, unknown> {
  try {
    return JSON.parse(raw) as Record<string, unknown>;
  } catch {
    return { raw };
  }
}

function formatParams(raw: string): string {
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch {
    return raw || '{}';
  }
}

export function AgentTimelineStage({
  ticket,
  events,
  actions,
  replaying,
  hitlBusy,
  onSimulateDisconnectReplay,
  onHitlDecision,
}: AgentTimelineStageProps) {
  const [activeTab, setActiveTab] = useState<'stream' | 'evidence' | 'rca'>('stream');
  const [operator, setOperator] = useState('oncall-sre');
  const [reason, setReason] = useState('');
  const formIdPrefix = useId();

  const evidenceList = useMemo<EvidenceEntry[]>(() => {
    if (!ticket?.evidenceSnapshot) return [];
    try {
      const parsed = JSON.parse(ticket.evidenceSnapshot) as EvidenceEntry[];
      return Array.isArray(parsed) ? parsed : [];
    } catch {
      return [];
    }
  }, [ticket?.evidenceSnapshot]);

  if (!ticket) {
    return (
      <section className="card panel" style={{ alignItems: 'center', justifyContent: 'center', color: '#94a3b8' }}>
        请在左侧选择一张工单，或点击「发起智能排障」观看实时多智能体排障流。
      </section>
    );
  }

  const waitingActions = actions.filter((a) => a.approvalStatus === 'WAITING');
  const completedActions = actions.filter((a) => a.approvalStatus !== 'WAITING');

  const currentIdx = PIPELINE_STEPS.indexOf(ticket.status as (typeof PIPELINE_STEPS)[number]);
  const lastEventId = events.length > 0 ? events[events.length - 1].id : 0;

  return (
    <section className="card panel" aria-label="工单多智能体排障时间线">
      <div className="panel-header">
        <div style={{ display: 'flex', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
          <h2 className="panel-title" style={{ margin: 0 }}>
            <Terminal size={15} color="#22d3ee" aria-hidden="true" />
            <span className="mono">{ticket.ticketNo}</span>
          </h2>
          <span className={`badge badge-${ticket.severity.toLowerCase()}`}>{ticket.severity}</span>
          <span className="badge badge-domain">{ticket.serviceName}</span>
          <span className="badge badge-domain">{ticket.faultDomain}</span>
          {ticket.diagnosisMode === 'RULE_DEGRADED' && (
            <span className="badge badge-approval">规则降级 DEGRADED</span>
          )}
          {ticket.traceId && (
            <span className="infra-pill">
              traceId=<span style={{ color: '#22d3ee' }}>{ticket.traceId}</span>
            </span>
          )}
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
          <span className="infra-pill">
            <Radio size={11} color="#10b981" aria-hidden="true" /> Last-Event-ID: {lastEventId}
          </span>
          <button
            type="button"
            className="btn btn-sm btn-cyan"
            disabled={replaying || events.length < 2}
            onClick={onSimulateDisconnectReplay}
            title="清空后半段事件并携 Last-Event-ID 断线重连补发"
          >
            <WifiOff size={12} aria-hidden="true" /> {replaying ? '正在补发...' : '模拟断线重连回放'}
          </button>
        </div>
      </div>

      <div className="stepper-bar">
        <div className="stepper-track scroller">
          {PIPELINE_STEPS.map((step, index) => {
            const isDone =
              ticket.status === 'RESOLVED' ||
              ticket.status === 'DEGRADED_DONE' ||
              (currentIdx > -1 && index < currentIdx) ||
              (ticket.status === 'EXECUTING' && index <= 2);
            const isCurrent =
              ticket.status === step || (ticket.status === 'EXECUTING' && step === 'PENDING_APPROVAL');
            return (
              <div key={step} style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                <span className={`step-node ${isCurrent ? 'current' : isDone ? 'done' : ''}`}>
                  <span className={`dot ${isCurrent ? 'dot-cyan pulse' : isDone ? 'dot-green' : ''}`} aria-hidden="true" />
                  {step}
                </span>
                {index < PIPELINE_STEPS.length - 1 && <span className="step-connector" aria-hidden="true" />}
              </div>
            );
          })}
        </div>
      </div>

      <div className="tabs-bar">
        <div className="tabs-list" role="tablist" aria-label="工单详情视图切换">
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'stream'}
            className={`tab-btn ${activeTab === 'stream' ? 'active' : ''}`}
            onClick={() => setActiveTab('stream')}
          >
            <Bot size={14} aria-hidden="true" /> SSE 排障实时流 ({events.length})
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'evidence'}
            className={`tab-btn ${activeTab === 'evidence' ? 'active' : ''}`}
            onClick={() => setActiveTab('evidence')}
          >
            <FileSearch size={14} aria-hidden="true" /> 确定性证据台账 ({evidenceList.length})
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'rca'}
            className={`tab-btn ${activeTab === 'rca' ? 'active' : ''}`}
            onClick={() => setActiveTab('rca')}
          >
            <ClipboardCheck size={14} aria-hidden="true" /> 根因结论 (RCA)
          </button>
        </div>

        <span className="mono" style={{ fontSize: 11, color: '#94a3b8' }}>
          CAS v{ticket.version} · active_fp={ticket.activeFingerprint ? 'LOCKED' : 'NULL(已释放)'}
        </span>
      </div>

      <div className="stream-body scroller">
        {waitingActions.map((action) => {
          const operatorInputId = `${formIdPrefix}-op-${action.id}`;
          const reasonInputId = `${formIdPrefix}-reason-${action.id}`;
          return (
            <div key={action.id} className="event-card ev-hitl_card">
              <div className="event-head">
                <div className="event-meta">
                  <ShieldAlert size={15} color="#f59e0b" aria-hidden="true" />
                  <span style={{ color: '#fde68a', fontWeight: 700 }}>HITL 零信任高危修复审批闸门</span>
                  <span className="badge badge-approval">{action.riskLevel}</span>
                  <span className="event-id-pill">actionId: {action.id}</span>
                </div>
                <span className="mono" style={{ fontSize: 11, color: '#fcd34d' }}>
                  <Lock size={11} style={{ verticalAlign: '-1px', marginRight: 4 }} aria-hidden="true" />
                  参数已固化于 MySQL，前端不可篡改
                </span>
              </div>

              <pre className="code-block">
                {`toolName: ${action.toolName}\nlockedParams:\n${formatParams(action.toolParamsJson)}`}
              </pre>

              <div className="hitl-form-grid">
                <div className="field-group">
                  <label htmlFor={operatorInputId} className="field-label">
                    审批操作人 (X-Operator)
                  </label>
                  <input
                    id={operatorInputId}
                    type="text"
                    className="field-input mono"
                    value={operator}
                    onChange={(e) => setOperator(e.target.value)}
                    disabled={hitlBusy}
                    placeholder="oncall-sre"
                  />
                </div>
                <div className="field-group">
                  <label htmlFor={reasonInputId} className="field-label">
                    审批 / 驳回备注 (写入审计留痕)
                  </label>
                  <input
                    id={reasonInputId}
                    type="text"
                    className="field-input"
                    value={reason}
                    onChange={(e) => setReason(e.target.value)}
                    disabled={hitlBusy}
                    placeholder="例如：核对 [EV-1][EV-2] 证据无误，批准执行止血修复"
                  />
                </div>
              </div>

              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
                <span style={{ fontSize: 11.5, color: '#cbd5e1' }}>
                  提交后走短事务双表 CAS（action ➔ ticket），事务提交后按纵深白名单执行并由 VerifierAgent 复查。
                  {action.expireTime
                    ? ` 有效期至 ${new Date(action.expireTime).toLocaleTimeString('zh-CN', { hour12: false })}。`
                    : ''}
                </span>
                <div style={{ display: 'flex', gap: 8, flexShrink: 0 }}>
                  <button
                    type="button"
                    className="btn btn-danger btn-sm"
                    disabled={hitlBusy}
                    onClick={() => onHitlDecision(ticket.id, action.id, 'REJECT', reason, operator)}
                  >
                    <XCircle size={13} aria-hidden="true" /> {hitlBusy ? '提交中...' : '驳回 (REJECT)'}
                  </button>
                  <button
                    type="button"
                    className="btn btn-emerald btn-sm"
                    disabled={hitlBusy}
                    onClick={() => onHitlDecision(ticket.id, action.id, 'APPROVE', reason, operator)}
                  >
                    <CheckCircle2 size={13} aria-hidden="true" /> {hitlBusy ? '执行验证中...' : '批准并验证闭环 (APPROVE)'}
                  </button>
                </div>
              </div>
            </div>
          );
        })}

        {completedActions.map((action) => (
          <div key={action.id} className="event-card ev-verify_result">
            <div className="event-head">
              <div className="event-meta">
                <ShieldCheck size={14} color="#10b981" aria-hidden="true" />
                <span style={{ fontWeight: 650, color: '#e2e8f0' }}>HITL 审批留痕 · {action.toolName}</span>
                <span
                  className={`badge ${
                    action.approvalStatus === 'EXECUTED' || action.approvalStatus === 'APPROVED'
                      ? 'badge-resolved'
                      : 'badge-failed'
                  }`}
                >
                  {action.approvalStatus}
                </span>
                <span className="event-id-pill">actionId: {action.id}</span>
              </div>
              <span className="mono" style={{ fontSize: 11, color: '#94a3b8' }}>
                审批人: {action.approver || 'SYSTEM'}
              </span>
            </div>
            {(action.executeResult || action.rejectReason) && (
              <pre className="code-block">
                {action.executeResult || `驳回/关闭原因: ${action.rejectReason}`}
              </pre>
            )}
          </div>
        ))}

        {activeTab === 'stream' &&
          events.map((ev) => {
            const payload = parseJsonSafe(ev.payloadJson);
            const evIdTag = typeof payload.evidenceId === 'string' ? payload.evidenceId : null;

            return (
              <article key={ev.id} className={`event-card ev-${ev.eventType}`}>
                <div className="event-head">
                  <div className="event-meta">
                    <span className="event-id-pill">id:{ev.id}</span>
                    <span style={{ fontWeight: 650, color: '#e2e8f0' }}>{ev.eventType}</span>
                    <span style={{ color: '#94a3b8' }}>@{ev.agentName || 'System'}</span>
                    {evIdTag && <span className="ev-chip">{evIdTag}</span>}
                  </div>
                  <span className="mono" style={{ fontSize: 10.5, color: '#94a3b8' }}>
                    {new Date(ev.createTime).toLocaleTimeString('zh-CN', { hour12: false })}
                  </span>
                </div>

                {ev.eventType === 'thought' && (
                  <div style={{ color: '#ddd6fe', fontSize: 12.5 }}>{String(payload.thought ?? '')}</div>
                )}

                {ev.eventType === 'rag_hit' && (
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 6, color: '#ddd6fe', fontSize: 12.5 }}>
                      <Sparkles size={13} color="#a78bfa" aria-hidden="true" />
                      <span>
                        PG16 Hybrid RRF 命中：<strong>{String(payload.topHitTitle ?? payload.title ?? 'SOP 文档')}</strong>
                      </span>
                    </div>
                    <pre className="code-block">{JSON.stringify(payload, null, 2)}</pre>
                  </div>
                )}

                {ev.eventType === 'rca_report' && (
                  <div className="rca-markdown">{String(payload.summary ?? '')}</div>
                )}

                {ev.eventType === 'state_change' && (
                  <div className="mono" style={{ fontSize: 12, color: '#cbd5e1' }}>
                    {String(payload.from ?? 'NEW')} ➔ <strong style={{ color: '#22d3ee' }}>{String(payload.to)}</strong>
                    {payload.reason ? `  // ${String(payload.reason)}` : ''}
                  </div>
                )}

                {ev.eventType === 'tool_call' && (
                  <div style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 12 }}>
                    <Wrench size={13} color="#3b82f6" aria-hidden="true" />
                    <span className="mono" style={{ color: '#93c5fd' }}>
                      {String(payload.toolName)}({String(payload.arguments ?? '{}')})
                    </span>
                  </div>
                )}

                {(ev.eventType === 'tool_result' ||
                  ev.eventType === 'hitl_card' ||
                  ev.eventType === 'verify_result' ||
                  ev.eventType === 'error' ||
                  ev.eventType === 'done') && (
                  <pre className="code-block">{JSON.stringify(payload, null, 2)}</pre>
                )}
              </article>
            );
          })}

        {activeTab === 'evidence' &&
          (evidenceList.length === 0 ? (
            <div style={{ color: '#94a3b8', padding: 20 }}>暂无已入账证据，待只读探针工具返回后自动记录。</div>
          ) : (
            evidenceList.map((entry) => (
              <article key={entry.evidenceId} className="event-card ev-tool_result">
                <div className="event-head">
                  <div className="event-meta">
                    <span className="ev-chip">{entry.evidenceId}</span>
                    <span style={{ fontWeight: 650 }}>{entry.toolName}</span>
                    <span style={{ color: '#94a3b8' }}>args={entry.argumentsJson}</span>
                  </div>
                  <span className="mono" style={{ fontSize: 11, color: '#94a3b8' }}>
                    {new Date(entry.collectedAt).toLocaleTimeString('zh-CN', { hour12: false })}
                  </span>
                </div>
                <pre className="code-block">{JSON.stringify(entry.result, null, 2)}</pre>
              </article>
            ))
          ))}

        {activeTab === 'rca' && (
          <article className="event-card ev-rca_report">
            <div className="event-head">
              <span className="panel-title">
                <ClipboardCheck size={15} color="#10b981" aria-hidden="true" /> 结构化根因分析报告
              </span>
              <span className="badge badge-resolved">模式: {ticket.diagnosisMode}</span>
            </div>
            <div className="rca-markdown">
              {ticket.rcaSummary || '排障进行中，待 EvidenceLedger 收集完毕后生成带 [EV-x] 引用的根因报告。'}
            </div>
          </article>
        )}
      </div>
    </section>
  );
}
