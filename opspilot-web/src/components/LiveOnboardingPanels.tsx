import { Checkbox, Input } from 'antd';
import {
  AlertTriangle,
  CheckCircle2,
  FolderSearch,
  Globe,
  Lock,
  Radar,
  RefreshCw,
  Server,
  SlidersHorizontal,
  XCircle,
} from 'lucide-react';
import { useCallback, useEffect, useState } from 'react';
import type {
  LocalDiscoveredService,
  LocalDiscoveryResponse,
  ProjectUpsertRequest,
  UrlProbePathResult,
  UrlProbeResponse,
} from '../types/opspilot';

const TYPE_OPTIONS: ReadonlyArray<{ value: string; label: string }> = [
  { value: 'JAVA_SPRING', label: 'Java (Spring)' },
  { value: 'PYTHON', label: 'Python' },
  { value: 'NODE', label: 'Node.js' },
  { value: 'GO', label: 'Go' },
  { value: 'GENERIC', label: '通用项目' },
];

const TYPE_LABELS: Record<string, string> = Object.fromEntries(
  TYPE_OPTIONS.map((item) => [item.value, item.label]),
);

function shortPath(fullUrl: string | undefined | null): string {
  if (!fullUrl) return '';
  try {
    const u = new URL(fullUrl);
    return u.pathname + u.search;
  } catch {
    return fullUrl;
  }
}

function buildDraftRequestFromDiscovered(
  item: LocalDiscoveredService,
  customName: string,
  customKey: string,
  patrolEnabled = true,
): ProjectUpsertRequest {
  const endpoint = item.healthFound && item.healthUrl ? item.healthUrl : item.endpoint;
  const baseUrl = item.protocol === 'HTTP' ? item.endpoint.replace(/\/+$/, '') : null;
  return {
    projectKey: customKey.trim() || item.projectKey,
    displayName: customName.trim() || item.name,
    projectType: item.projectType || 'GENERIC',
    sourceMode: 'NONE',
    repoRoot: null,
    gitRepoUrl: null,
    gitBranch: 'main',
    basePackage: null,
    topology: [
      {
        id: 'primary',
        name: customName.trim() || item.name,
        domain: item.domain || 'APP',
        protocol: item.protocol || 'HTTP',
        endpoint,
        containerName: item.containerName,
        accept4xxAsAlive: false,
        dependsOn: [],
        dockerHint: item.containerName ? `docker start ${item.containerName}` : '',
      },
    ],
    logSources: [],
    probeConfig:
      item.healthFound || item.metricsFound
        ? {
            actuatorHealthUrl: item.healthUrl,
            metricsUrl: item.metricsUrl,
          }
        : null,
    patrolEnabled,
    patrolIntervalSec: 60,
    remediationWebhooks: [],
    enabled: true,
    signalConfig:
      baseUrl && (item.healthFound || item.metricsFound)
        ? {
            serverBaseUrl: baseUrl,
            healthUrl: item.healthUrl,
            logsUrl: null,
            metricsUrl: item.metricsUrl,
            ingestSource: 'health',
            collectMode: 'PULL',
            intervalSec: 60,
          }
        : null,
  };
}

interface AutoDiscoverPanelProps {
  active: boolean;
  onDiscoverLocal: () => Promise<LocalDiscoveryResponse>;
  onQuickSave: (payload: ProjectUpsertRequest) => Promise<void>;
  onDiscoverDirectory: (repoRoot: string) => Promise<void>;
  onApplyToManual?: (payload: ProjectUpsertRequest) => void;
  onSwitchToManual: () => void;
  onSwitchToProbe: () => void;
  discoverPath: string;
  setDiscoverPath: (val: string) => void;
  discoveringDir: boolean;
  discoveredFiles: string[];
}

