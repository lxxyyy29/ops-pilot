import {
  AlertTriangle,
  Bot,
  CheckCircle2,
  ClipboardCheck,
  Code2,
  Crosshair,
  FileSearch,
  Lock,
  ShieldAlert,
  ShieldCheck,
  Sparkles,
  WifiOff,
  Wrench,
  XCircle,
} from 'lucide-react';
import { useId, useMemo, useState } from 'react';
import type { EvidenceEntry, OpsTicket, OpsTicketAction, OpsTicketEvent, RcaVerdict } from '../types/opspilot';
import { formatStatusLabel } from './TicketQueuePanel';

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

const PIPELINE_STEPS = [
  { key: 'PENDING', label: '1. 发现故障' },
  { key: 'INVESTIGATING', label: '2. 自动找原因' },
  { key: 'PENDING_APPROVAL', label: '3. 等你确认' },
  { key: 'VERIFYING', label: '4. 检查是否修好' },
  { key: 'RESOLVED', label: '5. 已解决' },
] as const;

const TOOL_DESC: Record<string, string> = {
  getHikariPoolMetrics: '检查数据库连接是否被占满',
  queryActiveSlowSql: '查找卡住数据库的慢查询',
  tailAppErrorLogs: '查看程序最近的报错记录',
  getJvmThreadPoolMetrics: '检查程序处理队列是否堵车',
  scanBigKeys: '检查缓存里有没有超大数据',
  queryRedisSlowLog: '查看缓存变慢的记录',
  getMqConsumerLag: '查看消息队列有没有积压',
  inspectMqDeadLetters: '查看处理失败的异常消息',
  killSlowQuery: '结束卡住数据库的慢查询',
  toggleDegradeSwitch: '临时保护故障接口快速止血',
  deleteOrExpireKey: '清理占满缓存的超大数据',
  resumeMqConsumer: '恢复消息处理并清空积压',
  probeRagentTopology: '检查项目各个服务是否在线',
  tailRagentBackendLogs: '查看后台日志里的报错信息',
  probeProjectTopology: '检查项目各服务是否在线，并找出最先出问题的源头',
  inspectProjectContainers: '检查容器状态（看是手动停了、内存爆了还是报错退出）',
  extractProjectRootExceptions: '从日志里过滤杂音，提取真正报错的代码位置',
  readProjectSourceOrConfig: '查看报错附近的代码/配置（已自动隐藏密码）',
  inspectProjectRecentGitChanges: '查看最近几次代码修改记录',
  probeProjectRuntimeMetrics: '检查项目健康状态与运行指标',
  startOrRestartProjectContainer: '启动或重启指定容器',
  invokeProjectRemediationWebhook: '调用服务器预留的一键恢复接口',
  searchSop: '查找历史排障经验手册',
};

const LOCK_LEVEL_META: Record<string, { label: string; badgeClass: string }> = {
  INFRA_CONTAINER: { label: '底层服务 / 容器停了 (INFRA_CONTAINER)', badgeClass: 'badge-danger' },
  CONFIG: { label: '配置文件有误 (CONFIG)', badgeClass: 'badge-warn' },
  CODE_LINE: { label: '具体某行代码报错 (CODE_LINE)', badgeClass: 'badge-info' },
  RESOURCE: { label: '内存 / 连接数不够 (RESOURCE)', badgeClass: 'badge-warn' },
  EXTERNAL_DEP: { label: '外部服务连不上 (EXTERNAL_DEP)', badgeClass: 'badge-danger' },
  INCONCLUSIVE: { label: '暂未发现明显硬故障 (INCONCLUSIVE)', badgeClass: 'badge-neutral' },
};

const CONFIDENCE_META: Record<string, { label: string; badgeClass: string }> = {
  HIGH: { label: '非常确定 (HIGH)', badgeClass: 'badge-ok' },
  MEDIUM: { label: '大概率是它 (MEDIUM)', badgeClass: 'badge-warn' },
  LOW: { label: '待进一步确认 (LOW)', badgeClass: 'badge-neutral' },
};

