import { Alert, Button, Input, Modal, Spin, Tabs } from 'antd';
import {
  AlertTriangle,
  Bot,
  Check,
  CheckCircle2,
  ClipboardCheck,
  Code2,
  Copy,
  Crosshair,
  Download,
  FileText,
  History,
  Layers,
  Lock,
  Send,
  ShieldCheck,
  WifiOff,
  XCircle,
} from 'lucide-react';
import { Fragment, useCallback, useEffect, useId, useMemo, useState, type CSSProperties } from 'react';
import { liveApi, type UserRole } from '../api/opspilotApi';
import { ActionItemsPanel } from './ActionItemsPanel';
import { downloadTextFile, exportTicketReport } from '../utils/report';
import { findSimilarTicketsLocal } from '../utils/similarTickets';
import { buildTicketGroupingLocal, formatGroupingTime } from '../utils/ticketGrouping';
import type {
  EvidenceChangeView,
  EvidenceEntry,
  EvidenceSignalView,
  OpsTicket,
  OpsTicketAction,
  OpsTicketEvent,
  PostmortemReport,
  RcaVerdict,
  SimilarTicketView,
  TicketGroupingView,
} from '../types/opspilot';
import { AnimatedNumber } from './AnimatedNumber';
import { JsonTerminalBlock } from './JsonTerminalBlock';
import { formatStatusLabel, getStatusVisual } from './TicketQueuePanel';
import { DashboardEmptyState, TimelineSkeleton } from './UiStates';

interface AgentTimelineStageProps {
  ticket: OpsTicket | null;
  events: OpsTicketEvent[];
  actions: OpsTicketAction[];
  allTickets?: OpsTicket[];
  mode?: 'live' | 'demo';
  userRole?: UserRole | null;
  /** 当前工单是否确实存在于真实后端队列（防 Demo -> Live 切换瞬间用演示号请求 /api/evidence） */
  isLiveTicket?: boolean;
  loading?: boolean;
  replaying: boolean;
  hitlBusy: boolean;
  onSimulateDisconnectReplay: () => void;
  onSelectTicketNo?: (ticketNo: string) => void;
  onHitlDecision: (
    ticketId: number,
    actionId: string,
    decision: 'APPROVE' | 'REJECT',
    reason: string,
    operator: string,
  ) => void;
}

const PIPELINE_STEPS = [
  { key: 'PENDING', label: '发现故障' },
  { key: 'INVESTIGATING', label: '自动找原因' },
  { key: 'PENDING_APPROVAL', label: '等你确认' },
  { key: 'VERIFYING', label: '检查是否修好' },
  { key: 'RESOLVED', label: '已解决' },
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
  INFRA_CONTAINER: { label: '底层服务 / 容器停了 (INFRA_CONTAINER)', badgeClass: 'ops-badge-danger' },
  CONFIG: { label: '配置文件有误 (CONFIG)', badgeClass: 'ops-badge-warn' },
  CODE_LINE: { label: '具体某行代码报错 (CODE_LINE)', badgeClass: 'ops-badge-volt' },
  RESOURCE: { label: '内存 / 连接数不够 (RESOURCE)', badgeClass: 'ops-badge-warn' },
  EXTERNAL_DEP: { label: '外部服务连不上 (EXTERNAL_DEP)', badgeClass: 'ops-badge-danger' },
  INCONCLUSIVE: { label: '暂未发现明显硬故障 (INCONCLUSIVE)', badgeClass: 'ops-badge-neutral' },
};

const CONFIDENCE_META: Record<string, { label: string; badgeClass: string }> = {
  HIGH: { label: '非常确定 (HIGH)', badgeClass: 'ops-badge-ok' },
  MEDIUM: { label: '大概率是它 (MEDIUM)', badgeClass: 'ops-badge-warn' },
  LOW: { label: '待进一步确认 (LOW)', badgeClass: 'ops-badge-neutral' },
};

