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
  { key: 'PENDING', label: '1. 收到告警' },
  { key: 'INVESTIGATING', label: '2. AI 查证' },
  { key: 'PENDING_APPROVAL', label: '3. 人工确认' },
  { key: 'VERIFYING', label: '4. 自动复查' },
  { key: 'RESOLVED', label: '5. 已解决' },
] as const;

const TOOL_DESC: Record<string, string> = {
  getHikariPoolMetrics: '检查数据库连接池水位',
  queryActiveSlowSql: '排查正在执行的慢 SQL',
  tailAppErrorLogs: '拉取应用最近报错日志',
  getJvmThreadPoolMetrics: '检查业务线程池队列与拒绝数',
  scanBigKeys: '扫描 Redis 靶场大 Key',
  queryRedisSlowLog: '拉取 Redis 慢查询日志',
  getMqConsumerLag: '查看 RocketMQ 消费组消息积压',
  inspectMqDeadLetters: '查看 RocketMQ 死信队列样本',
  killSlowQuery: '终止靶场中长耗时慢 SQL 会话',
  toggleDegradeSwitch: '开启接口降级开关快速止血',
  deleteOrExpireKey: '异步清理靶场大 Key',
  resumeMqConsumer: '恢复 RocketMQ 消费组并追平积压',
  probeRagentTopology: '并发探测本地 Ragent 全链路 9 个组件端口',
  tailRagentBackendLogs: '扫描本地 Ragent backend.log 与 mcp-server.log 异常日志',
  probeProjectTopology: '并发探测项目服务拓扑与依赖根因归约',
  inspectProjectContainers: '检查项目白名单 Docker 容器运行态与退出码/OOM',
  extractProjectRootExceptions: '拉取多源日志并提取去噪后的 4 语言底层根异常',
  readProjectSourceOrConfig: '只读截取目标源码/配置脱敏上下文 (±25 行)',
  inspectProjectRecentGitChanges: '查询目标项目近期 Git 提交与变更文件',
  probeProjectRuntimeMetrics: '探测项目 Actuator 健康与运行态指标',
  startOrRestartProjectContainer: '按档案白名单启动/重启本机 Docker 容器',
  invokeProjectRemediationWebhook: '调用项目档案预登记的远端自愈 Webhook',
  searchSop: 'PG16 混合检索历史运维 SOP 手册',
};

const LOCK_LEVEL_META: Record<string, { label: string; badgeClass: string }> = {
  INFRA_CONTAINER: { label: '基础设施 / 容器故障', badgeClass: 'badge-danger' },
  CONFIG: { label: '配置错误定位', badgeClass: 'badge-warn' },
  CODE_LINE: { label: '精确代码行定位', badgeClass: 'badge-info' },
  RESOURCE: { label: '资源瓶颈定位', badgeClass: 'badge-warn' },
  EXTERNAL_DEP: { label: '外部依赖故障', badgeClass: 'badge-danger' },
  INCONCLUSIVE: { label: '证据待补全', badgeClass: 'badge-neutral' },
};

const CONFIDENCE_META: Record<string, { label: string; badgeClass: string }> = {
  HIGH: { label: '高置信度', badgeClass: 'badge-ok' },
  MEDIUM: { label: '中置信度', badgeClass: 'badge-warn' },
  LOW: { label: '低置信度', badgeClass: 'badge-neutral' },
};