const ACTION_TYPE_LABEL: Record<string, string> = {
  HITL_CONTAINER_START: '建议启动容器 (HITL 容器自愈)',
  HITL_REMOTE_WEBHOOK: '建议触发服务器恢复接口 (HITL 远端 Webhook)',
  CODE_FIX: '需要修改代码 (CODE_FIX · 严禁自动改盘)',
  CONFIG_FIX: '需要修改配置 (CONFIG_FIX · 严禁自动改盘)',
  MANUAL_CHECK: '建议人工核查 (MANUAL_CHECK)',
};

function parseVerdictSafe(raw: string | null | undefined): RcaVerdict | null {
  if (!raw || !raw.trim()) return null;
  try {
    const obj = JSON.parse(raw) as Partial<RcaVerdict>;
    if (obj && typeof obj === 'object' && obj.lockLevel && obj.primaryRootCause) {
      return obj as RcaVerdict;
    }
    return null;
  } catch {
    return null;
  }
}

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

function describeEvent(ev: OpsTicketEvent, payload: Record<string, unknown>): {
  title: string;
  accent: string;
  body: string;
  tag?: string;
} {
  switch (ev.eventType) {
    case 'state_change': {
      const toInfo = formatStatusLabel(String(payload.to ?? ''));
      const reason = payload.reason ? `：${String(payload.reason)}` : '';
      return {
        title: `状态推进 ➔ ${toInfo.text}`,
        accent: 'accent-cyan',
        body: `工单进入「${toInfo.text}」阶段${reason}`,
      };
    }
    case 'rag_hit': {
      const title = String(payload.topHitTitle ?? payload.title ?? '排障经验手册');
      const latency = payload.latencyMs ? `（用时 ${String(payload.latencyMs)}ms）` : '';
      return {
        title: '找到相关排障经验 (PG16 混合 RAG · SOP)',
        accent: 'accent-violet',
        body: `匹配到经验手册《${title}》${latency}，将对照手册里的步骤逐项核查。`,
      };
    }
    case 'thought':
      return {
        title: 'AI 分析思路 (Agent Thought)',
        accent: 'accent-violet',
        body: String(payload.thought ?? payload.hypothesis ?? ''),
      };
    case 'tool_call': {
      const toolName = String(payload.toolName ?? '');
      const desc = TOOL_DESC[toolName] ?? `检查项目数据（${toolName}）`;
      return {
        title: `正在检查：${desc} (只读探针 · ${toolName})`,
        accent: 'accent-blue',
        body: `只读取当前运行状态，不会改动你的任何数据。`,
      };
    }
    case 'tool_result': {
      const toolName = String(payload.toolName ?? '');
      const evId = typeof payload.evidenceId === 'string' ? payload.evidenceId : '';
      const desc = TOOL_DESC[toolName] ?? toolName;
      return {
        title: `查到线索：${desc} (证据台账入账)`,
        accent: 'accent-cyan',
        tag: evId ? `依据 ${evId}` : undefined,
        body: `已把真实查到的数据记为「${evId || '现场依据'}」（EvidenceLedger），后面的结论都必须以此为准，防止 AI 幻觉乱猜。`,
      };
    }
    case 'rca_report':
      return {
        title: '得出故障诊断结论 (RCA 根因分析)',
        accent: 'accent-emerald',
        body: String(payload.summary ?? ''),
      };
    case 'hitl_card': {
      const toolName = String(payload.toolName ?? '');
      return {
        title: '准备执行修复，等你点同意 (HITL 高危闸门拦截)',
        accent: 'accent-amber',
        body: `AI 建议执行「${TOOL_DESC[toolName] ?? toolName}」。为了安全（零信任原则），平台不会擅自操作，请点击上方卡片同意或取消。`,
      };
    }
    case 'verify_result':
      return {
        title: '修复后复查结果 (VerifierAgent 回归验证)',
        accent: 'accent-emerald',
        body: String(payload.summary ?? payload.detail ?? '修复后再次检查，系统已恢复正常。'),
      };
    case 'error':
      return {
        title: '排查遇到异常',
        accent: 'accent-rose',
        body: String(payload.message ?? payload.error ?? '可展开下方详细记录查看原因。'),
      };
    case 'done':
      return {
        title: '本次排查已结束',
        accent: 'accent-emerald',
        body: '本次故障处理完毕，后续如果再次出现同类问题会自动重新记录。',
      };
    default:
      return {
        title: ev.eventType,
        accent: 'accent-cyan',
        body: '收到一条排障事件，可展开下方原始数据查看。',
      };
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
  const [activeTab, setActiveTab] = useState<'stream' | 'summary'>('stream');
  const [operator, setOperator] = useState('oncall-sre');
  const [reason, setReason] = useState('');
  const [expandedEvId, setExpandedEvId] = useState<string | null>(null);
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

  // 合并工单落库的证据快照 + SSE 实时流中已到达的 tool_result，保证流式排查期间点击 [EV-x] 也能立即展开
  const evidenceById = useMemo(() => {
    const map = new Map<string, { toolName: string; result: unknown }>();
    for (const ev of events) {
      if (ev.eventType === 'tool_result') {
        const p = parseJsonSafe(ev.payloadJson);
        const evId = typeof p.evidenceId === 'string' ? p.evidenceId : '';
        if (evId) {
          map.set(evId, {
            toolName: String(p.toolName ?? 'probe'),
            result: p.result ?? p,
          });
        }
      }
    }
    for (const entry of evidenceList) {
      map.set(entry.evidenceId, { toolName: entry.toolName, result: entry.result });
    }
    return map;
  }, [events, evidenceList]);

  // 结构化故障锁定结论卡：优先读 ticket.rcaVerdictJson，其次实时读 SSE 流中带 verdict 字段的事件
  const verdict = useMemo<RcaVerdict | null>(() => {
    const fromTicket = parseVerdictSafe(ticket?.rcaVerdictJson);
    if (fromTicket) return fromTicket;
    for (let i = events.length - 1; i >= 0; i--) {
      const p = parseJsonSafe(events[i].payloadJson);
      if (p.verdict && typeof p.verdict === 'object') {
        const candidate = p.verdict as Partial<RcaVerdict>;
        if (candidate.lockLevel && candidate.primaryRootCause) {
          return candidate as RcaVerdict;
        }
      }
    }
    return null;
  }, [ticket?.rcaVerdictJson, events]);

  if (!ticket) {
    return (
      <section className="card panel" style={{ alignItems: 'center', justifyContent: 'center', padding: 32, color: '#94a3b8' }}>
        请在左侧选择一张工单，或点击上方任意「一键体验场景」观看 AI 自动排障全过程。
      </section>
    );
  }

  let ticketTitle = ticket.alertFingerprint;
  try {
    const parsed = JSON.parse(ticket.alertPayload || '{}') as { summary?: string; alertName?: string };
    ticketTitle = parsed.summary || parsed.alertName || ticket.alertFingerprint;
  } catch {
    // ignore
  }

  const waitingActions = actions.filter((a) => a.approvalStatus === 'WAITING');
  const completedActions = actions.filter((a) => a.approvalStatus !== 'WAITING');
  const currentIdx = PIPELINE_STEPS.findIndex((s) => s.key === ticket.status);
  const lastEventId = events.length > 0 ? events[events.length - 1].id : 0;
  const statusInfo = formatStatusLabel(ticket.status);

  return (
    <section className="card panel" aria-label="工单排障详情">
      <div className="panel-header">
        <div style={{ display: 'flex', flexDirection: 'column', gap: 4, minWidth: 0 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
            <h2 className="panel-title">{ticketTitle}</h2>
            <span className={`badge ${statusInfo.badgeClass}`}>{statusInfo.text}</span>
            {ticket.diagnosisMode === 'RULE_DEGRADED' && (
              <span className="badge badge-warn">备用规则自动诊断 (RULE_DEGRADED)</span>
            )}
          </div>
          <div className="ticket-sub">
            编号 <span className="mono">{ticket.ticketNo}</span> · 对象 <strong>{ticket.serviceName}</strong> · 共收到{' '}
            {ticket.alertCount} 次相同报错
          </div>
        </div>

        <button
          type="button"
          className="btn btn-sm"
          disabled={replaying || events.length < 2}
          onClick={onSimulateDisconnectReplay}
          title="测试网络断开重连后，是否会自动补齐漏掉的排查消息（SSE Last-Event-ID 断线续传）"
        >
          <WifiOff size={13} aria-hidden="true" /> {replaying ? '正在补发...' : '测试断网不丢消息 (SSE 续传)'}
        </button>
      </div>

      <div className="stepper-bar" aria-label="排障进度条">
        {PIPELINE_STEPS.map((step, index) => {
          const isDone =
            ticket.status === 'RESOLVED' ||
            ticket.status === 'DEGRADED_DONE' ||
            (currentIdx > -1 && index < currentIdx) ||
            (ticket.status === 'EXECUTING' && index <= 2);
          const isCurrent =
            ticket.status === step.key || (ticket.status === 'EXECUTING' && step.key === 'PENDING_APPROVAL');
          return (
            <div key={step.key} style={{ display: 'inline-flex', alignItems: 'center', gap: 8 }}>
              <span className={`step-pill ${isCurrent ? 'current' : isDone ? 'done' : ''}`}>
                <span className={`dot ${isCurrent ? 'dot-cyan' : isDone ? 'dot-green' : ''}`} aria-hidden="true" />
                {step.label}
              </span>
              {index < PIPELINE_STEPS.length - 1 && (
                <span className="step-arrow" aria-hidden="true">
                  →
                </span>
              )}
            </div>
          );
        })}
      </div>

      <div className="tabs-bar">
        <div className="tabs-list" role="tablist" aria-label="查看方式">
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'stream'}
            className={`tab-btn ${activeTab === 'stream' ? 'active' : ''}`}
            onClick={() => setActiveTab('stream')}
          >
            <Bot size={15} aria-hidden="true" /> 排查全过程 ({events.length} 步)
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'summary'}
            className={`tab-btn ${activeTab === 'summary' ? 'active' : ''}`}
            onClick={() => setActiveTab('summary')}
          >
            <ClipboardCheck size={15} aria-hidden="true" /> 诊断报告与依据 (RCA &amp; Evidence · {evidenceList.length})
          </button>
        </div>
      </div>

      <div className="stream-body scroller">
        {/* 结构化「故障锁定结论卡（RcaVerdict）」 */}
        {verdict && (() => {
          const levelMeta = LOCK_LEVEL_META[verdict.lockLevel] ?? {
            label: verdict.lockLevel,
            badgeClass: 'badge-info',
          };
          const confMeta = CONFIDENCE_META[verdict.confidence] ?? {
            label: verdict.confidence,
            badgeClass: 'badge-neutral',
          };
          const evIds = verdict.primaryRootCause?.evidenceIds ?? [];
          const expandedEv = expandedEvId ? evidenceById.get(expandedEvId) ?? null : null;
          return (
            <section className="verdict-card" aria-label="诊断结论卡">
              <div className="timeline-head" style={{ flexWrap: 'wrap' }}>
                <span className="timeline-label" style={{ fontSize: 14, color: '#ecfeff' }}>
                  <Crosshair size={16} color="#22d3ee" aria-hidden="true" />
                  诊断结论卡 · 故障出在哪 (RcaVerdict)
                </span>
                <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                  <span className={`badge ${levelMeta.badgeClass}`}>{levelMeta.label}</span>
                  <span className={`badge ${confMeta.badgeClass}`}>{confMeta.label}</span>
                  {ticket.diagnosisMode === 'RULE_DEGRADED' && (
                    <span className="badge badge-warn">备用规则自动诊断 (规则降级)</span>
                  )}
                </div>
              </div>

              <div className="verdict-primary-box">
                <div className="verdict-row-label">真正出问题的源头 (Primary Root Cause · 一级根因)</div>
                <div className="mono verdict-target">{verdict.primaryRootCause.target}</div>
                <div className="timeline-body" style={{ color: '#f1f5f9', marginTop: 4 }}>
                  {verdict.primaryRootCause.summary}
                </div>

                {evIds.length > 0 && (
                  <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', marginTop: 8 }}>
                    <span className="ticket-sub">排查依据 (EvidenceLedger 证据锚点 · 点开看原始记录)：</span>
                    {evIds.map((evId) => {
                      const active = expandedEvId === evId;
                      return (
                        <button
                          key={evId}
                          type="button"
                          className={`badge ${active ? 'badge-ok' : 'badge-info'} verdict-ev-btn`}
                          onClick={() => setExpandedEvId(active ? null : evId)}
                        >
                          依据 {evId} {active ? '▲' : '▼'}
                        </button>
                      );
                    })}
                  </div>
                )}

                {expandedEvId && (
                  <div className="verdict-ev-drawer">
                    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 6 }}>
                      <span className="mono" style={{ fontSize: 11.5, color: '#67e8f9' }}>
                        依据 {expandedEvId} · {expandedEv ? (TOOL_DESC[expandedEv.toolName] ?? expandedEv.toolName) : '实时数据'}
                      </span>
                      <button type="button" className="btn btn-sm" onClick={() => setExpandedEvId(null)}>
                        收起
                      </button>
                    </div>
                    <pre className="code-block" style={{ maxHeight: 220, fontSize: 11.5 }}>
                      {expandedEv
                        ? JSON.stringify(expandedEv.result, null, 2)
                        : '数据正在整理中，请稍候或在「诊断报告与依据」页签查看。'}
                    </pre>
                  </div>
                )}
              </div>

              {verdict.cascadingImpacts && verdict.cascadingImpacts.length > 0 && (
                <div className="verdict-cascading-box">
                  <div className="verdict-row-label" style={{ color: '#fde68a', display: 'flex', alignItems: 'center', gap: 5 }}>
                    <AlertTriangle size={12} aria-hidden="true" /> 被连累跟着报错的服务 (连带受影响 · {verdict.cascadingImpacts.length} 个 · 源头修好它们就会恢复)
                  </div>
                  <ul className="verdict-impact-list">
                    {verdict.cascadingImpacts.map((impact, idx) => (
                      <li key={idx}>{impact}</li>
                    ))}
                  </ul>
                </div>
              )}

              {verdict.codeOrConfigLocation && (verdict.codeOrConfigLocation.file || verdict.codeOrConfigLocation.snippet) && (
                <div className="verdict-code-box">
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 6 }}>
                    <span className="mono" style={{ fontSize: 12, color: '#67e8f9', display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                      <Code2 size={13} aria-hidden="true" />
                      {verdict.codeOrConfigLocation.file || '出问题的代码/配置'}
                      {verdict.codeOrConfigLocation.line ? ` 第 ${verdict.codeOrConfigLocation.line} 行` : ''}
                    </span>
                    <span className="badge badge-neutral">
                      {verdict.codeOrConfigLocation.language} · 已自动隐藏密码 (只读脱敏 ±25 行)
                    </span>
                  </div>
                  {verdict.codeOrConfigLocation.snippet && (
                    <pre className="code-block" style={{ maxHeight: 240, marginTop: 8, fontSize: 11.5 }}>
                      {verdict.codeOrConfigLocation.snippet}
                    </pre>
                  )}
                </div>
              )}

              {verdict.recommendedAction && (
                <div className="verdict-action-box">
                  <span className="badge badge-ok" style={{ flexShrink: 0 }}>
                    {ACTION_TYPE_LABEL[verdict.recommendedAction.type] ?? verdict.recommendedAction.type}
                  </span>
                  <span style={{ fontSize: 12.5, color: '#e2e8f0', lineHeight: 1.55 }}>
                    {verdict.recommendedAction.summary}
                  </span>
                </div>
              )}
            </section>
          );
        })()}

        {/* 醒目的人工审批卡片 */}
        {waitingActions.map((action) => {
          const operatorInputId = `${formIdPrefix}-op-${action.id}`;
          const reasonInputId = `${formIdPrefix}-reason-${action.id}`;
          const actionDesc = TOOL_DESC[action.toolName] ?? action.toolName;
          return (
            <div key={action.id} className="hitl-banner">
              <div className="timeline-head" style={{ flexWrap: 'wrap' }}>
                <span className="timeline-label" style={{ color: '#fde68a', fontSize: 14 }}>
                  <ShieldAlert size={17} color="#f59e0b" aria-hidden="true" />
                  需要你点头确认：AI 申请执行修复操作 (HITL 零信任审批)
                </span>
                <span className="badge badge-warn">
                  <Lock size={11} aria-hidden="true" /> 操作内容已在后端锁定，防篡改 (Zero-Trust)
                </span>
              </div>

              <div className="timeline-body" style={{ color: '#f1f5f9' }}>
                <strong>准备执行的操作：</strong>
                {actionDesc}（<code className="mono">{action.toolName}</code>）
                <br />
                <span style={{ color: '#cbd5e1', fontSize: 12.5 }}>
                  点「同意执行」后，系统会严格按锁定好的内容修复，并由复查引擎（VerifierAgent）自动再次检查确认故障是否真正消除。
                </span>
              </div>

              <div className="hitl-form-grid">
                <div className="field-group">
                  <label htmlFor={operatorInputId} className="field-label">
                    审批人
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
                    审批备注（选填，写入审计日志）
                  </label>
                  <input
                    id={reasonInputId}
                    type="text"
                    className="field-input"
                    value={reason}
                    onChange={(e) => setReason(e.target.value)}
                    disabled={hitlBusy}
                    placeholder="例如：已核对慢 SQL 证据，同意终止该会话"
                  />
                </div>
              </div>

              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 10, flexWrap: 'wrap' }}>
                <details className="disclosure" style={{ flex: '1 1 220px' }}>
                  <summary>查看后端锁定的原始参数（actionId: {action.id}）</summary>
                  <div className="disclosure-body">
                    <pre className="code-block">{formatParams(action.toolParamsJson)}</pre>
                  </div>
                </details>

                <div style={{ display: 'flex', gap: 8, flexShrink: 0 }}>
                  <button
                    type="button"
                    className="btn btn-danger"
                    disabled={hitlBusy}
                    onClick={() => onHitlDecision(ticket.id, action.id, 'REJECT', reason, operator)}
                  >
                    <XCircle size={14} aria-hidden="true" /> {hitlBusy ? '提交中...' : '不同意，直接关闭'}
                  </button>
                  <button
                    type="button"
                    className="btn btn-emerald"
                    disabled={hitlBusy}
                    onClick={() => onHitlDecision(ticket.id, action.id, 'APPROVE', reason, operator)}
                  >
                    <CheckCircle2 size={14} aria-hidden="true" /> {hitlBusy ? '执行复查中...' : '同意执行并自动复查 (VerifierAgent)'}
                  </button>
                </div>
              </div>
            </div>
          );
        })}

        {/* 已完成的审批记录 */}
        {completedActions.map((action) => (
          <div key={action.id} className="timeline-card accent-emerald">
            <div className="timeline-head">
              <span className="timeline-label">
                <ShieldCheck size={15} color="#10b981" aria-hidden="true" />
                人工审批已完成：{TOOL_DESC[action.toolName] ?? action.toolName}
              </span>
              <span className={`badge ${action.approvalStatus === 'EXECUTED' ? 'badge-ok' : 'badge-danger'}`}>
                {action.approvalStatus === 'EXECUTED' ? '已批准执行' : action.approvalStatus}
              </span>
            </div>
            <div className="ticket-sub">审批人：{action.approver || '系统'}</div>
            {(action.executeResult || action.rejectReason) && (
              <details className="disclosure">
                <summary>查看执行结果与审计详情</summary>
                <div className="disclosure-body">
                  <pre className="code-block">{action.executeResult || `驳回原因：${action.rejectReason}`}</pre>
                </div>
              </details>
            )}
          </div>
        ))}

        {/* Tab 1: 人话排障时间线 */}
        {activeTab === 'stream' &&
          events.map((ev) => {
            const payload = parseJsonSafe(ev.payloadJson);
            const info = describeEvent(ev, payload);

            return (
              <article key={ev.id} className={`timeline-card ${info.accent}`}>
                <div className="timeline-head">
                  <span className="timeline-label">
                    {ev.eventType === 'rag_hit' ? (
                      <Sparkles size={14} color="#a78bfa" aria-hidden="true" />
                    ) : ev.eventType === 'tool_call' ? (
                      <Wrench size={14} color="#3b82f6" aria-hidden="true" />
                    ) : ev.eventType === 'tool_result' ? (
                      <FileSearch size={14} color="#22d3ee" aria-hidden="true" />
                    ) : (
                      <Bot size={14} color="#10b981" aria-hidden="true" />
                    )}
                    <span>{info.title}</span>
                    {info.tag && <span className="badge badge-info">{info.tag}</span>}
                  </span>
                  <span className="ticket-sub mono">
                    {new Date(ev.createTime).toLocaleTimeString('zh-CN', { hour12: false })}
                  </span>
                </div>

                <div className="timeline-body">{info.body}</div>

                <details className="disclosure">
                  <summary>展开查看详细技术记录（第 #{ev.id} 条）</summary>
                  <div className="disclosure-body">
                    <pre className="code-block">{JSON.stringify(payload, null, 2)}</pre>
                  </div>
                </details>
              </article>
            );
          })}

        {/* Tab 2: 根因结论与证据 */}
        {activeTab === 'summary' && (
          <>
            <article className="timeline-card accent-emerald">
              <div className="timeline-head">
                <span className="timeline-label">
                  <ClipboardCheck size={15} color="#10b981" aria-hidden="true" /> 最终根因分析报告
                </span>
                <span className="badge badge-ok">
                  {ticket.diagnosisMode === 'RULE_DEGRADED' ? '规则引擎兜底' : 'AI 证据驱动'}
                </span>
              </div>
              <div className="timeline-body">
                {ticket.rcaSummary || 'AI 正在排查收集中，拿到全部现场证据后将自动生成根因报告。'}
              </div>
            </article>

            {evidenceList.length === 0 ? (
              <div style={{ color: '#94a3b8', fontSize: 13, padding: 12 }}>
                暂无已登记的证据，等待只读探针返回后自动入账。
              </div>
            ) : (
              evidenceList.map((entry) => (
                <article key={entry.evidenceId} className="timeline-card accent-cyan">
                  <div className="timeline-head">
                    <span className="timeline-label">
                      <span className="badge badge-info">{entry.evidenceId}</span>
                      <span>{TOOL_DESC[entry.toolName] ?? entry.toolName}</span>
                    </span>
                    <span className="ticket-sub mono">{entry.toolName}</span>
                  </div>
                  <pre className="code-block">{JSON.stringify(entry.result, null, 2)}</pre>
                </article>
              ))
            )}
          </>
        )}

        {/* 底部折叠的技术元信息，不打扰主视图 */}
        <details className="disclosure">
          <summary>查看技术细节（高级）</summary>
          <div className="disclosure-body mono" style={{ fontSize: 12, color: '#94a3b8', display: 'flex', flexDirection: 'column', gap: 4 }}>
            <div>追踪号 (TraceID)：{ticket.traceId || '-'}</div>
            <div>数据版本：v{ticket.version} · 去重锁：{ticket.activeFingerprint ? '生效中（防重复建单）' : '已释放'}</div>
            <div>断网续传进度：{lastEventId}</div>
          </div>
        </details>
      </div>
    </section>
  );
}