const ACTION_TYPE_LABEL: Record<string, string> = {
  HITL_CONTAINER_START: '建议启动容器（需你确认）',
  HITL_REMOTE_WEBHOOK: '建议触发服务器恢复接口（需你确认）',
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

function getStreamProgressPct(status: string): number {
  switch (status) {
    case 'PENDING':
      return 20;
    case 'INVESTIGATING':
      return 48;
    case 'PENDING_APPROVAL':
      return 66;
    case 'EXECUTING':
      return 80;
    case 'VERIFYING':
      return 90;
    case 'RESOLVED':
    case 'DEGRADED_DONE':
    case 'REJECTED':
    case 'TIMEOUT_CLOSED':
    case 'FAILED':
    case 'EXEC_FAILED':
    case 'MANUAL_REQUIRED':
      return 100;
    default:
      return 30;
  }
}

function describeEvent(ev: OpsTicketEvent, payload: Record<string, unknown>): {
  category: string;
  title: string;
  nodeClass: string;
  body: string;
  evidenceId?: string;
} {
  switch (ev.eventType) {
    case 'state_change': {
      const toInfo = formatStatusLabel(String(payload.to ?? ''));
      const reason = payload.reason ? `：${String(payload.reason)}` : '';
      return {
        category: '状态变化',
        title: `状态推进 → ${toInfo.text}`,
        nodeClass: 'node-state',
        body: `工单进入「${toInfo.text}」阶段${reason}`,
      };
    }
    case 'rag_hit': {
      const title = String(payload.topHitTitle ?? payload.title ?? '排障经验手册');
      const latency = payload.latencyMs ? `（用时 ${String(payload.latencyMs)}ms）` : '';
      const degraded = payload.degradedEmbedding === true;
      return {
        category: degraded ? '经验手册（兜底）' : '经验手册',
        title: degraded
          ? '命中排障经验手册（兜底匹配，仅供参考）'
          : '命中排障经验手册',
        nodeClass: 'node-thought',
        body: degraded
          ? `匹配到经验手册《${title}》${latency}；当前未配置真实 Embedding Key，仅作排查路径参考。`
          : `匹配到经验手册《${title}》${latency}，将对照手册步骤逐项核查。`,
      };
    }
    case 'thought':
      return {
        category: 'AI 分析',
        title: 'AI 分析推理',
        nodeClass: 'node-thought',
        body: String(payload.thought ?? payload.hypothesis ?? ''),
      };
    case 'tool_call': {
      const toolName = String(payload.toolName ?? '');
      const desc = TOOL_DESC[toolName] ?? `检查项目数据（${toolName}）`;
      return {
        category: '查现场',
        title: `${desc} · ${toolName}`,
        nodeClass: 'node-tool',
        body: '只读检查采集运行状态，不修改任何线上数据。',
      };
    }
    case 'tool_result': {
      const toolName = String(payload.toolName ?? '');
      const evId = typeof payload.evidenceId === 'string' ? payload.evidenceId : '';
      const desc = TOOL_DESC[toolName] ?? toolName;
      return {
        category: '现场依据',
        title: `查到线索：${desc} (证据台账入账)`,
        nodeClass: 'node-evidence',
        evidenceId: evId || undefined,
        body: `已把真实查到的数据记为「${evId || '现场依据'}」（EvidenceLedger），后续结论须以此为准，防止幻觉推断。`,
      };
    }
    case 'rca_report':
      return {
        category: '诊断报告',
        title: '生成故障诊断结论',
        nodeClass: 'node-mint',
        body: String(payload.summary ?? ''),
      };
    case 'hitl_card': {
      const toolName = String(payload.toolName ?? '');
      return {
        category: '等你确认',
        title: '高危操作拦截，等待人工授权',
        nodeClass: 'node-amber',
        body: `AI 建议执行「${TOOL_DESC[toolName] ?? toolName}」。遵循零信任原则，平台已锁定参数并等待上方审批决策。`,
      };
    }
    case 'verify_result':
      return {
        category: '复查',
        title: '修复后回归复查结果',
        nodeClass: 'node-mint',
        body: String(payload.summary ?? payload.detail ?? '修复后再次检查，系统已恢复正常。'),
      };
    case 'error':
      return {
        category: 'ERROR',
        title: '排查遇到异常',
        nodeClass: 'node-flame',
        body: String(payload.message ?? payload.error ?? '可展开下方原始记录查看详情。'),
      };
    case 'done':
      return {
        category: '已完成',
        title: '本次排查已闭环结束',
        nodeClass: 'node-mint',
        body: '本次故障处理完毕，后续如再次触发同类问题将自动重新建单记录。',
      };
    default:
      return {
        category: String(ev.eventType).toUpperCase(),
        title: String(ev.eventType),
        nodeClass: 'node-state',
        body: '收到排障事件，可展开下方原始记录查看。',
      };
  }
}

function renderInlineEvidenceChips(
  line: string,
  onJumpEvidence: (evId: string) => void,
) {
  const parts = line.split(/(\[EV-\d+\])/g);
  return parts.map((part, idx) => {
    const match = /^\[(EV-\d+)\]$/.exec(part);
    if (match) {
      const evId = match[1];
      return (
        <button
          key={`${evId}-${idx}`}
          type="button"
          className="ops-ev-chip"
          onClick={() => onJumpEvidence(evId)}
          title={`跳转到证据 ${evId}`}
        >
          {evId}
        </button>
      );
    }
    return <Fragment key={idx}>{part}</Fragment>;
  });
}

function renderDiagnosisLines(
  text: string,
  onJumpEvidence: (evId: string) => void,
) {
  const lines = text.split('\n');
  return lines.map((line, i) => {
    const trimmed = line.trimStart();
    if (trimmed.startsWith('- ')) {
      const content = trimmed.slice(2);
      return (
        <div key={i} className="flex items-start gap-2.5 pl-1">
          <span
            className="w-1.5 h-1.5 rounded-[1px] bg-volt mt-[9px] shrink-0"
            aria-hidden="true"
          />
          <span className="flex-1">{renderInlineEvidenceChips(content, onJumpEvidence)}</span>
        </div>
      );
    }
    return (
      <div key={i}>
        {renderInlineEvidenceChips(line, onJumpEvidence)}
      </div>
    );
  });
}

export function AgentTimelineStage({
  ticket,
  events,
  actions,
  allTickets = [],
  mode = 'demo',
  userRole = null,
  isLiveTicket,
  loading = false,
  replaying,
  hitlBusy,
  onSimulateDisconnectReplay,
  onSelectTicketNo,
  onHitlDecision,
}: AgentTimelineStageProps) {
  const [activeTab, setActiveTab] = useState<'stream' | 'summary'>('stream');
  const [operator, setOperator] = useState('oncall-sre');
  const [reason, setReason] = useState('');
  const [expandedEvId, setExpandedEvId] = useState<string | null>(null);
  const [highlightedEvId, setHighlightedEvId] = useState<string | null>(null);
  const [copiedTicketNo, setCopiedTicketNo] = useState(false);
  const [linkedSignals, setLinkedSignals] = useState<EvidenceSignalView[]>([]);
  const [recentChanges, setRecentChanges] = useState<EvidenceChangeView[]>([]);
  const [signalsLoading, setSignalsLoading] = useState(false);
  const [similarTickets, setSimilarTickets] = useState<SimilarTicketView[]>([]);
  const [similarLoading, setSimilarLoading] = useState(false);
  const [similarError, setSimilarError] = useState(false);
  const [groupingInfo, setGroupingInfo] = useState<TicketGroupingView | null>(null);
  const [groupingLoading, setGroupingLoading] = useState(false);
  const [groupingError, setGroupingError] = useState(false);
  const [postmortemOpen, setPostmortemOpen] = useState(false);
  const [postmortemLoading, setPostmortemLoading] = useState(false);
  const [postmortemReport, setPostmortemReport] = useState<PostmortemReport | null>(null);
  const [postmortemMsg, setPostmortemMsg] = useState<string | null>(null);
  const [postmortemErr, setPostmortemErr] = useState<string | null>(null);
  const [postmortemPushing, setPostmortemPushing] = useState(false);
  const formIdPrefix = useId();

  const handleOpenPostmortem = useCallback(async () => {
    if (!ticket?.ticketNo || mode !== 'live') return;
    setPostmortemOpen(true);
    setPostmortemLoading(true);
    setPostmortemMsg(null);
    setPostmortemErr(null);
    try {
      const report = await liveApi.getTicketPostmortem(ticket.ticketNo);
      setPostmortemReport(report);
    } catch (e) {
      setPostmortemErr(e instanceof Error ? e.message : '生成复盘报告失败');
      setPostmortemReport(null);
    } finally {
      setPostmortemLoading(false);
    }
  }, [ticket?.ticketNo, mode, isLiveTicket]);

  useEffect(() => {
    const canQueryLive = mode === 'live' && (isLiveTicket ?? true) && Boolean(ticket?.ticketNo);
    if (!canQueryLive || !ticket?.ticketNo) {
      setLinkedSignals([]);
      setRecentChanges([]);
      return;
    }
    let cancelled = false;
    setSignalsLoading(true);
    liveApi
      .getTicketEvidence(ticket.ticketNo)
      .then((bundle) => {
        if (!cancelled) {
          setLinkedSignals(Array.isArray(bundle.signals) ? bundle.signals : []);
          setRecentChanges(Array.isArray(bundle.recentChanges) ? bundle.recentChanges : []);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setLinkedSignals([]);
          setRecentChanges([]);
        }
      })
      .finally(() => {
        if (!cancelled) {
          setSignalsLoading(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [mode, isLiveTicket, ticket?.ticketNo, ticket?.status]);

  useEffect(() => {
    if (!ticket) {
      setSimilarTickets([]);
      setSimilarLoading(false);
      setSimilarError(false);
      return;
    }
    if (mode !== 'live') {
      setSimilarLoading(false);
      setSimilarError(false);
      setSimilarTickets(findSimilarTicketsLocal(ticket, allTickets, 5));
      return;
    }
    if (!(isLiveTicket ?? true)) {
      setSimilarLoading(false);
      setSimilarError(false);
      setSimilarTickets([]);
      return;
    }
    let cancelled = false;
    setSimilarLoading(true);
    setSimilarError(false);
    liveApi
      .getSimilarTickets(ticket.ticketNo, 5)
      .then((list) => {
        if (!cancelled) {
          setSimilarTickets(Array.isArray(list) ? list : []);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setSimilarTickets([]);
          setSimilarError(true);
        }
      })
      .finally(() => {
        if (!cancelled) {
          setSimilarLoading(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [mode, isLiveTicket, ticket?.ticketNo, ticket?.status, allTickets]);

  useEffect(() => {
    if (!ticket) {
      setGroupingInfo(null);
      setGroupingLoading(false);
      setGroupingError(false);
      return;
    }
    if (mode !== 'live') {
      setGroupingLoading(false);
      setGroupingError(false);
      setGroupingInfo(buildTicketGroupingLocal(ticket));
      return;
    }
    if (!(isLiveTicket ?? true)) {
      setGroupingLoading(false);
      setGroupingError(false);
      setGroupingInfo(null);
      return;
    }
    let cancelled = false;
    setGroupingLoading(true);
    setGroupingError(false);
    liveApi
      .getTicketGrouping(ticket.ticketNo)
      .then((info) => {
        if (!cancelled) {
          setGroupingInfo(info ?? null);
        }
      })
      .catch(() => {
        if (!cancelled) {
          setGroupingInfo(null);
          setGroupingError(true);
        }
      })
      .finally(() => {
        if (!cancelled) {
          setGroupingLoading(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [
    mode,
    isLiveTicket,
    ticket?.ticketNo,
    ticket?.status,
    ticket?.alertCount,
    ticket?.createTime,
    ticket?.lastFiredAt,
    ticket?.updateTime,
    ticket?.activeFingerprint,
  ]);

  const evidenceList = useMemo<EvidenceEntry[]>(() => {
    if (!ticket?.evidenceSnapshot) return [];
    try {
      const parsed = JSON.parse(ticket.evidenceSnapshot) as EvidenceEntry[];
      return Array.isArray(parsed) ? parsed : [];
    } catch {
      return [];
    }
  }, [ticket?.evidenceSnapshot]);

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

  const handleJumpToEvidence = useCallback((evId: string) => {
    setActiveTab('summary');
    setHighlightedEvId(evId);
    window.setTimeout(() => {
      const el = document.getElementById(`evidence-${evId}`);
      if (el) {
        el.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
      }
    }, 60);
    window.setTimeout(() => {
      setHighlightedEvId((prev) => (prev === evId ? null : prev));
    }, 2200);
  }, []);

  const handleCopyTicketNo = async (no: string) => {
    try {
      await navigator.clipboard.writeText(no);
      setCopiedTicketNo(true);
      window.setTimeout(() => setCopiedTicketNo(false), 1800);
    } catch {
      // ignore
    }
  };

  if (loading && !ticket) {
    return (
      <section className="ops-panel p-5" aria-label="工单排障详情加载中">
        <TimelineSkeleton count={3} />
      </section>
    );
  }

  if (!ticket) {
    return (
      <section className="ops-panel justify-center" aria-label="工单排障详情空状态">
        <DashboardEmptyState
          title="尚未选择故障工单"
          description="请在左侧队列选择一条故障记录，或点击右上角「模拟一次故障」观看 AI 自动取证与排障过程。"
        />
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
  const statusVisual = getStatusVisual(ticket.status);
  const isInvestigatingActive =
    ticket.status === 'INVESTIGATING' || ticket.status === 'EXECUTING' || ticket.status === 'VERIFYING';
  const isInvestigatingEmpty =
    events.length === 0 && (ticket.status === 'PENDING' || ticket.status === 'INVESTIGATING');
  const progressPct = getStreamProgressPct(ticket.status);

  return (
    <section
      className={`ops-panel ${ticket.status === 'PENDING_APPROVAL' ? 'ops-panel-amber-top' : ''}`}
      aria-label="工单排障详情"
    >
      {/* 事故头 */}
      <div className="ops-incident-head">
        <div className="flex flex-col gap-1.5 min-w-0 flex-1">
          <div className="flex items-center gap-2 flex-wrap">
            {(mode === 'demo' || ticket.isDemo) && (
              <span className="ops-badge ops-badge-warn" data-testid="detail-demo-badge">
                演示样本
              </span>
            )}
            <span className={`ops-badge ${statusInfo.badgeClass}`}>
              <span className={`ops-dot ${statusVisual.dotClass}`} aria-hidden="true" />
              <span>{statusInfo.text}</span>
            </span>
            {ticket.diagnosisMode === 'RULE_DEGRADED' && (
              <span
                className="ops-badge ops-badge-warn"
                title="未配置 AI Key 或模型暂不可用时自动用规则兜底；桌面端可在右上角「设置 → AI 模型设置」填入 Key"
              >
                备用规则兜底 · 可在设置填 AI Key
              </span>
            )}
          </div>

          <h2 className="m-0 ops-display text-[17px] font-semibold text-ink-1 leading-snug ops-line-clamp-2">
            {ticketTitle}
          </h2>

          <div className="ops-mono text-[11.5px] text-ink-3 flex items-center gap-2 flex-wrap">
            <button
              type="button"
              onClick={() => handleCopyTicketNo(ticket.ticketNo)}
              title="点击复制工单编号"
              className="inline-flex items-center gap-1 border-0 bg-transparent p-0 text-ink-2 hover:text-volt cursor-pointer ops-mono text-[11.5px] transition-colors"
            >
              <span>编号 {ticket.ticketNo}</span>
              {copiedTicketNo ? (
                <Check size={11} className="text-mint" aria-hidden="true" />
              ) : (
                <Copy size={11} className="text-ink-4" aria-hidden="true" />
              )}
            </button>
            <span className="text-ink-4" aria-hidden="true">·</span>
            <span>
              对象 <span className="text-ink-2">{ticket.serviceName}</span>
            </span>
            <span className="text-ink-4" aria-hidden="true">·</span>
            <span>合并 {ticket.alertCount} 条</span>
          </div>
        </div>

        <div className="flex items-center gap-2 shrink-0">
          <button
            type="button"
            className="ops-btn-ghost shrink-0"
            disabled={events.length === 0 && actions.length === 0 && !ticket.rcaSummary && !ticket.rcaVerdictJson}
            onClick={() => exportTicketReport(ticket, events, actions)}
            aria-label="导出排障报告 (Markdown)"
            title="把当前工单的诊断结论、排障时间线与审批记录导出为 Markdown 报告"
          >
            <Download size={13} aria-hidden="true" />
            <span>导出报告</span>
          </button>

          {mode === 'live' && (
            <button
              type="button"
              className="ops-btn-ghost shrink-0"
              onClick={() => void handleOpenPostmortem()}
              aria-label="一键复盘报告 (Postmortem)"
              title="生成过证据防线校验的复盘报告，支持下载 Markdown 或推送至 IM 渠道"
            >
              <FileText size={13} aria-hidden="true" />
              <span>一键复盘</span>
            </button>
          )}

          <button
            type="button"
            className="ops-btn-ghost shrink-0"
            disabled={events.length < 2 || replaying}
            onClick={onSimulateDisconnectReplay}
            aria-label="测试断网续传 (SSE)"
            title="测试网络断开重连后，是否会自动补齐漏掉的排查消息（SSE Last-Event-ID 断线续传）"
          >
            <WifiOff size={13} aria-hidden="true" />
            <span>{replaying ? '正在补发...' : '测试断网续传 (SSE)'}</span>
          </button>
        </div>
      </div>

      {/* 5 阶段线性轨道 */}
      <div className="ops-stage-track ops-no-scrollbar" aria-label="排障进度条">
        <ol className="ops-stage-list">
          {PIPELINE_STEPS.map((step, index) => {
            const isDone =
              ticket.status === 'RESOLVED' ||
              ticket.status === 'DEGRADED_DONE' ||
              (currentIdx > -1 && index < currentIdx) ||
              (ticket.status === 'EXECUTING' && index <= 2);
            const isCurrent =
              ticket.status === step.key || (ticket.status === 'EXECUTING' && step.key === 'PENDING_APPROVAL');

            return (
              <li
                key={step.key}
                className={`ops-stage-step ${isCurrent ? 'current' : isDone ? 'done' : ''}`}
                aria-current={isCurrent ? 'step' : undefined}
              >
                <span
                  className={`ops-stage-dot ${isCurrent ? 'current' : isDone ? 'done' : ''}`}
                  aria-hidden="true"
                />
                <span className="ops-stage-label">{step.label}</span>
              </li>
            );
          })}
        </ol>
      </div>

      {/* 页签切换 */}
      <div className="ops-tabs-strip px-4 border-b border-line-1 bg-surface shrink-0">
        <Tabs
          size="small"
          activeKey={activeTab}
          onChange={(k) => setActiveTab(k as 'stream' | 'summary')}
          items={[
            {
              key: 'stream',
              label: (
                <span className="inline-flex items-center gap-1.5 text-[13px]">
                  <Bot size={14} aria-hidden="true" />
                  <span>排查全过程</span>
                  <span className="ops-mono text-[11px] text-ink-3">({events.length})</span>
                </span>
              ),
            },
            {
              key: 'summary',
              label: (
                <span className="inline-flex items-center gap-1.5 text-[13px]">
                  <ClipboardCheck size={14} aria-hidden="true" />
                  <span>诊断报告与依据</span>
                  <span className="ops-mono text-[11px] text-ink-3">({evidenceList.length})</span>
                </span>
              ),
            },
          ]}
        />
      </div>

      {/* 流顶部 2px 实时进度条（仅运行中显示，避免与页签指示线重叠） */}
      {(ticket.status === 'PENDING' ||
        ticket.status === 'INVESTIGATING' ||
        ticket.status === 'EXECUTING' ||
        ticket.status === 'VERIFYING') && (
        <div className="ops-stream-progress" aria-hidden="true">
          <div className="ops-stream-progress-fill" style={{ inlineSize: `${progressPct}%` }} />
        </div>
      )}

      {/* 内容流区域 */}
      <div className="ops-stream-body scroller">
        {/* HITL 人工审批高光卡片（PENDING_APPROVAL 时 sticky 在流顶部） */}
        {waitingActions.map((action) => {
          const operatorInputId = `${formIdPrefix}-op-${action.id}`;
          const reasonInputId = `${formIdPrefix}-reason-${action.id}`;
          const actionDesc = TOOL_DESC[action.toolName] ?? action.toolName;
          return (
            <section
              key={action.id}
              className="ops-hitl-card"
              aria-label="人工授权审批"
            >
              <div className="ops-hitl-stripe" aria-hidden="true" />
              <div className="ops-hitl-inner">
                <div className="flex items-center justify-between gap-2 flex-wrap">
                  <span className="text-[12px] font-medium text-amber inline-flex items-center gap-2">
                    <span className="ops-hitl-beacon" aria-hidden="true" />
                    人工授权确认 · 等待执行
                  </span>
                  <span className="ops-badge ops-badge-warn ops-mono text-[10.5px]">
                    <Lock size={11} aria-hidden="true" />
                    <span>ZERO-TRUST</span>
                  </span>
                </div>

                <div className="flex flex-col gap-1">
                  <div className="flex items-center gap-2 flex-wrap">
                    <h3 className="m-0 ops-display text-[18px] font-semibold text-ink-1 leading-snug">
                      {actionDesc}
                    </h3>
                    <code className="ops-mono-chip">{action.toolName}</code>
                  </div>
                  <p className="m-0 text-[12.5px] text-ink-3 leading-relaxed">
                    同意后系统将严格按后端锁定参数执行修复，并由 VerifierAgent 自动复查确认故障消除。
                  </p>
                </div>

                <details className="ops-disclosure">
                  <summary className="ops-mono text-[11px]">
                    查看后端锁定参数 · actionId: {action.id}
                  </summary>
                  <div className="ops-disclosure-body">
                    <JsonTerminalBlock
                      data={action.toolParamsJson}
                      maxHeight={200}
                      label="复制锁定参数"
                    />
                  </div>
                </details>

                <div className="grid grid-cols-1 md:grid-cols-3 gap-3 items-end">
                  <div className="ops-field">
                    <label htmlFor={operatorInputId} className="ops-field-label">
                      审批人
                    </label>
                    <Input
                      id={operatorInputId}
                      className="ops-mono"
                      value={operator}
                      onChange={(e) => setOperator(e.target.value)}
                      disabled={hitlBusy}
                      placeholder="oncall-sre"
                    />
                  </div>
                  <div className="ops-field md:col-span-2">
                    <label htmlFor={reasonInputId} className="ops-field-label">
                      审批备注（选填，写入审计日志）
                    </label>
                    <Input
                      id={reasonInputId}
                      value={reason}
                      onChange={(e) => setReason(e.target.value)}
                      disabled={hitlBusy}
                      placeholder="例如：已核对慢 SQL 证据，同意终止该会话"
                    />
                  </div>
                </div>

                <div className="flex flex-col-reverse sm:flex-row sm:items-center sm:justify-end gap-2.5 pt-1">
                  <button
                    type="button"
                    className="ops-btn-ghost ops-btn-ghost-danger w-full sm:w-auto"
                    disabled={hitlBusy}
                    onClick={() => onHitlDecision(ticket.id, action.id, 'REJECT', reason, operator)}
                  >
                    <XCircle size={14} aria-hidden="true" />
                    <span>{hitlBusy ? '提交中...' : '不同意，关闭'}</span>
                  </button>
                  <button
                    type="button"
                    className="ops-btn-volt ops-cta-pulse w-full sm:w-auto"
                    disabled={hitlBusy}
                    onClick={() => onHitlDecision(ticket.id, action.id, 'APPROVE', reason, operator)}
                  >
                    <CheckCircle2 size={14} aria-hidden="true" />
                    <span>{hitlBusy ? '执行复查中...' : '同意执行并自动复查'}</span>
                  </button>
                </div>
              </div>
            </section>
          );
        })}

        {/* 结构化「故障锁定结论书（RcaVerdict）」 */}
        {verdict && (() => {
          const levelMeta = LOCK_LEVEL_META[verdict.lockLevel] ?? {
            label: verdict.lockLevel,
            badgeClass: 'ops-badge-volt',
          };
          const confMeta = CONFIDENCE_META[verdict.confidence] ?? {
            label: verdict.confidence,
            badgeClass: 'ops-badge-neutral',
          };
          const evIds = verdict.primaryRootCause?.evidenceIds ?? [];
          const expandedEv = expandedEvId ? evidenceById.get(expandedEvId) ?? null : null;

          return (
            <section className="ops-diagnosis-sheet" aria-label="诊断结论">
              <div className="flex items-center justify-between gap-3 flex-wrap">
                <div className="flex items-center gap-2">
                  <Crosshair size={15} className="text-volt shrink-0" aria-hidden="true" />
                  <span className="ops-eyebrow text-ink-2">诊断结论</span>
                </div>
                <div className="flex items-center gap-2 flex-wrap">
                  <span className={`ops-badge ${levelMeta.badgeClass}`}>{levelMeta.label}</span>
                  <span className={`ops-badge ${confMeta.badgeClass}`}>{confMeta.label}</span>
                </div>
              </div>

              <div className="flex flex-col gap-2 pl-3 border-l-2 border-volt">
                <div className="ops-eyebrow text-volt">最可能的原因</div>
                <div className="ops-mono text-[13.5px] font-semibold text-ink-1">
                  {verdict.primaryRootCause.target}
                </div>
                <div className="text-[13.5px] text-ink-2 leading-relaxed whitespace-pre-wrap">
                  {renderInlineEvidenceChips(verdict.primaryRootCause.summary, handleJumpToEvidence)}
                </div>

                {evIds.length > 0 && (
                  <div className="flex items-center gap-2 flex-wrap pt-1">
                    <span className="text-xs text-ink-3">排查依据 (点击展开)：</span>
                    {evIds.map((evId) => {
                      const active = expandedEvId === evId;
                      return (
                        <button
                          key={evId}
                          type="button"
                          className={`ops-ev-chip ${active ? '!bg-volt !text-volt-ink' : ''}`}
                          onClick={() => setExpandedEvId(active ? null : evId)}
                        >
                          {evId} {active ? '▲' : '▼'}
                        </button>
                      );
                    })}
                  </div>
                )}

                {expandedEvId && (
                  <div className="mt-1 flex flex-col gap-2">
                    <div className="flex items-center justify-between gap-2">
                      <span className="ops-mono text-[11.5px] text-volt">
                        依据 {expandedEvId} ·{' '}
                        {expandedEv ? (TOOL_DESC[expandedEv.toolName] ?? expandedEv.toolName) : '实时数据'}
                      </span>
                      <button
                        type="button"
                        className="ops-btn-text !min-h-[28px] !text-xs"
                        onClick={() => setExpandedEvId(null)}
                      >
                        收起
                      </button>
                    </div>
                    <JsonTerminalBlock
                      data={
                        expandedEv
                          ? expandedEv.result
                          : '数据正在整理中，请稍候或在「诊断报告与依据」页签查看。'
                      }
                      maxHeight={220}
                    />
                  </div>
                )}
              </div>

              <details className="ops-log-disclosure">
                <summary>展开详情（连累服务、代码位置、建议动作）</summary>
                <div className="flex flex-col gap-3 pt-2">
              {verdict.cascadingImpacts && verdict.cascadingImpacts.length > 0 && (
                <div className="pt-3 border-t border-line-1 flex flex-col gap-1.5">
                  <div className="text-xs font-semibold text-amber inline-flex items-center gap-1.5">
                    <AlertTriangle size={13} aria-hidden="true" />
                    被连累跟着报错的服务 ({verdict.cascadingImpacts.length} 个 · 源头修好即可恢复)
                  </div>
                  <ul className="m-0 pl-4 text-xs text-ink-2 leading-relaxed flex flex-col gap-1">
                    {verdict.cascadingImpacts.map((impact, idx) => (
                      <li key={idx}>{impact}</li>
                    ))}
                  </ul>
                </div>
              )}

              {verdict.codeOrConfigLocation &&
                (verdict.codeOrConfigLocation.file || verdict.codeOrConfigLocation.snippet) && (
                  <div className="pt-3 border-t border-line-1 flex flex-col gap-2">
                    <div className="flex items-center justify-between gap-2 flex-wrap">
                      <span className="ops-mono text-xs text-volt inline-flex items-center gap-1.5">
                        <Code2 size={13} aria-hidden="true" />
                        {verdict.codeOrConfigLocation.file || '出问题的代码/配置'}
                        {verdict.codeOrConfigLocation.line
                          ? `:${verdict.codeOrConfigLocation.line}`
                          : ''}
                      </span>
                      <span className="ops-mono-chip">
                        {verdict.codeOrConfigLocation.language} · 只读脱敏 ±25 行
                      </span>
                    </div>
                    {verdict.codeOrConfigLocation.snippet && (
                      <pre className="ops-code-block max-h-[240px]">
                        {verdict.codeOrConfigLocation.snippet}
                      </pre>
                    )}
                  </div>
                )}

              {verdict.recommendedAction && (
                <div className="pt-3 border-t border-line-1 flex items-start gap-3 flex-wrap sm:flex-nowrap">
                  <span className="ops-badge ops-badge-ok shrink-0">
                    {ACTION_TYPE_LABEL[verdict.recommendedAction.type] ?? verdict.recommendedAction.type}
                  </span>
                  <span className="text-xs text-ink-2 leading-relaxed">
                    {verdict.recommendedAction.summary}
                  </span>
                </div>
              )}
                  </div>
                </details>
            </section>
          );
        })()}

        {/* 已完成的审批记录 */}
        {completedActions.map((action) => (
          <div
            key={action.id}
            className="px-4 py-3 rounded-[10px] bg-surface-2 border border-line-1 flex flex-col gap-2"
          >
            <div className="flex items-center justify-between gap-2 flex-wrap">
              <span className="inline-flex items-center gap-2 text-[13px] font-semibold text-ink-1">
                <ShieldCheck size={15} className="text-mint shrink-0" aria-hidden="true" />
                <span>人工审批已完成：{TOOL_DESC[action.toolName] ?? action.toolName}</span>
              </span>
              <span
                className={`ops-badge ${
                  action.approvalStatus === 'EXECUTED' ? 'ops-badge-ok' : 'ops-badge-danger'
                }`}
              >
                {action.approvalStatus === 'EXECUTED' ? '已批准执行' : action.approvalStatus}
              </span>
            </div>
            <div className="ops-mono text-[11.5px] text-ink-3">审批人：{action.approver || '系统'}</div>
            {(action.executeResult || action.rejectReason) && (
              <details className="ops-log-disclosure">
                <summary>查看执行结果与审计详情</summary>
                <div className="mt-2">
                  <JsonTerminalBlock
                    data={action.executeResult || `驳回原因：${action.rejectReason}`}
                    maxHeight={180}
                  />
                </div>
              </details>
            )}
          </div>
        ))}

        {/* 加载 / 断线补发视觉状态 */}
        {(loading || replaying) && (
          <div className="flex flex-col gap-3">
            <div className="flex items-center gap-2 text-xs text-volt px-1 ops-mono">
              <Spin size="small" />
              <span>{replaying ? '正在模拟断网续传并补齐漏收事件...' : '正在同步实时排查时间线...'}</span>
            </div>
            <TimelineSkeleton count={2} />
          </div>
        )}

        {/* Tab 1: 任务日志竖向导轨时间线 */}
        {activeTab === 'stream' && !loading && (
          events.length === 0 ? (
            isInvestigatingEmpty ? (
              <div className="flex flex-col gap-3">
                <div className="flex items-center gap-2 text-xs text-volt px-1 ops-mono">
                  <Spin size="small" />
                  <span>AI 正在调用只读检查采集现场证据，请稍候...</span>
                </div>
                <TimelineSkeleton count={2} />
              </div>
            ) : (
              <DashboardEmptyState
                title="暂无排查时间线事件"
                description="工单尚未产生排查事件流，点击右上角刷新或等待实时 SSE 推送。"
              />
            )
          ) : (
            <div className="ops-log-rail" aria-label="任务日志时间线">
              {events.map((ev, idx) => {
                const payload = parseJsonSafe(ev.payloadJson);
                const info = describeEvent(ev, payload);
                const timeStr = new Date(ev.createTime).toLocaleTimeString('zh-CN', { hour12: false });
                const isLiveStep = isInvestigatingActive && idx === events.length - 1;

                return (
                  <article
                    key={ev.id}
                    className="ops-log-row"
                    style={{ '--i': Math.min(idx, 7) } as CSSProperties}
                  >
                    <div className="ops-log-time">{timeStr}</div>
                    <div className="ops-log-gutter" aria-hidden="true">
                      <span className={`ops-log-node ${info.nodeClass} ${isLiveStep ? 'active-live' : ''}`}>
                        <span className="ops-log-node-shape" />
                      </span>
                    </div>
                    <div className="ops-log-content">
                      <div className="flex items-center justify-between gap-2 flex-wrap">
                        <div className="flex items-center gap-2 flex-wrap min-w-0">
                          <span className="ops-eyebrow text-[10.5px]">{info.category}</span>
                          <span className="text-[13.5px] font-semibold text-ink-1 leading-snug">
                            {info.title}
                          </span>
                          {isLiveStep && (
                            <span className="ops-live-tag">
                              <span className="ops-live-tag-dot" aria-hidden="true" />
                              LIVE
                            </span>
                          )}
                          {info.evidenceId && (
                            <button
                              type="button"
                              className="ops-ev-chip"
                              onClick={() => handleJumpToEvidence(info.evidenceId!)}
                              title={`查看证据 ${info.evidenceId}`}
                            >
                              {info.evidenceId}
                            </button>
                          )}
                        </div>
                        <span className="sm:hidden ops-mono text-[11px] text-ink-4 shrink-0">
                          {timeStr}
                        </span>
                      </div>

                      {info.body &&
                        (info.body.length > 150 ? (
                          <details className="ops-log-disclosure">
                            <summary className="text-[13px] text-ink-2 leading-relaxed">
                              {info.body.slice(0, 80)}…（展开详情）
                            </summary>
                            <div className="mt-1.5 text-[13px] text-ink-2 leading-relaxed whitespace-pre-wrap">
                              {info.body}
                            </div>
                          </details>
                        ) : (
                          <div className="text-[13px] text-ink-2 leading-relaxed whitespace-pre-wrap">
                            {info.body}
                          </div>
                        ))}

                      <details className="ops-log-disclosure">
                        <summary>查看原始记录 #{ev.id}</summary>
                        <div className="mt-2">
                          <JsonTerminalBlock data={payload} maxHeight={220} />
                        </div>
                      </details>

                      {isLiveStep && <div className="ops-scanline" aria-hidden="true" />}
                    </div>
                  </article>
                );
              })}
            </div>
          )
        )}

        {/* Tab 2: 诊断书 & 取证档案卡 */}
        {activeTab === 'summary' && !loading && (
          <div className="flex flex-col gap-4">
            <article className="ops-diagnosis-sheet">
              <div className="flex items-center justify-between gap-2 flex-wrap">
                <span className="ops-eyebrow">诊断结论</span>
                <span className={`ops-badge ${ticket.diagnosisMode === 'RULE_DEGRADED' ? 'ops-badge-warn' : 'ops-badge-ok'}`}>
                  {ticket.diagnosisMode === 'RULE_DEGRADED' ? '规则引擎兜底' : 'AI 证据驱动'}
                </span>
              </div>

              <div className="text-[14px] leading-[1.7] text-ink-1 whitespace-pre-wrap flex flex-col gap-1.5">
                {ticket.rcaSummary
                  ? renderDiagnosisLines(ticket.rcaSummary, handleJumpToEvidence)
                  : 'AI 正在排查收集中，拿到全部现场证据后将自动生成根因报告。'}
              </div>

              <div className="pt-3 border-t border-line-1 grid grid-cols-3 gap-4">
                <div className="flex flex-col gap-0.5">
                  <span className="ops-display text-[24px] font-semibold ops-tabular text-ink-1 leading-tight">
                    <AnimatedNumber value={evidenceList.length} />
                  </span>
                  <span className="ops-mono text-[11px] text-ink-3">现场证据 (条)</span>
                </div>
                <div className="flex flex-col gap-0.5">
                  <span className="ops-display text-[24px] font-semibold ops-tabular text-ink-1 leading-tight">
                    <AnimatedNumber value={events.length} />
                  </span>
                  <span className="ops-mono text-[11px] text-ink-3">排障步骤 (步)</span>
                </div>
                <div className="flex flex-col gap-0.5">
                  <span className="ops-display text-[24px] font-semibold ops-tabular text-ink-1 leading-tight">
                    <AnimatedNumber value={ticket.alertCount} />
                  </span>
                  <span className="ops-mono text-[11px] text-ink-3">收敛告警 (条)</span>
                </div>
              </div>
            </article>

            {evidenceList.length === 0 ? (
              <DashboardEmptyState
                title="暂无已登记的现场证据"
                description="等待只读检查返回数据后，将自动登记至 EvidenceLedger 台账。"
              />
            ) : (
              evidenceList.map((entry) => (
                <article
                  key={entry.evidenceId}
                  id={`evidence-${entry.evidenceId}`}
                  className={`ops-evidence-card ${highlightedEvId === entry.evidenceId ? 'highlighted' : ''}`}
                >
                  <div className="flex items-center justify-between gap-2 flex-wrap">
                    <div className="flex items-center gap-2.5 min-w-0">
                      <span className="ops-display text-[18px] font-semibold text-volt ops-tabular shrink-0">
                        {entry.evidenceId}
                      </span>
                      <h3 className="m-0 text-[14px] font-semibold text-ink-1 truncate">
                        {TOOL_DESC[entry.toolName] ?? entry.toolName}
                      </h3>
                    </div>
                    <div className="flex items-center gap-2 shrink-0">
                      <span className="ops-mono text-[11px] text-ink-3">{entry.toolName}</span>
                      <span className="ops-mono-chip">只读检查</span>
                    </div>
                  </div>
                  <JsonTerminalBlock
                    data={entry.result}
                    maxHeight={260}
                    copyHoverOnly
                    label={`复制 ${entry.evidenceId} 证据`}
                  />
                </article>
              ))
            )}

            {/* 疑似变更关联（P1-2：故障前 30 分钟内同服务代码提交 / CI 发布） */}
            {(mode === 'live' && recentChanges.length > 0) && (
              <article className="ops-evidence-card">
                <div className="flex items-center justify-between gap-2 flex-wrap">
                  <div className="flex items-center gap-2 min-w-0">
                    <span className="ops-eyebrow">SUSPECTED CHANGES</span>
                    <h3 className="m-0 text-[14px] font-semibold text-ink-1">
                      疑似变更（故障前 30 分钟 · {recentChanges.length} 条）
                    </h3>
                  </div>
                  <span className="ops-mono-chip">GET /api/evidence/tickets/{ticket.ticketNo}/changes</span>
                </div>
                <div className="flex flex-col gap-2">
                  {recentChanges.map((chg) => (
                    <div
                      key={chg.id}
                      className="rounded-[8px] border border-amber-400/25 bg-surface-2 px-3 py-2 flex flex-col gap-1"
                    >
                      <div className="flex items-center justify-between gap-2 flex-wrap">
                        <div className="flex items-center gap-2 flex-wrap">
                          <span className="ops-mono-chip">{chg.kind}</span>
                          {chg.commitSha && <span className="ops-mono-chip">{chg.commitSha}</span>}
                          {chg.version && <span className="ops-badge ops-badge-info">{chg.version}</span>}
                          {chg.deployStatus && (
                            <span
                              className={`ops-badge ${
                                chg.deployStatus.toLowerCase().includes('fail') ||
                                chg.deployStatus.toLowerCase().includes('rollback')
                                  ? 'ops-badge-warn'
                                  : 'ops-badge-ok'
                              }`}
                            >
                              {chg.deployStatus}
                            </span>
                          )}
                          {chg.env && <span className="ops-badge">{chg.env}</span>}
                        </div>
                        <span className="ops-mono text-[11px] text-amber-300">
                          {chg.minutesBeforeTicket !== null && chg.minutesBeforeTicket >= 0
                            ? `故障前 ${chg.minutesBeforeTicket} 分钟`
                            : chg.signalTime || chg.createTime || '—'}
                        </span>
                      </div>
                      <div className="text-xs text-ink-1 leading-relaxed">{chg.summary}</div>
                      <div className="flex items-center gap-3 text-[11px] text-ink-3 flex-wrap">
                        {chg.author && <span>变更人：{chg.author}</span>}
                        {chg.branch && <span className="ops-mono">分支：{chg.branch}</span>}
                        {chg.url && (
                          <a href={chg.url} target="_blank" rel="noreferrer" className="text-volt hover:underline">
                            查看变更链接
                          </a>
                        )}
                      </div>
                      {chg.changedFiles && chg.changedFiles.length > 0 && (
                        <details className="ops-log-disclosure">
                          <summary>变更文件（{chg.changedFiles.length}）</summary>
                          <div className="mt-1 ops-mono text-[11px] text-ink-2 break-all">
                            {chg.changedFiles.join(' · ')}
                          </div>
                        </details>
                      )}
                    </div>
                  ))}
                </div>
              </article>
            )}

            {/* 外部接入关联信号（来自只读证据 API，已剔除内部故障特征与告警原文） */}
            {(mode === 'live' && (signalsLoading || linkedSignals.length > 0)) && (
              <article className="ops-evidence-card">
                <div className="flex items-center justify-between gap-2 flex-wrap">
                  <div className="flex items-center gap-2 min-w-0">
                    <span className="ops-eyebrow">UNIVERSAL SIGNALS</span>
                    <h3 className="m-0 text-[14px] font-semibold text-ink-1">
                      外部接入关联信号（{linkedSignals.length} 条 · 不含内部故障特征）
                    </h3>
                  </div>
                  <span className="ops-mono-chip">GET /api/evidence/tickets/{ticket.ticketNo}</span>
                </div>
                {signalsLoading && linkedSignals.length === 0 ? (
                  <div className="text-xs text-ink-3 ops-mono">正在读取关联信号...</div>
                ) : (
                  <div className="flex flex-col gap-2">
                    {linkedSignals.map((sig) => (
                      <div
                        key={sig.id}
                        className="rounded-[8px] border border-line-1 bg-surface-2 px-3 py-2 flex flex-col gap-1"
                      >
                        <div className="flex items-center justify-between gap-2 flex-wrap">
                          <div className="flex items-center gap-2 flex-wrap">
                            <span className="ops-mono-chip">{sig.source}</span>
                            <span
                              className={`ops-badge ${
                                sig.severity === 'FATAL' || sig.severity === 'ERROR'
                                  ? 'ops-badge-danger'
                                  : sig.severity === 'WARN'
                                    ? 'ops-badge-warn'
                                    : 'ops-badge-ok'
                              }`}
                            >
                              {sig.severity}
                            </span>
                          </div>
                          <span className="ops-mono text-[11px] text-ink-3">
                            {sig.signalTime || sig.createTime || '—'}
                          </span>
                        </div>
                        <div className="text-xs text-ink-1 leading-relaxed">{sig.message}</div>
                        {sig.attributes && Object.keys(sig.attributes).length > 0 && (
                          <details className="ops-log-disclosure">
                            <summary>查看信号属性 (attributes)</summary>
                            <div className="mt-1.5">
                              <JsonTerminalBlock data={sig.attributes} maxHeight={160} />
                            </div>
                          </details>
                        )}
                      </div>
                    ))}
                  </div>
                )}
              </article>
            )}
          </div>
        )}

        {/* 为什么只建了这一张单（告警合并解释，确定性推导） */}
        <section className="ops-evidence-card" aria-label="为什么只建了这一张单">
          <div className="flex items-center justify-between gap-2 flex-wrap">
            <div className="flex items-center gap-2 min-w-0">
              <Layers size={14} className="text-volt shrink-0" aria-hidden="true" />
              <h3 className="m-0 text-[13.5px] font-semibold text-ink-1">为什么只建了这一张单</h3>
            </div>
            {groupingInfo && (
              <span className={`ops-badge ${groupingInfo.stillActive ? 'ops-badge-warn' : 'ops-badge-neutral'}`}>
                {groupingInfo.stillActive ? '处理中' : '已结束'}
              </span>
            )}
          </div>

          {groupingLoading ? (
            <div className="text-xs text-ink-3">正在汇总合并说明...</div>
          ) : groupingError || !groupingInfo ? (
            <div className="text-xs text-ink-3">暂时没取到合并说明</div>
          ) : (
            <div className="flex flex-col gap-2.5">
              <div className="text-[12.5px] text-ink-1 leading-relaxed">{groupingInfo.explanation}</div>
              <div className="grid grid-cols-1 sm:grid-cols-3 gap-2">
                <div className="rounded-[8px] border border-line-1 bg-surface-2 px-3 py-2 flex flex-col gap-0.5 min-w-0">
                  <span className="text-[11px] text-ink-4">合并次数</span>
                  <span className="ops-mono text-[12px] text-ink-1 ops-tabular">
                    {groupingInfo.mergedCount} 次
                    <span className="text-ink-4 ml-1">（共 {groupingInfo.alertCount} 次）</span>
                  </span>
                </div>
                <div className="rounded-[8px] border border-line-1 bg-surface-2 px-3 py-2 flex flex-col gap-0.5 min-w-0">
                  <span className="text-[11px] text-ink-4">首次触发</span>
                  <span className="ops-mono text-[11.5px] text-ink-2 ops-tabular truncate">
                    {formatGroupingTime(groupingInfo.firstFiredAt)}
                  </span>
                </div>
                <div className="rounded-[8px] border border-line-1 bg-surface-2 px-3 py-2 flex flex-col gap-0.5 min-w-0">
                  <span className="text-[11px] text-ink-4">最近触发</span>
                  <span className="ops-mono text-[11.5px] text-ink-2 ops-tabular truncate">
                    {formatGroupingTime(groupingInfo.lastFiredAt)}
                  </span>
                </div>
              </div>
              {groupingInfo.reasons.length > 0 && (
                <ul className="m-0 pl-4 flex flex-col gap-1 text-[12px] text-ink-3 leading-relaxed">
                  {groupingInfo.reasons.map((item) => (
                    <li key={item}>{item}</li>
                  ))}
                </ul>
              )}
            </div>
          )}
        </section>

        {/* 复盘后要做的事（复盘建议与手动待办跟踪） */}
        <ActionItemsPanel
          ticket={ticket}
          mode={mode}
          isLiveTicket={isLiveTicket}
          userRole={userRole}
        />

        {/* 以前发生过类似的（确定性规则匹配，仅供参考、不自动套结论） */}
        <section className="ops-evidence-card" aria-label="以前发生过类似的">
          <div className="flex items-center justify-between gap-2 flex-wrap">
            <div className="flex items-center gap-2 min-w-0">
              <History size={14} className="text-volt shrink-0" aria-hidden="true" />
              <h3 className="m-0 text-[13.5px] font-semibold text-ink-1">以前发生过类似的</h3>
              {similarTickets.length > 0 && (
                <span className="ops-mono text-[11px] text-ink-3">({similarTickets.length})</span>
              )}
            </div>
            <span className="text-[11px] text-ink-4">仅供参考，不会自动套用上次结论</span>
          </div>

          {similarLoading ? (
            <div className="text-xs text-ink-3">正在查找以前类似的工单...</div>
          ) : similarError ? (
            <div className="text-xs text-ink-3">暂时没查到相似记录</div>
          ) : similarTickets.length === 0 ? (
            <div className="text-xs text-ink-3">以前没发生过类似的</div>
          ) : (
            <div className="flex flex-col gap-2">
              {similarTickets.map((item) => {
                const simStatus = formatStatusLabel(item.status);
                return (
                  <button
                    key={item.ticketNo}
                    type="button"
                    onClick={() => onSelectTicketNo?.(item.ticketNo)}
                    className="w-full text-left rounded-[8px] border border-line-1 bg-surface-2 hover:border-volt/50 px-3 py-2.5 flex flex-col gap-1.5 cursor-pointer transition-colors"
                  >
                    <div className="flex items-center justify-between gap-2 flex-wrap">
                      <span className="ops-mono text-[12px] font-medium text-ink-1">
                        {item.ticketNo}
                      </span>
                      <span className={`ops-badge ${simStatus.badgeClass}`}>
                        {simStatus.text}
                      </span>
                    </div>
                    {item.matchReasons.length > 0 && (
                      <div className="flex items-center gap-1.5 flex-wrap">
                        {item.matchReasons.map((reasonText) => (
                          <span key={reasonText} className="ops-mono-chip">
                            {reasonText}
                          </span>
                        ))}
                      </div>
                    )}
                    <div className="text-[12px] text-ink-3 leading-relaxed ops-line-clamp-2">
                      {item.rcaSummary || '上次暂无结论摘要'}
                    </div>
                  </button>
                );
              })}
            </div>
          )}
        </section>

        {/* 底部折叠的技术元信息 */}
        <details className="ops-disclosure">
          <summary>查看技术细节（高级）</summary>
          <div className="ops-disclosure-body ops-mono text-xs text-ink-3 flex flex-col gap-1">
            <div>追踪号 (TraceID)：{ticket.traceId || '-'}</div>
            <div>
              数据版本：v{ticket.version} · 去重锁：
              {ticket.activeFingerprint ? '生效中（防重复建单）' : '已释放'}
            </div>
            <div>断网续传进度：{lastEventId}</div>
          </div>
        </details>
      </div>

      <Modal
        open={postmortemOpen}
        onCancel={() => setPostmortemOpen(false)}
        width={760}
        title={
          <div className="flex items-center gap-2">
            <FileText size={16} className="text-volt" />
            <span>一键复盘报告 (Postmortem) · {ticket.ticketNo}</span>
          </div>
        }
        footer={
          <div className="flex items-center justify-between gap-2 flex-wrap">
            <span className="text-[11px] text-slate-400">
              所有 [EV-x] 均经台账校验，伪造编号已拦截；不含告警原文与内部故障特征。
            </span>
            <div className="flex items-center gap-2">
              <Button
                size="small"
                icon={<Copy size={12} />}
                disabled={!postmortemReport}
                onClick={() => {
                  if (!postmortemReport) return;
                  navigator.clipboard?.writeText(postmortemReport.markdown).then(
                    () => setPostmortemMsg('已复制复盘 Markdown'),
                    () => setPostmortemErr('复制失败，请手动选中复制'),
                  );
                }}
              >
                复制
              </Button>
              <Button
                size="small"
                icon={<Download size={12} />}
                disabled={!postmortemReport}
                onClick={() => {
                  if (!postmortemReport) return;
                  downloadTextFile(`postmortem-${postmortemReport.ticketNo}.md`, postmortemReport.markdown);
                }}
              >
                下载 .md
              </Button>
              <Button
                size="small"
                type="primary"
                icon={<Send size={12} />}
                loading={postmortemPushing}
                disabled={!postmortemReport}
                onClick={async () => {
                  if (!postmortemReport) return;
                  setPostmortemPushing(true);
                  setPostmortemMsg(null);
                  setPostmortemErr(null);
                  try {
                    const results = await liveApi.pushTicketPostmortem(postmortemReport.ticketNo);
                    if (results.length === 0) {
                      setPostmortemMsg('暂无已启用的通知渠道订阅 EXECUTION_RESULT');
                    } else {
                      const ok = results.filter((r) => r.success).length;
                      setPostmortemMsg(`已推送至 ${ok}/${results.length} 个通知渠道`);
                    }
                  } catch (e) {
                    setPostmortemErr(e instanceof Error ? e.message : '推送失败（需要 ONCALL_SRE/ADMIN 权限）');
                  } finally {
                    setPostmortemPushing(false);
                  }
                }}
              >
                推送到 IM 渠道
              </Button>
            </div>
          </div>
        }
      >
        <div className="flex flex-col gap-3">
          {postmortemLoading && (
            <div className="py-8 flex justify-center">
              <Spin tip="正在生成并校验证据台账..." />
            </div>
          )}
          {postmortemErr && <Alert type="error" showIcon message={postmortemErr} />}
          {postmortemMsg && <Alert type="success" showIcon message={postmortemMsg} />}
          {postmortemReport && (
            <>
              <div className="flex items-center gap-2 flex-wrap text-xs">
                <span className={postmortemReport.evidenceVerified ? 'ops-badge ops-badge-ok' : 'ops-badge ops-badge-warn'}>
                  {postmortemReport.evidenceVerified ? '证据防线通过' : '含待确认项 / 已拦截无效引用'}
                </span>
                <span className="ops-badge">有效证据 {postmortemReport.validEvidenceIds.length} 条</span>
                {postmortemReport.blockedInvalidRefs.length > 0 && (
                  <span className="ops-badge ops-badge-danger">
                    拦截伪造：{postmortemReport.blockedInvalidRefs.join(', ')}
                  </span>
                )}
                <span className="ops-badge">疑似变更 {postmortemReport.suspectedChangeCount} 条</span>
                <span className="ops-badge">关联信号 {postmortemReport.linkedSignalCount} 条</span>
              </div>
              <pre className="m-0 max-h-[420px] overflow-auto rounded border border-white/10 bg-black/40 p-3 text-[12px] font-mono text-slate-200 whitespace-pre-wrap leading-relaxed">
                {postmortemReport.markdown}
              </pre>
            </>
          )}
        </div>
      </Modal>
    </section>
  );
}
