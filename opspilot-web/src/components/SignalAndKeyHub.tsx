import { Alert, Button, Input, InputNumber, Popconfirm, Select, Switch, Table } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  Check,
  Copy,
  KeyRound,
  Link2,
  Plus,
  Radio,
  RefreshCw,
  ShieldAlert,
  Terminal,
  Trash2,
} from 'lucide-react';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { getApiBaseUrl, liveApi, type AuthUser } from '../api/opspilotApi';
import type {
  ApiAuditRecord,
  ApiKeyView,
  BackfillResult,
  CreatedApiKeyView,
  UniversalSignalRecord,
} from '../types/opspilot';
import { AnimatedNumber } from './AnimatedNumber';
import { DashboardEmptyState } from './UiStates';

const DEMO_SIGNALS: UniversalSignalRecord[] = [
  {
    id: 101,
    source: 'docker',
    serviceName: 'ragent-postgres',
    severity: 'ERROR',
    message: 'docker container ragent-postgres die exitCode=137',
    signalTime: '2026-12-20T14:20:03Z',
    attributesJson: '{"action":"die","exitCode":"137","container":"ragent-postgres"}',
    fingerprint: 'demo-fp-docker-1',
    ticketId: 1,
    createTime: '2026-12-20T14:20:04',
  },
  {
    id: 102,
    source: 'otlp',
    serviceName: 'order-service',
    severity: 'ERROR',
    message: 'span POST /orders: db timeout',
    signalTime: '1734500000',
    attributesJson: '{"kind":"span","spanName":"POST /orders","traceId":"tr1","statusCode":"2"}',
    fingerprint: 'demo-fp-otlp-1',
    ticketId: null,
    createTime: '2026-12-20T14:21:10',
  },
  {
    id: 103,
    source: 'prometheus',
    serviceName: 'pay-service',
    severity: 'ERROR',
    message: 'up{service="pay-service",instance="10.0.0.1:8080"}=0',
    signalTime: null,
    attributesJson: '{"metric":"up","value":"0","service":"pay-service"}',
    fingerprint: 'demo-fp-prom-1',
    ticketId: null,
    createTime: '2026-12-20T14:22:18',
  },
  {
    id: 104,
    source: 'health',
    serviceName: 'demo-app',
    severity: 'ERROR',
    message: 'health=DOWN',
    signalTime: null,
    attributesJson: '{"component.db":"DOWN"}',
    fingerprint: 'demo-fp-health-1',
    ticketId: null,
    createTime: '2026-12-20T14:23:05',
  },
  {
    id: 105,
    source: 'jsonlog',
    serviceName: 'order-service',
    severity: 'ERROR',
    message: 'HikariPool-1 - Connection is not available, request timed out after 5000ms',
    signalTime: '2026-12-20T14:24:01Z',
    attributesJson: '{"traceId":"tr1"}',
    fingerprint: 'demo-fp-jsonlog-1',
    ticketId: 2,
    createTime: '2026-12-20T14:24:02',
  },
];

const DEMO_KEYS: ApiKeyView[] = [
  {
    id: 1,
    keyName: 'claude-mcp-readonly',
    keyPrefix: 'opk_9f2a4c71',
    role: 'VIEWER',
    enabled: true,
    lastUsedAt: '2026-12-20T14:25:12',
    createTime: '2026-12-19T10:00:00',
    totalCalls: 48,
    errorCalls: 0,
    avgCostMs: 14,
    dailyQuota: 100,
    todayCalls: 18,
  },
  {
    id: 2,
    keyName: 'docker-events-shipper',
    keyPrefix: 'opk_31bc8e09',
    role: 'ONCALL_SRE',
    enabled: true,
    lastUsedAt: '2026-12-20T14:24:02',
    createTime: '2026-12-19T10:15:00',
    totalCalls: 312,
    errorCalls: 3,
    avgCostMs: 9,
    dailyQuota: 0,
    todayCalls: 64,
  },
];

const DEMO_AUDIT: ApiAuditRecord[] = [
  {
    id: 501,
    apiKeyId: 1,
    principal: 'apikey:claude-mcp-readonly',
    method: 'GET',
    path: '/api/evidence/tickets/OPS-20261216-73FA7F',
    statusCode: 200,
    costMs: 12,
    createTime: '2026-12-20T14:25:12',
  },
  {
    id: 502,
    apiKeyId: 2,
    principal: 'apikey:docker-events-shipper',
    method: 'POST',
    path: '/api/ingest/docker',
    statusCode: 200,
    costMs: 8,
    createTime: '2026-12-20T14:24:02',
  },
  {
    id: 503,
    apiKeyId: 1,
    principal: 'apikey:claude-mcp-readonly',
    method: 'POST',
    path: '/api/ingest/backfill',
    statusCode: 403,
    costMs: 2,
    createTime: '2026-12-20T14:19:40',
  },
];