const ACTION_TYPE_LABEL: Record<string, string> = {
  HITL_CONTAINER_START: 'HITL 容器恢复',
  HITL_REMOTE_WEBHOOK: 'HITL 远端自愈 Webhook',
  CODE_FIX: '代码修复建议（只读不改盘）',
  CONFIG_FIX: '配置修正建议（只读不改盘）',
  MANUAL_CHECK: '人工核查建议',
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
      const title = String(payload.topHitTitle ?? payload.title ?? '运维排查手册');
      const latency = payload.latencyMs ? `（检索耗时 ${String(payload.latencyMs)}ms）` : '';
      return {
        title: '知识库匹配 SOP 手册',
        accent: 'accent-violet',
        body: `命中历史排障文档：《${title}》${latency}，将严格按手册步骤取证。`,
      };
    }
    case 'thought':
      return {
        title: 'AI 排查思路',
        accent: 'accent-violet',
        body: String(payload.thought ?? ''),
      };
    case 'tool_call': {
      const toolName = String(payload.toolName ?? '');
      const desc = TOOL_DESC[toolName] ?? `执行只读探针 ${toolName}`;
      return {
        title: `调用只读探针：${desc}`,
        accent: 'accent-blue',
        body: `向目标环境只读查询实时现场数据（工具：${toolName}），不会修改任何业务数据。`,
      };
    }
    case 'tool_result': {
      const toolName = String(payload.toolName ?? '');
      const evId = typeof payload.evidenceId === 'string' ? payload.evidenceId : '';
      const desc = TOOL_DESC[toolName] ?? toolName;
      return {
        title: `已采集现场证据：${desc}`,
        accent: 'accent-cyan',
        tag: evId || undefined,
        body: `探针返回真实运行指标并登记为证据 ${evId || ''}，后续根因结论必须引用此证据，禁止模型凭空编造。`,
      };
    }
    case 'rca_report':
      return {
        title: '输出根因分析结论 (RCA)',
        accent: 'accent-emerald',
        body: String(payload.summary ?? ''),
      };
    case 'hitl_card': {
      const toolName = String(payload.toolName ?? '');
      return {
        title: '命中高危操作闸门，暂停等待人工确认',
        accent: 'accent-amber',
        body: `AI 建议执行「${TOOL_DESC[toolName] ?? toolName}」。出于安全零信任原则，系统已暂停自动执行，请在上方审批卡片中确认或驳回。`,
      };
    }
    case 'verify_result':
      return {
        title: '自动回归复查通过',
        accent: 'accent-emerald',
        body: String(payload.detail ?? '修复执行后，复查探针确认系统指标已恢复正常。'),
      };
    case 'error':
      return {
        title: '排障过程中遇到异常',
        accent: 'accent-rose',
        body: String(payload.message ?? payload.error ?? '请展开下方原始数据查看详情。'),
      };
    case 'done':
      return {
        title: '本次排障闭环结束',
        accent: 'accent-emerald',
        body: '工单已落终态并自动释放告警去重指纹，若未来再次出现同类故障可正常重新建单。',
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
              <span className="badge badge-warn">熔断规则兜底</span>
            )}
          </div>
          <div className="ticket-sub">
            工单号 <span className="mono">{ticket.ticketNo}</span> · 服务 <strong>{ticket.serviceName}</strong> · 合并{' '}
            {ticket.alertCount} 条同类告警
          </div>
        </div>

        <button
          type="button"
          className="btn btn-sm"
          disabled={replaying || events.length < 2}
          onClick={onSimulateDisconnectReplay}
          title="测试网络断开重连后，是否会自动补发漏掉的排障消息（SSE Last-Event-ID）"
        >
          <WifiOff size={13} aria-hidden="true" /> {replaying ? '正在补发...' : '测试断线自动补发'}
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
            <Bot size={15} aria-hidden="true" /> 排障全过程 ({events.length} 步)
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={activeTab === 'summary'}
            className={`tab-btn ${activeTab === 'summary' ? 'active' : ''}`}
            onClick={() => setActiveTab('summary')}
          >
            <ClipboardCheck size={15} aria-hidden="true" /> 根因结论与证据 ({evidenceList.length})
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
            <section className="verdict-card" aria-label="故障锁定结论卡">
              <div className="timeline-head" style={{ flexWrap: 'wrap' }}>
                <span className="timeline-label" style={{ fontSize: 14, color: '#ecfeff' }}>
                  <Crosshair size={16} color="#22d3ee" aria-hidden="true" />
                  故障锁定结论卡（RcaVerdict）
                </span>
                <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                  <span className={`badge ${levelMeta.badgeClass}`}>{levelMeta.label}</span>
                  <span className={`badge ${confMeta.badgeClass}`}>{confMeta.label}</span>
                  {ticket.diagnosisMode === 'RULE_DEGRADED' && (
                    <span className="badge badge-warn">规则引擎降级锁定</span>
                  )}
                </div>
              </div>

              <div className="verdict-primary-box">
                <div className="verdict-row-label">一级根因锁定对象</div>
                <div className="mono verdict-target">{verdict.primaryRootCause.target}</div>
                <div className="timeline-body" style={{ color: '#f1f5f9', marginTop: 4 }}>
                  {verdict.primaryRootCause.summary}
                </div>

                {evIds.length > 0 && (
                  <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap', marginTop: 8 }}>
                    <span className="ticket-sub">证据锚点（点击展开）：</span>
                    {evIds.map((evId) => {
                      const active = expandedEvId === evId;
                      return (
                        <button
                          key={evId}
                          type="button"
                          className={`badge ${active ? 'badge-ok' : 'badge-info'} verdict-ev-btn`}
                          onClick={() => setExpandedEvId(active ? null : evId)}
                        >
                          [{evId}] {active ? '收起' : '查看证据'}
                        </button>
                      );
                    })}
                  </div>
                )}

                {expandedEvId && (
                  <div className="verdict-ev-drawer">
                    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 6 }}>
                      <span className="mono" style={{ fontSize: 11.5, color: '#67e8f9' }}>
                        [{expandedEvId}] {expandedEv ? (TOOL_DESC[expandedEv.toolName] ?? expandedEv.toolName) : '实时证据'}
                      </span>
                      <button type="button" className="btn btn-sm" onClick={() => setExpandedEvId(null)}>
                        收起
                      </button>
                    </div>
                    <pre className="code-block" style={{ maxHeight: 220, fontSize: 11.5 }}>
                      {expandedEv
                        ? JSON.stringify(expandedEv.result, null, 2)
                        : '证据正在写入台账，请稍候或在「根因结论与证据」页签查看。'}
                    </pre>
                  </div>
                )}
              </div>

              {verdict.cascadingImpacts && verdict.cascadingImpacts.length > 0 && (
                <div className="verdict-cascading-box">
                  <div className="verdict-row-label" style={{ color: '#fde68a', display: 'flex', alignItems: 'center', gap: 5 }}>
                    <AlertTriangle size={12} aria-hidden="true" /> 连带受影响节点（{verdict.cascadingImpacts.length} 项 · 非一级根因）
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
                      {verdict.codeOrConfigLocation.file || '配置/源码定位'}
                      {verdict.codeOrConfigLocation.line ? `:${verdict.codeOrConfigLocation.line}` : ''}
                    </span>
                    <span className="badge badge-neutral">
                      {verdict.codeOrConfigLocation.language} · 只读脱敏窗口 (±25 行)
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
                  需要你人工确认：AI 申请执行高危修复操作
                </span>
                <span className="badge badge-warn">
                  <Lock size={11} aria-hidden="true" /> 参数已在后端锁死，防篡改
                </span>
              </div>

              <div className="timeline-body" style={{ color: '#f1f5f9' }}>
                <strong>拟执行动作：</strong>
                {actionDesc}（<code className="mono">{action.toolName}</code>）
                <br />
                <span style={{ color: '#cbd5e1', fontSize: 12.5 }}>
                  点击「批准」后，后端会直接读取数据库中锁定的参数执行修复，并由复查 Agent 自动确认故障是否真正消除。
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
                    <XCircle size={14} aria-hidden="true" /> {hitlBusy ? '提交中...' : '驳回并关单'}
                  </button>
                  <button
                    type="button"
                    className="btn btn-emerald"
                    disabled={hitlBusy}
                    onClick={() => onHitlDecision(ticket.id, action.id, 'APPROVE', reason, operator)}
                  >
                    <CheckCircle2 size={14} aria-hidden="true" /> {hitlBusy ? '执行复查中...' : '批准执行并自动复查'}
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
                  <summary>查看底层原始数据（事件 #{ev.id} · {ev.agentName || 'System'}）</summary>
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
          <summary>查看工单底层技术状态（TraceID / 乐观锁 / 断线续传位点）</summary>
          <div className="disclosure-body mono" style={{ fontSize: 12, color: '#94a3b8', display: 'flex', flexDirection: 'column', gap: 4 }}>
            <div>TraceID：{ticket.traceId || '-'}</div>
            <div>数据库乐观锁版本：v{ticket.version} · 去重指纹：{ticket.activeFingerprint ? '活跃锁定中' : '已置 NULL 释放'}</div>
            <div>SSE 断线重连游标（Last-Event-ID）：{lastEventId}</div>
          </div>
        </details>
      </div>
    </section>
  );
}