export function AutoDiscoverPanel({
  active,
  onDiscoverLocal,
  onQuickSave,
  onDiscoverDirectory,
  onApplyToManual,
  onSwitchToManual,
  onSwitchToProbe,
  discoverPath,
  setDiscoverPath,
  discoveringDir,
  discoveredFiles,
}: AutoDiscoverPanelProps) {
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<LocalDiscoveryResponse | null>(null);
  const [hasScanned, setHasScanned] = useState(false);
  const [picked, setPicked] = useState<LocalDiscoveredService | null>(null);
  const [customName, setCustomName] = useState('');
  const [customKey, setCustomKey] = useState('');
  const [patrolEnabled, setPatrolEnabled] = useState(true);
  const [saving, setSaving] = useState(false);

  const runScan = useCallback(async () => {
    setLoading(true);
    setError(null);
    setHasScanned(true);
    try {
      setResult(await onDiscoverLocal());
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setLoading(false);
    }
  }, [onDiscoverLocal]);

  useEffect(() => {
    if (active && !hasScanned && !loading) {
      void runScan();
    }
  }, [active, hasScanned, loading, runScan]);

  const handleSelectCandidate = (item: LocalDiscoveredService) => {
    setPicked(item);
    setCustomName(item.name);
    setCustomKey(item.projectKey);
    setError(null);
  };

  const handleConfirmPicked = async () => {
    if (!picked) return;
    setSaving(true);
    setError(null);
    try {
      await onQuickSave(buildDraftRequestFromDiscovered(picked, customName, customKey, patrolEnabled));
      setPicked(null);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setSaving(false);
    }
  };

  return (
    <div className="flex flex-col gap-3">
      <div className="rounded-[16px] border border-line-1 bg-code p-3.5 flex items-center justify-between gap-3 flex-wrap">
        <div className="flex flex-col gap-0.5 min-w-0 flex-1">
          <div className="text-xs font-semibold text-volt flex items-center gap-1.5">
            <Radar size={13} aria-hidden="true" />
            <span>本机运行中的服务</span>
          </div>
          <span className="text-[11.5px] text-ink-3 leading-relaxed">
            {result?.dockerNote || '自动扫描本机容器与常见端口，点选直接接入。'}
          </span>
        </div>
        <button
          type="button"
          className="ops-btn-ghost !min-h-[32px] !text-xs shrink-0"
          disabled={loading}
          onClick={() => void runScan()}
        >
          <RefreshCw size={12} className={loading ? 'motion-safe:animate-spin' : ''} aria-hidden="true" />
          <span>{loading ? '扫描中...' : '重新扫描'}</span>
        </button>
      </div>

      {error && (
        <div role="alert" className="rounded-[12px] px-3 py-2 bg-[rgba(255,91,51,0.12)] border border-[rgba(255,91,51,0.40)] text-flame text-xs">
          {error}
        </div>
      )}

      {picked && (
        <div className="ops-probe-card ops-probe-card-ready" data-testid="local-picked-card">
          <div className="flex items-center justify-between gap-2 flex-wrap">
            <div className="flex items-center gap-2 flex-wrap">
              <CheckCircle2 size={15} className="text-mint shrink-0" aria-hidden="true" />
              <span className="text-xs font-semibold text-ink-1">{picked.name}</span>
              <span className="ops-badge ops-badge-neutral">{TYPE_LABELS[picked.projectType] || '通用项目'}</span>
            </div>
            <button type="button" className="ops-btn-text !min-h-[26px] !text-xs" onClick={() => setPicked(null)}>
              换一个
            </button>
          </div>
          <div className="ops-mono text-[11px] text-ink-2 break-all">{picked.endpoint}</div>
          <div className="flex items-center gap-2 flex-wrap text-xs">
            <span className={picked.healthFound ? 'text-mint' : 'text-ink-3'}>
              {picked.healthFound ? '健康 ✓' : '健康 · 可稍后补'}
            </span>
            <span className={picked.metricsFound ? 'text-mint' : 'text-ink-3'}>
              {picked.metricsFound ? '指标 ✓' : '指标 · 可稍后补'}
            </span>
          </div>
          <label className="flex items-center gap-2 text-xs text-ink-2 select-none cursor-pointer">
            <Checkbox
              data-testid="discover-patrol-checkbox"
              checked={patrolEnabled}
              onChange={(e) => setPatrolEnabled(e.target.checked)}
            />
            <span>同时开启自动盯梢（每 60 秒检查一次，可随时关闭）</span>
          </label>
          <div className="flex items-center gap-2 flex-wrap">
            <button type="button" className="ops-btn-volt !min-h-[34px] !text-xs" disabled={saving} onClick={() => void handleConfirmPicked()}>
              {saving ? '接入中...' : '确认接入'}
            </button>
            {onApplyToManual && (
              <button
                type="button"
                className="ops-btn-ghost !min-h-[34px] !text-xs"
                onClick={() => onApplyToManual(buildDraftRequestFromDiscovered(picked, customName, customKey, patrolEnabled))}
              >
                <SlidersHorizontal size={12} aria-hidden="true" />
                <span>手动调整</span>
              </button>
            )}
          </div>
          <details className="ops-disclosure">
            <summary>修改名称或代号</summary>
            <div className="ops-disclosure-body grid grid-cols-1 sm:grid-cols-2 gap-2.5">
              <div className="ops-field">
                <label className="ops-field-label" htmlFor="auto-picked-name">项目名称</label>
                <Input id="auto-picked-name" size="small" value={customName} onChange={(e) => setCustomName(e.target.value)} />
              </div>
              <div className="ops-field">
                <label className="ops-field-label" htmlFor="auto-picked-key">项目代号</label>
                <Input id="auto-picked-key" size="small" className="ops-mono" autoCorrect="off" autoCapitalize="none" spellCheck={false} value={customKey} onChange={(e) => setCustomKey(e.target.value)} />
              </div>
            </div>
          </details>
        </div>
      )}

      {loading && !result ? (
        <div className="rounded-[14px] border border-line-1 bg-surface-2 p-5 text-center text-xs text-ink-3">
          正在扫描本机容器与常用端口...
        </div>
      ) : result && result.candidates.length === 0 ? (
        <div className="rounded-[14px] border border-dashed border-line-2 p-4 text-center flex flex-col items-center gap-2">
          <span className="text-xs text-ink-2">暂未扫描到可用服务</span>
          <span className="text-[11.5px] text-ink-3">如果是云端或自定义端口，切到「自动识别」粘贴地址即可。</span>
          <div className="flex items-center gap-2 pt-1">
            <button type="button" className="ops-btn-volt !min-h-[30px] !text-xs" onClick={onSwitchToProbe}>
              <Globe size={12} aria-hidden="true" />
              <span>去自动识别</span>
            </button>
            <button type="button" className="ops-btn-ghost !min-h-[30px] !text-xs" onClick={onSwitchToManual}>
              <SlidersHorizontal size={12} aria-hidden="true" />
              <span>手动调整</span>
            </button>
          </div>
        </div>
      ) : (
        <div className="flex flex-col gap-2" data-testid="local-discovery-list">
          {result?.candidates.map((item) => (
            <div
              key={item.candidateId}
              className={`rounded-[14px] border p-3 flex items-center justify-between gap-3 flex-wrap ${
                item.isSelf
                  ? 'border-line-1 bg-surface opacity-65'
                  : picked?.candidateId === item.candidateId
                    ? 'border-[rgba(200,247,81,0.5)] bg-[rgba(200,247,81,0.06)]'
                    : 'border-line-2 bg-surface-2'
              }`}
            >
              <div className="flex flex-col gap-1 min-w-0 flex-1">
                <div className="flex items-center gap-2 flex-wrap">
                  <Server size={13} className={item.healthFound ? 'text-mint' : 'text-ink-3'} aria-hidden="true" />
                  <span className="text-xs font-semibold text-ink-1">{item.name}</span>
                  <span className="ops-badge ops-badge-neutral">{item.domain} · {item.protocol}</span>
                  {item.healthFound && <span className="ops-badge ops-badge-ok">健康 ✓</span>}
                  {item.metricsFound && <span className="ops-badge ops-badge-volt">指标 ✓</span>}
                  {item.isSelf && <span className="ops-badge ops-badge-neutral">平台自身</span>}
                </div>
                <div className="ops-mono text-[11px] text-ink-2 break-all">{item.endpoint}</div>
                <div className="text-[11px] text-ink-3">{item.summary}</div>
              </div>
              {!item.isSelf && (
                <button
                  type="button"
                  className="ops-btn-ghost !min-h-[30px] !text-xs shrink-0"
                  onClick={() => handleSelectCandidate(item)}
                >
                  <span>选择接入</span>
                </button>
              )}
            </div>
          ))}
        </div>
      )}

      <details className="ops-disclosure">
        <summary>扫描本机项目代码文件夹</summary>
        <div className="ops-disclosure-body flex flex-col gap-2">
          <div className="flex items-center gap-2">
            <Input
              className="ops-mono"
              placeholder="例如：/workspace/targets/my-project"
              aria-label="本机项目文件夹路径"
              autoCorrect="off"
              autoCapitalize="none"
              spellCheck={false}
              value={discoverPath}
              onChange={(e) => setDiscoverPath(e.target.value)}
            />
            <button
              type="button"
              className="ops-btn-ghost !min-h-[32px] !text-xs shrink-0"
              disabled={discoveringDir}
              onClick={() => void onDiscoverDirectory(discoverPath)}
            >
              <FolderSearch size={13} aria-hidden="true" />
              <span>{discoveringDir ? '扫描中...' : '扫描目录'}</span>
            </button>
          </div>
          {discoveredFiles.length > 0 && (
            <div className="text-xs text-ink-3">
              已找到配置：<code className="ops-mono text-ink-2">{discoveredFiles.slice(0, 6).join(', ')}</code>
            </div>
          )}
        </div>
      </details>
    </div>
  );
}