const SOURCE_META: Record<string, { label: string; badgeClass: string }> = {
  docker: { label: '容器事件 (docker)', badgeClass: 'ops-badge-warn' },
  otlp: { label: '链路/日志 (otlp)', badgeClass: 'ops-badge-volt' },
  prometheus: { label: '监控指标 (prometheus)', badgeClass: 'ops-badge-neutral' },
  health: { label: '健康探活 (health)', badgeClass: 'ops-badge-ok' },
  jsonlog: { label: '结构化日志 (jsonlog)', badgeClass: 'ops-badge-neutral' },
};

const SEVERITY_BADGE: Record<string, string> = {
  FATAL: 'ops-badge-danger',
  ERROR: 'ops-badge-danger',
  WARN: 'ops-badge-warn',
  INFO: 'ops-badge-ok',
};

const ROLE_LABEL: Record<string, { label: string; badgeClass: string }> = {
  VIEWER: { label: '只读查证据 (VIEWER)', badgeClass: 'ops-badge-ok' },
  ONCALL_SRE: { label: '可上报信号 (ONCALL_SRE)', badgeClass: 'ops-badge-volt' },
  ADMIN: { label: '管理员 (ADMIN)', badgeClass: 'ops-badge-warn' },
};

function formatTimeShort(raw: string | null): string {
  if (!raw) return '—';
  const d = new Date(raw);
  if (Number.isNaN(d.getTime())) return raw;
  return d.toLocaleString('zh-CN', { hour12: false });
}

function useCopyState() {
  const [copiedKey, setCopiedKey] = useState<string | null>(null);
  const copy = useCallback(async (id: string, text: string) => {
    try {
      await navigator.clipboard.writeText(text);
      setCopiedKey(id);
      window.setTimeout(() => setCopiedKey((prev) => (prev === id ? null : prev)), 1800);
    } catch {
      // ignore clipboard errors
    }
  }, []);
  return { copiedKey, copy };
}

interface SignalsIngestPanelProps {
  mode: 'live' | 'demo';
  authUser?: AuthUser | null;
  onOpenTicket: (ticketId: number) => void;
}

export function SignalsIngestPanel({ mode, authUser, onOpenTicket }: SignalsIngestPanelProps) {
  const [signals, setSignals] = useState<UniversalSignalRecord[]>([]);
  const [sources, setSources] = useState<string[]>(['docker', 'health', 'jsonlog', 'otlp', 'prometheus']);
  const [serviceFilter, setServiceFilter] = useState('');
  const [unlinkedOnly, setUnlinkedOnly] = useState(false);
  const [loading, setLoading] = useState(false);
  const [backfilling, setBackfilling] = useState(false);
  const [backfillResult, setBackfillResult] = useState<BackfillResult | null>(null);
  const [error, setError] = useState<string | null>(null);
  const { copiedKey, copy } = useCopyState();

  const canWrite = mode === 'demo' || authUser?.role === 'ONCALL_SRE' || authUser?.role === 'ADMIN';
  const apiBase = getApiBaseUrl() || 'http://127.0.0.1:8080';

  const loadSignals = useCallback(async () => {
    setError(null);
    setBackfillResult(null);
    if (mode === 'demo') {
      const q = serviceFilter.trim().toLowerCase();
      setSignals(
        DEMO_SIGNALS.filter((s) => {
          if (unlinkedOnly && s.ticketId != null) return false;
          if (q && !(s.serviceName ?? '').toLowerCase().includes(q)) return false;
          return true;
        }),
      );
      return;
    }
    setSignals([]);
    setLoading(true);
    try {
      const [rows, srcList] = await Promise.all([
        liveApi.listSignals({ service: serviceFilter, unlinkedOnly, limit: 80 }),
        liveApi.listIngestSources().catch(() => ['docker', 'health', 'jsonlog', 'otlp', 'prometheus']),
      ]);
      setSignals(rows);
      if (srcList.length > 0) setSources(srcList);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setLoading(false);
    }
  }, [mode, serviceFilter, unlinkedOnly]);

  useEffect(() => {
    void loadSignals();
  }, [loadSignals]);

  const handleBackfill = async () => {
    setBackfilling(true);
    setError(null);
    setBackfillResult(null);
    try {
      if (mode === 'demo') {
        setBackfillResult({ scanned: 3, linked: 1, skipped: 2 });
        return;
      }
      const res = await liveApi.backfillSignals(100);
      setBackfillResult(res);
      await loadSignals();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBackfilling(false);
    }
  };

  const quickSnippets = useMemo(
    () => [
      {
        id: 'jsonlog',
        title: '1. 结构化日志 (jsonlog)',
        desc: '任意语言输出 JSON 行即可，兼容 level/msg/service/trace_id 字段别名。',
        cmd: `curl -X POST "${apiBase}/api/ingest/jsonlog" -H "X-OpsPilot-Api-Key: <你的Key>" -d '{"level":"ERROR","service":"pay","msg":"db timeout","trace_id":"abc"}'`,
      },
      {
        id: 'otlp',
        title: '2. OpenTelemetry 日志与链路 (otlp)',
        desc: '支持 resourceLogs 与 resourceSpans（错误 Span 或 exception 事件自动标 ERROR）。',
        cmd: `curl -X POST "${apiBase}/api/ingest/otlp" -H "X-OpsPilot-Api-Key: <你的Key>" -H "Content-Type: application/json" -d '{"resourceSpans":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"order"}}]},"scopeSpans":[{"spans":[{"traceId":"tr1","name":"POST /orders","status":{"code":2,"message":"timeout"}}]}]}]}'`,
      },
      {
        id: 'docker',
        title: '3. 容器崩溃与 OOM 事件 (docker)',
        desc: '接收 Docker Events JSON/NDJSON；非零退出→ERROR、OOM→FATAL、unhealthy→ERROR。',
        cmd: `curl -X POST "${apiBase}/api/ingest/docker" -H "X-OpsPilot-Api-Key: <你的Key>" -d '{"container":"pay-1","action":"die","exitCode":"137"}'`,
      },
      {
        id: 'prometheus',
        title: '4. 监控指标文本 (prometheus)',
        desc: '自动解析 {service/job} 标签；up{...} 0 自动标 ERROR 并参与工单关联。',
        cmd: `curl -X POST "${apiBase}/api/ingest/prometheus" -H "X-OpsPilot-Api-Key: <你的Key>" --data-binary $'up{service="pay"} 0\\nhttp_requests_total{job="pay"} 42'`,
      },
      {
        id: 'health',
        title: '5. 健康探活结果 (health)',
        desc: '兼容 Spring Actuator / k8s probe / 通用 {status: "DOWN"}。',
        cmd: `curl -X POST "${apiBase}/api/ingest/health" -H "X-OpsPilot-Api-Key: <你的Key>" -H "Content-Type: application/json" -d '{"status":"DOWN","service":"demo","components":{"db":{"status":"DOWN"}}}'`,
      },
    ],
    [apiBase],
  );

  const columns: ColumnsType<UniversalSignalRecord> = [
    {
      title: '来源 (Source)',
      dataIndex: 'source',
      key: 'source',
      width: 170,
      render: (val: string) => {
        const meta = SOURCE_META[val] ?? { label: val, badgeClass: 'ops-badge-neutral' };
        return <span className={`ops-badge ${meta.badgeClass}`}>{meta.label}</span>;
      },
    },
    {
      title: '级别 (Severity)',
      dataIndex: 'severity',
      key: 'severity',
      width: 96,
      render: (val: string) => (
        <span className={`ops-badge ${SEVERITY_BADGE[val] ?? 'ops-badge-neutral'}`}>{val}</span>
      ),
    },
    {
      title: '服务名 (Service)',
      dataIndex: 'serviceName',
      key: 'serviceName',
      width: 140,
      render: (val: string | null) => <span className="ops-mono text-xs text-ink-1">{val || 'unknown'}</span>,
    },
    {
      title: '信号内容 (Message)',
      dataIndex: 'message',
      key: 'message',
      render: (val: string | null, row) => (
        <div className="flex flex-col gap-1 min-w-0">
          <span className="text-xs text-ink-1 ops-line-clamp-2">{val || '—'}</span>
          {row.attributesJson && row.attributesJson !== '{}' && (
            <span className="ops-mono text-[11px] text-ink-3 ops-line-clamp-1">{row.attributesJson}</span>
          )}
        </div>
      ),
    },
    {
      title: '关联工单 (Ticket)',
      dataIndex: 'ticketId',
      key: 'ticketId',
      width: 130,
      render: (tid: number | null) =>
        tid ? (
          <button
            type="button"
            className="ops-ev-chip"
            onClick={() => onOpenTicket(tid)}
            title="跳转到该工单证据链"
          >
            <Link2 size={11} aria-hidden="true" /> #{tid}
          </button>
        ) : (
          <span className="text-xs text-ink-3">未关联</span>
        ),
    },
    {
      title: '入库时间',
      dataIndex: 'createTime',
      key: 'createTime',
      width: 155,
      render: (val: string | null) => <span className="ops-mono text-[11px] text-ink-3">{formatTimeShort(val)}</span>,
    },
  ];

  const errorCount = signals.filter((s) => s.severity === 'ERROR' || s.severity === 'FATAL').length;
  const linkedCount = signals.filter((s) => s.ticketId != null).length;

  return (
    <div className="flex flex-col gap-4">
      <section className="ops-panel p-4 flex flex-col gap-3">
        <div className="flex items-start justify-between gap-4 flex-wrap">
          <div className="flex flex-col gap-1 min-w-0 flex-1">
            <div className="flex items-center gap-2 flex-wrap">
              <Radio size={15} className="text-volt shrink-0" aria-hidden="true" />
              <h2 className="m-0 ops-display text-[16px] font-semibold text-ink-1">
                通用信号接入（语言无关 · Universal Ingest）
              </h2>
              <span className="ops-mono-chip">已启用 {sources.length} 种格式</span>
            </div>
            <p className="m-0 text-xs text-ink-3 leading-relaxed">
              不管是 Java、Python、Node 还是 Go，只要往 <code className="ops-mono text-ink-2">POST /api/ingest/&#123;格式&#125;</code> 发送标准信号，就会自动去重归一。只有同服务恰有 1 张活跃工单时，ERROR/FATAL 才会自动挂入工单证据链（多张不猜，防证据误挂）。
            </p>
          </div>

          <div className="flex items-center gap-4 shrink-0">
            <div className="text-right">
              <div className="ops-display text-[20px] font-semibold text-ink-1 ops-tabular leading-none">
                <AnimatedNumber value={signals.length} />
              </div>
              <div className="ops-mono text-[11px] text-ink-3 mt-1">最近信号</div>
            </div>
            <div className="text-right">
              <div className="ops-display text-[20px] font-semibold text-flame ops-tabular leading-none">
                <AnimatedNumber value={errorCount} />
              </div>
              <div className="ops-mono text-[11px] text-ink-3 mt-1">错误/致命</div>
            </div>
            <div className="text-right">
              <div className="ops-display text-[20px] font-semibold text-mint ops-tabular leading-none">
                <AnimatedNumber value={linkedCount} />
              </div>
              <div className="ops-mono text-[11px] text-ink-3 mt-1">已挂工单</div>
            </div>
          </div>
        </div>

        <div className="flex items-center justify-between gap-3 flex-wrap pt-2 border-t border-line-1">
          <div className="flex items-center gap-3 flex-wrap">
            <Input
              allowClear
              placeholder="按服务名筛选 (service)，如 pay / order"
              value={serviceFilter}
              onChange={(e) => setServiceFilter(e.target.value)}
              onPressEnter={() => void loadSignals()}
              style={{ width: 260 }}
              size="small"
            />
            <label className="inline-flex items-center gap-2 text-xs text-ink-2 cursor-pointer">
              <Switch size="small" checked={unlinkedOnly} onChange={setUnlinkedOnly} />
              <span>仅看未关联工单 (Unlinked)</span>
            </label>
          </div>

          <div className="flex items-center gap-2">
            <Button
              size="small"
              icon={<RefreshCw size={13} aria-hidden="true" />}
              loading={loading}
              onClick={() => void loadSignals()}
            >
              刷新
            </Button>
            <Button
              size="small"
              type="primary"
              disabled={!canWrite}
              loading={backfilling}
              title={canWrite ? '扫描历史未关联 ERROR/FATAL 并按唯一活跃工单规则幂等补挂' : '需要 ONCALL_SRE 或 ADMIN 角色'}
              onClick={() => void handleBackfill()}
            >
              一键补挂历史信号 (Backfill)
            </Button>
          </div>
        </div>

        {backfillResult && (
          <Alert
            type="success"
            showIcon
            closable
            onClose={() => setBackfillResult(null)}
            message={`回填完成：扫描 ${backfillResult.scanned} 条，成功关联 ${backfillResult.linked} 条，跳过 ${backfillResult.skipped} 条（重复执行幂等，不覆盖已有归属）。`}
          />
        )}
        {error && <Alert type="warning" showIcon message={`信号查询失败：${error}`} />}

        <Table<UniversalSignalRecord>
          rowKey="id"
          size="small"
          loading={loading}
          columns={columns}
          dataSource={signals}
          pagination={{ pageSize: 8, hideOnSinglePage: true }}
          locale={{
            emptyText: (
              <DashboardEmptyState
                title="暂无通用接入信号"
                description="复制下方任意 curl 示例发送一条信号，即可看到它自动归一并落库。"
              />
            ),
          }}
        />
      </section>

      <section className="ops-panel p-4 flex flex-col gap-3">
        <div className="flex items-center gap-2">
          <Terminal size={15} className="text-volt" aria-hidden="true" />
          <h3 className="m-0 ops-display text-[15px] font-semibold text-ink-1">
            五分钟接入示例（复制即测 · 5 种标准格式）
          </h3>
        </div>
        <div className="grid grid-cols-1 lg:grid-cols-2 gap-3">
          {quickSnippets.map((item) => (
            <div
              key={item.id}
              className="rounded-[10px] border border-line-1 bg-surface-2 p-3 flex flex-col gap-2"
            >
              <div className="flex items-center justify-between gap-2">
                <span className="text-[13px] font-semibold text-ink-1">{item.title}</span>
                <Button
                  size="small"
                  type="text"
                  icon={copiedKey === item.id ? <Check size={12} className="text-mint" /> : <Copy size={12} />}
                  onClick={() => void copy(item.id, item.cmd)}
                >
                  {copiedKey === item.id ? '已复制' : '复制'}
                </Button>
              </div>
              <p className="m-0 text-[11.5px] text-ink-3 leading-relaxed">{item.desc}</p>
              <pre className="ops-code-block !text-[11px] !p-2.5 overflow-x-auto m-0">{item.cmd}</pre>
            </div>
          ))}
        </div>
      </section>
    </div>
  );
}