interface SmartProbePanelProps {
  onProbeUrl: (url: string) => Promise<UrlProbeResponse>;
  onQuickSave: (payload: ProjectUpsertRequest) => Promise<void>;
  onApplyDraftToManual: (res: UrlProbeResponse, overrideProjectType?: string) => void;
  onSwitchToManual: () => void;
  initialUrl?: string;
  autoProbeSeq?: number;
}

function summarizeProbeRow(
  kind: 'HEALTH' | 'METRICS' | 'LOGS',
  paths: UrlProbePathResult[],
): { state: 'ok' | 'auth' | 'missing'; badge: string; detail: string } {
  const matched = paths.find((p) => p.kind === kind && p.matched);
  if (matched) {
    return {
      state: 'ok',
      badge: '✓ 已找到',
      detail: kind === 'LOGS' ? `${shortPath(matched.url)}（不回显正文）` : shortPath(matched.url),
    };
  }
  const authHit =
    paths.find((p) => p.kind === kind && p.authRequired) ||
    (kind === 'HEALTH'
      ? paths.find((p) => p.authRequired && p.url.toLowerCase().includes('/actuator'))
      : undefined);
  if (authHit) {
    return {
      state: 'auth',
      badge: '需要令牌',
      detail: `${shortPath(authHit.url)} · 可稍后在手动调整中补`,
    };
  }
  return {
    state: 'missing',
    badge: kind === 'HEALTH' ? '未找到' : '✗ 可稍后补',
    detail:
      kind === 'HEALTH'
        ? '未检测到标准健康接口'
        : kind === 'METRICS'
          ? '可选，后续可补 /metrics 或 PUSH'
          : '可选，后续可补 /logs 或 PUSH',
  };
}