interface ApiKeyAuditPanelProps {
  mode: 'live' | 'demo';
  authUser?: AuthUser | null;
}

export function ApiKeyAuditPanel({ mode, authUser }: ApiKeyAuditPanelProps) {
  const [keys, setKeys] = useState<ApiKeyView[]>([]);
  const [audits, setAudits] = useState<ApiAuditRecord[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [newName, setNewName] = useState('');
  const [newRole, setNewRole] = useState<'VIEWER' | 'ONCALL_SRE' | 'ADMIN'>('VIEWER');
  const [newQuota, setNewQuota] = useState<number>(0);
  const [editingQuotaId, setEditingQuotaId] = useState<number | null>(null);
  const [editingQuotaValue, setEditingQuotaValue] = useState<number>(0);
  const [savingQuota, setSavingQuota] = useState(false);
  const [creating, setCreating] = useState(false);
  const [createdKey, setCreatedKey] = useState<CreatedApiKeyView | null>(null);
  const { copiedKey, copy } = useCopyState();

  const isAdmin = mode === 'demo' || authUser?.role === 'ADMIN';
  const apiBase = getApiBaseUrl() || 'http://127.0.0.1:8080';

  const loadData = useCallback(async () => {
    setError(null);
    setCreatedKey(null);
    setEditingQuotaId(null);
    if (mode === 'demo') {
      setKeys(DEMO_KEYS);
      setAudits(DEMO_AUDIT);
      return;
    }
    setKeys([]);
    setAudits([]);
    if (!isAdmin) return;
    setLoading(true);
    try {
      const [keyRows, auditRows] = await Promise.all([
        liveApi.listApiKeys(),
        liveApi.listApiAudit(50),
      ]);
      setKeys(keyRows);
      setAudits(auditRows);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setLoading(false);
    }
  }, [mode, isAdmin]);

  useEffect(() => {
    void loadData();
  }, [loadData]);

  const handleCreate = async () => {
    const trimmed = newName.trim();
    if (!trimmed) {
      setError('请先输入凭证名称（例如：claude-mcp-readonly）');
      return;
    }
    const normalizedQuota = Number.isFinite(newQuota) && newQuota > 0 ? Math.floor(newQuota) : 0;
    setCreating(true);
    setError(null);
    try {
      if (mode === 'demo') {
        const fakePlain = `opk_demo_${Math.random().toString(36).slice(2, 18)}`;
        const created: CreatedApiKeyView = {
          id: Date.now(),
          keyName: trimmed,
          keyPrefix: fakePlain.slice(0, 12),
          role: newRole,
          enabled: true,
          dailyQuota: normalizedQuota,
          plainKey: fakePlain,
          createTime: new Date().toISOString(),
        };
        setCreatedKey(created);
        setKeys((prev) => [
          {
            id: created.id,
            keyName: created.keyName,
            keyPrefix: created.keyPrefix,
            role: created.role,
            enabled: true,
            lastUsedAt: null,
            createTime: created.createTime,
            totalCalls: 0,
            errorCalls: 0,
            avgCostMs: 0,
            dailyQuota: normalizedQuota,
            todayCalls: 0,
          },
          ...prev,
        ]);
        setNewName('');
        setNewQuota(0);
        return;
      }
      const created = await liveApi.createApiKey(trimmed, newRole, normalizedQuota);
      setCreatedKey(created);
      setNewName('');
      setNewQuota(0);
      await loadData();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setCreating(false);
    }
  };

  const handleSaveQuota = async (id: number) => {
    const normalizedQuota = Number.isFinite(editingQuotaValue) && editingQuotaValue > 0
      ? Math.floor(editingQuotaValue)
      : 0;
    setSavingQuota(true);
    setError(null);
    try {
      if (mode === 'demo') {
        setKeys((prev) => prev.map((k) => (k.id === id ? { ...k, dailyQuota: normalizedQuota } : k)));
        setEditingQuotaId(null);
        return;
      }
      await liveApi.updateApiKeyQuota(id, normalizedQuota);
      setEditingQuotaId(null);
      await loadData();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setSavingQuota(false);
    }
  };

  const handleToggle = async (row: ApiKeyView, enabled: boolean) => {
    setError(null);
    try {
      if (mode === 'demo') {
        setKeys((prev) => prev.map((k) => (k.id === row.id ? { ...k, enabled } : k)));
        return;
      }
      await liveApi.setApiKeyEnabled(row.id, enabled);
      await loadData();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const handleDelete = async (id: number) => {
    setError(null);
    try {
      if (mode === 'demo') {
        setKeys((prev) => prev.filter((k) => k.id !== id));
        return;
      }
      await liveApi.deleteApiKey(id);
      await loadData();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    }
  };

  const mcpSnippet = useMemo(
    () =>
      JSON.stringify(
        {
          mcpServers: {
            'opspilot-evidence': {
              command: 'python',
              args: ['tools/opspilot-mcp/server.py'],
              env: {
                OPSPILOT_BASE: apiBase,
                OPSPILOT_API_KEY: createdKey?.plainKey || '<填入你的只读 VIEWER API Key>',
              },
            },
          },
        },
        null,
        2,
      ),
    [apiBase, createdKey?.plainKey],
  );

  const keyColumns: ColumnsType<ApiKeyView> = [
    {
      title: '凭证名称',
      dataIndex: 'keyName',
      key: 'keyName',
      render: (val: string, row) => (
        <div className="flex flex-col gap-0.5">
          <span className="text-xs font-semibold text-ink-1">{val}</span>
          <span className="ops-mono text-[11px] text-ink-3">{row.keyPrefix}••••</span>
        </div>
      ),
    },
    {
      title: '权限范围 (Role)',
      dataIndex: 'role',
      key: 'role',
      width: 175,
      render: (val: string) => {
        const meta = ROLE_LABEL[val] ?? { label: val, badgeClass: 'ops-badge-neutral' };
        return <span className={`ops-badge ${meta.badgeClass}`}>{meta.label}</span>;
      },
    },
    {
      title: '今日用量 / 每日上限',
      key: 'quota',
      width: 220,
      render: (_, row) => {
        const quota = row.dailyQuota > 0 ? row.dailyQuota : 0;
        const exhausted = quota > 0 && row.todayCalls >= quota;
        if (editingQuotaId === row.id) {
          return (
            <div className="flex items-center gap-1.5 flex-wrap">
              <InputNumber
                size="small"
                min={0}
                precision={0}
                value={editingQuotaValue}
                onChange={(v) => setEditingQuotaValue(typeof v === 'number' && v >= 0 ? Math.floor(v) : 0)}
                onPressEnter={() => void handleSaveQuota(row.id)}
                style={{ width: 84 }}
                aria-label={`${row.keyName} 每日上限`}
              />
              <Button
                size="small"
                type="primary"
                loading={savingQuota}
                onClick={() => void handleSaveQuota(row.id)}
              >
                保存
              </Button>
              <Button size="small" type="text" onClick={() => setEditingQuotaId(null)}>
                取消
              </Button>
            </div>
          );
        }
        return (
          <div className="flex items-center gap-2 flex-wrap">
            <span className={`ops-mono text-xs ${exhausted ? 'text-flame font-semibold' : 'text-ink-2'}`}>
              今日 {row.todayCalls} 次 / {quota > 0 ? `上限 ${quota}` : '不限'}
            </span>
            {exhausted && <span className="ops-badge ops-badge-danger">已用完</span>}
            {isAdmin && (
              <Button
                size="small"
                type="link"
                className="!px-0 !h-auto !text-[11px]"
                onClick={() => {
                  setEditingQuotaId(row.id);
                  setEditingQuotaValue(quota);
                }}
              >
                改上限
              </Button>
            )}
          </div>
        );
      },
    },
    {
      title: '累计调用',
      key: 'stats',
      width: 165,
      render: (_, row) => (
        <span className="ops-mono text-xs text-ink-2">
          {row.totalCalls} 次 ·{' '}
          <span className={row.errorCalls > 0 ? 'text-flame' : 'text-mint'}>{row.errorCalls} 错</span> ·{' '}
          {row.avgCostMs}ms
        </span>
      ),
    },
    {
      title: '启用状态',
      dataIndex: 'enabled',
      key: 'enabled',
      width: 96,
      render: (enabled: boolean, row) => (
        <Switch
          size="small"
          checked={enabled}
          onChange={(checked) => void handleToggle(row, checked)}
          aria-label={`切换 ${row.keyName} 状态`}
        />
      ),
    },
    {
      title: '最近使用',
      dataIndex: 'lastUsedAt',
      key: 'lastUsedAt',
      width: 155,
      render: (val: string | null) => <span className="ops-mono text-[11px] text-ink-3">{formatTimeShort(val)}</span>,
    },
    {
      title: '操作',
      key: 'actions',
      width: 72,
      render: (_, row) => (
        <Popconfirm
          title={`确认删除凭证「${row.keyName}」？删除后外部工具立即 401 失效。`}
          okText="删除"
          cancelText="取消"
          onConfirm={() => void handleDelete(row.id)}
        >
          <Button type="text" danger size="small" icon={<Trash2 size={13} />} aria-label="删除凭证" />
        </Popconfirm>
      ),
    },
  ];

  const auditColumns: ColumnsType<ApiAuditRecord> = [
    {
      title: '方法',
      dataIndex: 'method',
      key: 'method',
      width: 72,
      render: (val: string) => <span className="ops-mono-chip">{val}</span>,
    },
    {
      title: '访问路径 (Path)',
      dataIndex: 'path',
      key: 'path',
      render: (val: string) => <span className="ops-mono text-xs text-ink-1">{val}</span>,
    },
    {
      title: '调用方 (Principal)',
      dataIndex: 'principal',
      key: 'principal',
      width: 210,
      render: (val: string | null) => <span className="ops-mono text-[11px] text-ink-2">{val || '—'}</span>,
    },
    {
      title: '状态码',
      dataIndex: 'statusCode',
      key: 'statusCode',
      width: 82,
      render: (code: number | null) => (
        <span
          className={`ops-badge ${
            code === 429
              ? 'ops-badge-warn'
              : code != null && code >= 400
                ? 'ops-badge-danger'
                : 'ops-badge-ok'
          }`}
          title={code === 429 ? '今日调用配额已用完，本次未计入今日用量' : undefined}
        >
          {code ?? '—'}
        </span>
      ),
    },
    {
      title: '耗时',
      dataIndex: 'costMs',
      key: 'costMs',
      width: 76,
      render: (ms: number) => <span className="ops-mono text-[11px] text-ink-3">{ms}ms</span>,
    },
    {
      title: '时间',
      dataIndex: 'createTime',
      key: 'createTime',
      width: 155,
      render: (val: string | null) => <span className="ops-mono text-[11px] text-ink-3">{formatTimeShort(val)}</span>,
    },
  ];

  return (
    <div className="flex flex-col gap-4">
      <section className="ops-panel p-4 flex flex-col gap-3">
        <div className="flex items-start justify-between gap-3 flex-wrap">
          <div className="flex flex-col gap-1 min-w-0 flex-1">
            <div className="flex items-center gap-2 flex-wrap">
              <KeyRound size={15} className="text-volt shrink-0" aria-hidden="true" />
              <h2 className="m-0 ops-display text-[16px] font-semibold text-ink-1">
                AI 凭证与调用审计（API Key · Audit）
              </h2>
              <span className="ops-mono-chip">只存 SHA-256 哈希</span>
            </div>
            <p className="m-0 text-xs text-ink-3 leading-relaxed">
              给外部 AI 助手（Claude / Gemini / 反重力）签发一把只读钥匙 (VIEWER API Key)：它只能读可信证据，不能改配置、不能审批高危操作。明文只在生成瞬间展示一次，停用即刻生效，每次调用都会写入审计表 (<code className="ops-mono text-ink-2">ops_api_audit</code>)。
            </p>
          </div>
          {isAdmin && (
            <Button
              size="small"
              icon={<RefreshCw size={13} aria-hidden="true" />}
              loading={loading}
              onClick={() => void loadData()}
            >
              刷新
            </Button>
          )}
        </div>

        {!isAdmin && (
          <Alert
            type="info"
            showIcon
            icon={<ShieldAlert size={14} />}
            message="需要管理员权限 (ADMIN) 才能签发、停用凭证或查看审计明细。你仍可复制下方只读 MCP 接入配置。"
          />
        )}

        {isAdmin && (
          <>
            <div className="flex items-center gap-2 flex-wrap pt-2 border-t border-line-1">
              <Input
                placeholder="凭证名称，如 claude-mcp-readonly"
                value={newName}
                onChange={(e) => setNewName(e.target.value)}
                onPressEnter={() => void handleCreate()}
                style={{ width: 240 }}
                size="small"
                maxLength={64}
              />
              <Select
                size="small"
                value={newRole}
                onChange={setNewRole}
                style={{ width: 250 }}
                options={[
                  { value: 'VIEWER', label: '只读查证据 (VIEWER · 推荐 AI)' },
                  { value: 'ONCALL_SRE', label: '上报通用信号 (ONCALL_SRE)' },
                  { value: 'ADMIN', label: '管理员 (ADMIN · 谨慎)' },
                ]}
              />
              <label className="inline-flex items-center gap-1.5 text-xs text-ink-3">
                <span>每日上限</span>
                <InputNumber
                  size="small"
                  min={0}
                  precision={0}
                  value={newQuota}
                  onChange={(v) => setNewQuota(typeof v === 'number' && v >= 0 ? Math.floor(v) : 0)}
                  style={{ width: 100 }}
                  aria-label="每日调用上限（0 表示不限）"
                />
                <span className="text-[11px]">（0=不限）</span>
              </label>
              <Button
                type="primary"
                size="small"
                icon={<Plus size={13} aria-hidden="true" />}
                loading={creating}
                onClick={() => void handleCreate()}
              >
                生成 API Key
              </Button>
            </div>

            {createdKey && (
              <Alert
                type="success"
                showIcon
                closable
                onClose={() => setCreatedKey(null)}
                message={`已生成「${createdKey.keyName}」— 明文仅显示这一次，请立即复制保存（刷新后不可再看）：`}
                description={
                  <div className="flex items-center gap-2 flex-wrap mt-1">
                    <code className="ops-mono text-xs px-2 py-1 rounded bg-black/30 text-volt break-all">
                      {createdKey.plainKey}
                    </code>
                    <Button
                      size="small"
                      icon={copiedKey === 'new-key' ? <Check size={12} className="text-mint" /> : <Copy size={12} />}
                      onClick={() => void copy('new-key', createdKey.plainKey)}
                    >
                      {copiedKey === 'new-key' ? '已复制' : '复制明文'}
                    </Button>
                  </div>
                }
              />
            )}

            {error && <Alert type="warning" showIcon message={`操作失败：${error}`} />}

            <Table<ApiKeyView>
              rowKey="id"
              size="small"
              loading={loading}
              columns={keyColumns}
              dataSource={keys}
              scroll={{ x: 'max-content' }}
              pagination={false}
              locale={{
                emptyText: (
                  <DashboardEmptyState
                    title="尚未生成任何 API Key"
                    description="先给你的 AI 助手生成一把 VIEWER 只读凭证，再复制下方 MCP 配置即可接入。"
                  />
                ),
              }}
            />
          </>
        )}
      </section>

      <section className="ops-panel p-4 flex flex-col gap-3">
        <div className="flex items-center justify-between gap-2 flex-wrap">
          <div className="flex items-center gap-2">
            <Terminal size={15} className="text-volt" aria-hidden="true" />
            <h3 className="m-0 ops-display text-[15px] font-semibold text-ink-1">
              只读 MCP 接入配置（给 Claude / Gemini / 反重力供证据）
            </h3>
          </div>
          <Button
            size="small"
            icon={copiedKey === 'mcp-json' ? <Check size={12} className="text-mint" /> : <Copy size={12} />}
            onClick={() => void copy('mcp-json', mcpSnippet)}
          >
            {copiedKey === 'mcp-json' ? '已复制配置' : '复制 JSON 配置'}
          </Button>
        </div>
        <p className="m-0 text-xs text-ink-3 leading-relaxed">
          MCP 就是给 AI 助手用的只读接口：让 Cursor、Claude 等工具能查 OpsPilot 的工单和证据，但改不了任何东西。
          仅暴露 3 个严格只读工具：<code className="ops-mono text-ink-2">get_evidence</code>（取工单结论+证据+关联信号）、<code className="ops-mono text-ink-2">list_tickets</code>（查工单列表）、<code className="ops-mono text-ink-2">get_signals</code>（查通用接入信号）。没有任何写配置或审批工具，防止 AI 误操作。
        </p>
        <pre className="ops-code-block !text-xs !p-3 overflow-x-auto m-0">{mcpSnippet}</pre>
      </section>

      {isAdmin && (
        <section className="ops-panel p-4 flex flex-col gap-3">
          <div className="flex items-center justify-between gap-2">
            <h3 className="m-0 ops-display text-[15px] font-semibold text-ink-1">
              最近调用审计记录 (API Key Audit · ops_api_audit)
            </h3>
            <span className="ops-mono text-[11px] text-ink-3">最近 {audits.length} 条</span>
          </div>
          <Table<ApiAuditRecord>
            rowKey="id"
            size="small"
            loading={loading}
            columns={auditColumns}
            dataSource={audits}
            pagination={{ pageSize: 8, hideOnSinglePage: true }}
            locale={{ emptyText: '暂无 API Key 调用审计记录。' }}
          />
        </section>
      )}
    </div>
  );
}