export function SmartProbePanel({
  onProbeUrl,
  onQuickSave,
  onApplyDraftToManual,
  onSwitchToManual,
  initialUrl = '',
  autoProbeSeq = 0,
}: SmartProbePanelProps) {
  const [urlInput, setUrlInput] = useState(initialUrl);
  const [urlError, setUrlError] = useState<string | null>(null);
  const [probing, setProbing] = useState(false);
  const [probeError, setProbeError] = useState<string | null>(null);
  const [result, setResult] = useState<UrlProbeResponse | null>(null);
  const [chosenType, setChosenType] = useState('');
  const [typeError, setTypeError] = useState<string | null>(null);
  const [customName, setCustomName] = useState('');
  const [customKey, setCustomKey] = useState('');
  const [patrolEnabled, setPatrolEnabled] = useState(true);
  const [saving, setSaving] = useState(false);

  const isTypeConfident = Boolean(result && (result.typeConfident ?? result.inferredProjectType !== 'GENERIC'));

  const runProbeFor = useCallback(async (rawUrl: string) => {
    const trimmed = rawUrl.trim();
    if (!trimmed) {
      setUrlError('请先粘贴服务地址，例如 https://api.example.com 或 http://127.0.0.1:8080');
      return;
    }
    setUrlError(null);
    setProbeError(null);
    setTypeError(null);
    setProbing(true);
    try {
      const res = await onProbeUrl(trimmed);
      setResult(res);
      const confident = res.typeConfident ?? res.inferredProjectType !== 'GENERIC';
      setChosenType(confident ? res.inferredProjectType : '');
      if (res.draft) {
        setCustomName(res.draft.displayName);
        setCustomKey(res.draft.projectKey);
      }
    } catch (err) {
      setResult(null);
      setProbeError(err instanceof Error ? err.message : String(err));
    } finally {
      setProbing(false);
    }
  }, [onProbeUrl]);

  const handleProbe = async () => {
    await runProbeFor(urlInput);
  };

  useEffect(() => {
    if (autoProbeSeq > 0 && initialUrl.trim()) {
      setUrlInput(initialUrl);
      void runProbeFor(initialUrl);
    }
  }, [autoProbeSeq, initialUrl, runProbeFor]);

  const handleConfirmProbe = async () => {
    if (!result?.draft) return;
    if (!isTypeConfident && !chosenType) {
      setTypeError('系统判不准项目类型，请先在下方选一个类型（或点「手动调整」）。');
      return;
    }
    setSaving(true);
    setProbeError(null);
    setTypeError(null);
    try {
      const d = result.draft;
      await onQuickSave({
        projectKey: customKey.trim() || d.projectKey,
        displayName: customName.trim() || d.displayName,
        projectType: chosenType || d.projectType || 'GENERIC',
        sourceMode: d.sourceMode || 'NONE',
        repoRoot: null,
        gitRepoUrl: null,
        gitBranch: 'main',
        basePackage: null,
        topology: d.topology,
        logSources: d.logSources,
        probeConfig:
          d.signalConfig?.healthUrl || d.signalConfig?.metricsUrl
            ? {
                actuatorHealthUrl: d.signalConfig?.healthUrl ?? null,
                metricsUrl: d.signalConfig?.metricsUrl ?? null,
              }
            : null,
        patrolEnabled,
        patrolIntervalSec: 60,
        remediationWebhooks: [],
        enabled: true,
        signalConfig: d.signalConfig,
      });
    } catch (err) {
      setProbeError(err instanceof Error ? err.message : String(err));
    } finally {
      setSaving(false);
    }
  };

  const healthRow = result ? summarizeProbeRow('HEALTH', result.probedPaths) : null;
  const metricsRow = result ? summarizeProbeRow('METRICS', result.probedPaths) : null;
  const logsRow = result ? summarizeProbeRow('LOGS', result.probedPaths) : null;
  const detailPaths = result
    ? result.probedPaths.filter((p) => p.matched || p.authRequired || p.htmlPage || p.kind === 'ROOT')
    : [];

  return (
    <div className="flex flex-col gap-4">
      <div className="ops-probe-bar">
        <div className="ops-field">
          <label className="ops-field-label" htmlFor="smart-probe-url">服务地址</label>
          <div className="flex items-center gap-2.5 flex-wrap sm:flex-nowrap">
            <Input
              id="smart-probe-url"
              size="large"
              className="ops-mono !rounded-[12px]"
              inputMode="url"
              enterKeyHint="go"
              autoCorrect="off"
              autoCapitalize="none"
              spellCheck={false}
              aria-invalid={Boolean(urlError)}
              aria-describedby="smart-probe-help"
              placeholder="粘贴服务地址，如 https://api.example.com"
              value={urlInput}
              onChange={(e) => {
                setUrlInput(e.target.value);
                if (urlError) setUrlError(null);
              }}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
                  e.preventDefault();
                  void handleProbe();
                }
              }}
            />
            <button
              type="button"
              className="ops-btn-volt !min-h-[40px] !px-5 !rounded-[12px] !text-[13px] shrink-0"
              disabled={probing}
              onClick={() => void handleProbe()}
            >
              <Globe size={14} aria-hidden="true" />
              <span>{probing ? '识别中...' : '自动识别'}</span>
            </button>
          </div>
          <span id="smart-probe-help" className="text-[11.5px] text-ink-3">
            填一个地址即可自动识别服务状态、指标与日志。
          </span>
        </div>
        {urlError && <div role="alert" className="text-xs text-flame">{urlError}</div>}
      </div>

      {probeError && (
        <div role="alert" className="rounded-[14px] px-3.5 py-2.5 bg-[rgba(255,91,51,0.12)] border border-[rgba(255,91,51,0.40)] text-flame text-xs">
          {probeError}
        </div>
      )}

      {result && (
        <div
          aria-live="polite"
          data-testid="smart-probe-result"
          className={`ops-probe-card ${
            !result.reachable
              ? 'ops-probe-card-error'
              : isTypeConfident && result.overallVerdict === 'READY'
                ? 'ops-probe-card-ready'
                : 'ops-probe-card-uncertain'
          }`}
        >
          <div className="flex items-start justify-between gap-3 flex-wrap">
            <div className="flex flex-col gap-1 min-w-0">
              <div className="flex items-center gap-2 flex-wrap">
                {!result.reachable ? (
                  <XCircle size={16} className="text-flame shrink-0" aria-hidden="true" />
                ) : isTypeConfident ? (
                  <CheckCircle2 size={16} className="text-mint shrink-0" aria-hidden="true" />
                ) : (
                  <AlertTriangle size={16} className="text-amber shrink-0" aria-hidden="true" />
                )}
                <span className="text-[14px] font-semibold text-ink-1">
                  {!result.reachable
                    ? '当前地址无法连通'
                    : isTypeConfident
                      ? TYPE_LABELS[result.inferredProjectType] || result.inferredProjectType
                      : '判不准项目类型'}
                </span>
                {result.reachable && (
                  <span className={`ops-badge ${isTypeConfident ? 'ops-badge-ok' : 'ops-badge-warn'}`}>
                    {isTypeConfident
                      ? result.typeConfidence === 'MEDIUM' ? '自动推测' : '自动识别'
                      : '请手动选择'}
                  </span>
                )}
              </div>
              <span className="text-xs text-ink-3">
                {result.typeReason || (result.reachable ? '已完成接口扫描，请确认接入信息' : '未收到任何 HTTP 响应')}
              </span>
            </div>
            <span className="ops-mono text-[11px] text-ink-3 break-all">{result.baseUrl}</span>
          </div>

          {result.reachable && !isTypeConfident && (
            <fieldset className="ops-type-fieldset" data-testid="uncertain-type-picker">
              <legend className="ops-type-legend">请选择项目类型（不替你瞎猜）</legend>
              <div className="ops-type-grid">
                {TYPE_OPTIONS.map((opt) => (
                  <label key={opt.value} className="ops-type-pill">
                    <input
                      type="radio"
                      name="probe-project-type"
                      value={opt.value}
                      checked={chosenType === opt.value}
                      onChange={() => {
                        setChosenType(opt.value);
                        if (typeError) setTypeError(null);
                      }}
                    />
                    <span>{opt.label}</span>
                  </label>
                ))}
              </div>
              {typeError && <div role="alert" className="text-xs text-flame mt-2">{typeError}</div>}
            </fieldset>
          )}

          {result.reachable && healthRow && metricsRow && logsRow && (
            <div className="ops-probe-rows">
              {([
                ['健康', healthRow],
                ['指标', metricsRow],
                ['日志', logsRow],
              ] as const).map(([label, row]) => (
                <div key={label} className="ops-probe-row">
                  <div className="flex items-center gap-2.5 min-w-0">
                    {row.state === 'ok' ? (
                      <CheckCircle2 size={15} className="text-mint shrink-0" aria-hidden="true" />
                    ) : row.state === 'auth' ? (
                      <Lock size={15} className="text-amber shrink-0" aria-hidden="true" />
                    ) : (
                      <XCircle size={15} className="text-ink-3 shrink-0" aria-hidden="true" />
                    )}
                    <span className="text-[13px] font-medium text-ink-1 shrink-0">{label}</span>
                    <span className="ops-mono text-[11.5px] text-ink-3 truncate">{row.detail}</span>
                  </div>
                  <span
                    className={`ops-badge shrink-0 ${
                      row.state === 'ok' ? 'ops-badge-ok' : row.state === 'auth' ? 'ops-badge-warn' : 'ops-badge-neutral'
                    }`}
                  >
                    {row.badge}
                  </span>
                </div>
              ))}
            </div>
          )}

          {result.draft ? (
            <div className="flex flex-col gap-2.5 pt-0.5">
              <label className="flex items-center gap-2 text-xs text-ink-2 select-none cursor-pointer">
                <Checkbox
                  data-testid="probe-patrol-checkbox"
                  checked={patrolEnabled}
                  onChange={(e) => setPatrolEnabled(e.target.checked)}
                />
                <span>同时开启自动盯梢（每 60 秒检查一次，可随时关闭）</span>
              </label>
              <div className="flex items-center gap-2.5 flex-wrap">
                <button
                  type="button"
                  className="ops-btn-volt !min-h-[38px] !px-5 !rounded-[12px] !text-[13px]"
                  disabled={saving}
                  data-testid="probe-confirm-btn"
                  onClick={() => void handleConfirmProbe()}
                >
                  {saving ? '接入中...' : '确认接入'}
                </button>
                <button
                  type="button"
                  className="ops-btn-ghost !min-h-[38px] !px-4 !rounded-[12px] !text-[13px]"
                  data-testid="probe-manual-btn"
                  onClick={() => onApplyDraftToManual(result, chosenType || undefined)}
                >
                  <SlidersHorizontal size={13} aria-hidden="true" />
                  <span>手动调整</span>
                </button>
              </div>
            </div>
          ) : (
            <div className="flex items-center gap-2.5 flex-wrap">
              <button
                type="button"
                className="ops-btn-ghost !min-h-[36px] !px-4 !rounded-[12px] !text-xs"
                onClick={onSwitchToManual}
              >
                <SlidersHorizontal size={13} aria-hidden="true" />
                <span>手动调整</span>
              </button>
            </div>
          )}

          <details className="ops-disclosure">
            <summary>
              {result.reachable ? '修改名称 / 查看识别依据与补充建议' : '查看排查建议'}
            </summary>
            <div className="ops-disclosure-body flex flex-col gap-3">
              {result.draft && (
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
                  <div className="ops-field">
                    <label className="ops-field-label" htmlFor="probe-draft-name">项目名称</label>
                    <Input id="probe-draft-name" size="small" value={customName} onChange={(e) => setCustomName(e.target.value)} />
                  </div>
                  <div className="ops-field">
                    <label className="ops-field-label" htmlFor="probe-draft-key">项目代号</label>
                    <Input id="probe-draft-key" size="small" className="ops-mono" autoCorrect="off" autoCapitalize="none" spellCheck={false} value={customKey} onChange={(e) => setCustomKey(e.target.value)} />
                  </div>
                </div>
              )}
              {result.detectedSignals && result.detectedSignals.length > 0 && (
                <div className="text-xs text-ink-2">
                  识别依据：{result.detectedSignals.join('、')}
                </div>
              )}
              {(result.missingItems.length > 0 || result.suggestions.length > 0) && (
                <div className="flex flex-col gap-1 text-xs text-ink-3">
                  <div className="font-semibold text-amber">缺什么、怎么补</div>
                  <ul className="m-0 pl-4 flex flex-col gap-1">
                    {result.missingItems.map((m, i) => <li key={`m-${i}`} className="text-ink-2">{m}</li>)}
                    {result.suggestions.map((s, i) => <li key={`s-${i}`}>{s}</li>)}
                  </ul>
                </div>
              )}
              {detailPaths.length > 0 && (
                <div className="flex flex-col gap-1 text-[11px] text-ink-3 border-t border-line-1 pt-2">
                  {detailPaths.map((p) => (
                    <div key={p.url} className="ops-mono break-all">
                      {shortPath(p.url)} — {p.summary} ({p.latencyMs}ms)
                    </div>
                  ))}
                </div>
              )}
            </div>
          </details>
        </div>
      )}
    </div>
  );
}
