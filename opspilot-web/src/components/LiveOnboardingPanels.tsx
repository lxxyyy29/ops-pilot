import { Input } from 'antd';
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
  UrlProbeResponse,
} from '../types/opspilot';

function buildDraftRequestFromDiscovered(
  item: LocalDiscoveredService,
  customName: string,
  customKey: string,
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
        accept4xxAsAlive: true,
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
    patrolEnabled: false,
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
  const [saving, setSaving] = useState(false);

  const runScan = useCallback(async () => {
    setLoading(true);
    setError(null);
    setHasScanned(true);
    try {
      const res = await onDiscoverLocal();
      setResult(res);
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
      await onQuickSave(buildDraftRequestFromDiscovered(picked, customName, customKey));
      setPicked(null);
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setSaving(false);
    }
  };

  return (
    <div className="flex flex-col gap-3">
      <div className="rounded-[10px] border border-line-1 bg-code p-3 flex items-center justify-between gap-3 flex-wrap">
        <div className="flex flex-col gap-0.5 min-w-0 flex-1">
          <div className="text-xs font-semibold text-volt flex items-center gap-1.5">
            <Radar size={13} aria-hidden="true" />
            <span>扫描本机正在运行的服务（点选零填写）</span>
          </div>
          <span className="text-[11.5px] text-ink-3 leading-relaxed">
            {result?.dockerNote || '自动检查本机 Docker 容器与常见应用/数据库端口，点一下就能直接接入。'}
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
        <div
          role="alert"
          className="rounded-[10px] px-3 py-2 bg-[rgba(255,91,51,0.12)] border border-[rgba(255,91,51,0.40)] text-flame text-xs"
        >
          {error}
        </div>
      )}

      {picked && (
        <div className="rounded-[10px] border border-[rgba(200,247,81,0.45)] bg-[rgba(200,247,81,0.06)] p-3 flex flex-col gap-2.5">
          <div className="flex items-center justify-between gap-2 flex-wrap">
            <span className="text-xs font-semibold text-volt">
              已选：{picked.endpoint}（只需确认名称即可接入，无需手填地址）
            </span>
            <button type="button" className="ops-btn-text !min-h-[26px] !text-xs" onClick={() => setPicked(null)}>
              换一个
            </button>
          </div>
          <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
            <div className="ops-field">
              <label className="ops-field-label" htmlFor="auto-picked-name">项目名称</label>
              <Input
                id="auto-picked-name"
                size="small"
                value={customName}
                onChange={(e) => setCustomName(e.target.value)}
              />
            </div>
            <div className="ops-field">
              <label className="ops-field-label" htmlFor="auto-picked-key">项目代号</label>
              <Input
                id="auto-picked-key"
                size="small"
                className="ops-mono"
                autoCorrect="off"
                autoCapitalize="none"
                spellCheck={false}
                value={customKey}
                onChange={(e) => setCustomKey(e.target.value)}
              />
            </div>
          </div>
          <div className="flex items-center gap-2 flex-wrap">
            <button
              type="button"
              className="ops-btn-volt !min-h-[32px] !text-xs"
              disabled={saving}
              onClick={() => void handleConfirmPicked()}
            >
              {saving ? '接入中...' : '确认并接入'}
            </button>
            <span className="text-[11px] text-ink-3">
              {picked.healthFound ? '已自动绑定健康检查地址' : '先按当前地址连通监测，后续可在高级模式补日志/指标'}
            </span>
          </div>
        </div>
      )}

      {loading && !result ? (
        <div className="rounded-[10px] border border-line-1 bg-surface-2 p-5 text-center text-xs text-ink-3">
          正在扫描本机容器与常用端口...
        </div>
      ) : result && result.candidates.length === 0 ? (
        <div className="rounded-[10px] border border-dashed border-line-2 p-4 text-center flex flex-col items-center gap-2">
          <span className="text-xs text-ink-2">暂未扫描到可用服务</span>
          <span className="text-[11.5px] text-ink-3">
            如果是云服务器或自定义端口，直接切到「粘贴地址智能探测」填网址即可。
          </span>
          <div className="flex items-center gap-2 pt-1">
            <button type="button" className="ops-btn-volt !min-h-[30px] !text-xs" onClick={onSwitchToProbe}>
              <Globe size={12} aria-hidden="true" />
              <span>去粘贴地址探测</span>
            </button>
            <button type="button" className="ops-btn-ghost !min-h-[30px] !text-xs" onClick={onSwitchToManual}>
              <SlidersHorizontal size={12} aria-hidden="true" />
              <span>手动配置</span>
            </button>
          </div>
        </div>
      ) : (
        <div className="flex flex-col gap-2" data-testid="local-discovery-list">
          {result?.candidates.map((item) => (
            <div
              key={item.candidateId}
              className={`rounded-[10px] border p-3 flex items-center justify-between gap-3 flex-wrap ${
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
                  <span className="ops-badge ops-badge-neutral">{item.source === 'DOCKER' ? 'Docker' : '端口扫描'}</span>
                  {item.healthFound && <span className="ops-badge ops-badge-ok">发现健康接口</span>}
                  {item.metricsFound && <span className="ops-badge ops-badge-volt">发现指标</span>}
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
                  <span>一键接入</span>
                </button>
              )}
            </div>
          ))}
        </div>
      )}

      <details className="ops-disclosure">
        <summary>或扫描本机项目代码文件夹（自动读取 docker-compose / application.yml）</summary>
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
  onApplyDraftToManual: (res: UrlProbeResponse) => void;
  onSwitchToManual: () => void;
}

export function SmartProbePanel({
  onProbeUrl,
  onQuickSave,
  onApplyDraftToManual,
  onSwitchToManual,
}: SmartProbePanelProps) {
  const [urlInput, setUrlInput] = useState('');
  const [urlError, setUrlError] = useState<string | null>(null);
  const [probing, setProbing] = useState(false);
  const [probeError, setProbeError] = useState<string | null>(null);
  const [result, setResult] = useState<UrlProbeResponse | null>(null);
  const [customName, setCustomName] = useState('');
  const [customKey, setCustomKey] = useState('');
  const [saving, setSaving] = useState(false);

  const handleProbe = async () => {
    const trimmed = urlInput.trim();
    if (!trimmed) {
      setUrlError('请粘贴服务地址，例如 http://demo-service:18080 或 https://api.example.com');
      return;
    }
    setUrlError(null);
    setProbeError(null);
    setProbing(true);
    try {
      const res = await onProbeUrl(trimmed);
      setResult(res);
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
  };

  const handleConfirmProbe = async () => {
    if (!result?.draft) return;
    setSaving(true);
    setProbeError(null);
    try {
      const d = result.draft;
      await onQuickSave({
        projectKey: customKey.trim() || d.projectKey,
        displayName: customName.trim() || d.displayName,
        projectType: d.projectType || 'GENERIC',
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
        patrolEnabled: false,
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

  return (
    <div className="flex flex-col gap-3">
      <div className="rounded-[10px] border border-line-1 bg-code p-3.5 flex flex-col gap-2">
        <div className="ops-field">
          <label className="ops-field-label" htmlFor="smart-probe-url">
            只需粘贴一个服务地址（自动试探 /actuator/health、/health、/metrics、/logs/tail 等路径）
          </label>
          <div className="flex items-center gap-2">
            <Input
              id="smart-probe-url"
              className="ops-mono"
              inputMode="url"
              autoCorrect="off"
              autoCapitalize="none"
              spellCheck={false}
              aria-invalid={Boolean(urlError)}
              aria-describedby="smart-probe-help"
              placeholder="例如：http://demo-service:18080 或 https://api.example.com"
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
              className="ops-btn-volt !min-h-[32px] !text-xs shrink-0"
              disabled={probing}
              onClick={() => void handleProbe()}
            >
              <Globe size={13} aria-hidden="true" />
              <span>{probing ? '探测中...' : '开始探测'}</span>
            </button>
          </div>
          <span id="smart-probe-help" className="text-[11px] text-ink-3">
            提示：OpsPilot 若运行在 Docker 内，访问宿主机服务请用 <code className="ops-mono text-ink-2">http://host.docker.internal:端口</code> 或容器名。
          </span>
        </div>
        {urlError && <div role="alert" className="text-xs text-flame">{urlError}</div>}
      </div>

      {probeError && (
        <div
          role="alert"
          className="rounded-[10px] px-3 py-2 bg-[rgba(255,91,51,0.12)] border border-[rgba(255,91,51,0.40)] text-flame text-xs"
        >
          {probeError}
        </div>
      )}

      {result && (
        <div className="flex flex-col gap-3" data-testid="smart-probe-result">
          <div
            className={`rounded-[10px] border px-3.5 py-2.5 flex items-center justify-between gap-2 flex-wrap ${
              result.overallVerdict === 'READY'
                ? 'border-[rgba(63,207,142,0.42)] bg-[rgba(63,207,142,0.08)]'
                : result.overallVerdict === 'PARTIAL'
                  ? 'border-[rgba(245,165,36,0.42)] bg-[rgba(245,165,36,0.08)]'
                  : 'border-[rgba(242,88,62,0.42)] bg-[rgba(242,88,62,0.08)]'
            }`}
          >
            <div className="flex items-center gap-2 text-xs font-semibold">
              {result.overallVerdict === 'READY' ? (
                <CheckCircle2 size={14} className="text-mint" aria-hidden="true" />
              ) : result.overallVerdict === 'PARTIAL' ? (
                <AlertTriangle size={14} className="text-amber" aria-hidden="true" />
              ) : (
                <XCircle size={14} className="text-flame" aria-hidden="true" />
              )}
              <span className="text-ink-1">
                {result.overallVerdict === 'READY'
                  ? `已找到健康监控接口（推断类型：${result.inferredProjectType}），可直接接入`
                  : result.overallVerdict === 'PARTIAL'
                    ? '服务可以连通，但缺少部分标准监控接口'
                    : '当前地址无法连通'}
              </span>
            </div>
            <span className="ops-mono text-[11px] text-ink-3">{result.baseUrl}</span>
          </div>

          {/* 探到的路径清单 */}
          <div className="rounded-[10px] border border-line-1 bg-code p-3 flex flex-col gap-1.5">
            <div className="text-[11px] text-ink-3 font-semibold mb-0.5">
              探测明细（仅展示命中项、需鉴权项与 HTML 误判项；未响应路径已折叠）
            </div>
            {result.probedPaths
              .filter((p) => p.matched || p.authRequired || p.htmlPage || p.kind === 'ROOT')
              .map((p) => (
                <div key={p.url} className="flex items-start gap-2 text-xs leading-relaxed">
                  {p.matched ? (
                    <CheckCircle2 size={13} className="text-mint mt-0.5 shrink-0" aria-hidden="true" />
                  ) : p.authRequired ? (
                    <Lock size={13} className="text-amber mt-0.5 shrink-0" aria-hidden="true" />
                  ) : p.kind === 'ROOT' && p.ok ? (
                    <Globe size={13} className="text-ink-2 mt-0.5 shrink-0" aria-hidden="true" />
                  ) : (
                    <AlertTriangle size={13} className="text-ink-3 mt-0.5 shrink-0" aria-hidden="true" />
                  )}
                  <div className="flex flex-col min-w-0">
                    <span className="ops-mono text-ink-1 break-all">{p.url}</span>
                    <span className="text-[11px] text-ink-3">{p.summary} · {p.latencyMs}ms</span>
                  </div>
                </div>
              ))}
            {result.probedPaths.filter((p) => p.matched || p.authRequired || p.htmlPage || p.kind === 'ROOT').length === 0 && (
              <div className="text-xs text-ink-3">共尝试 {result.probedPaths.length} 个路径，均未收到 HTTP 响应。</div>
            )}
          </div>

          {/* 缺什么、怎么补 */}
          {(result.missingItems.length > 0 || result.suggestions.length > 0) && (
            <div className="rounded-[10px] border border-line-2 bg-surface-2 p-3 flex flex-col gap-2">
              <div className="text-xs font-semibold text-amber">缺什么、怎么补</div>
              {result.missingItems.length > 0 && (
                <ul className="m-0 pl-4 text-xs text-ink-2 flex flex-col gap-1">
                  {result.missingItems.map((m, idx) => (
                    <li key={idx}>{m}</li>
                  ))}
                </ul>
              )}
              {result.suggestions.length > 0 && (
                <ul className="m-0 pl-4 text-[11.5px] text-ink-3 flex flex-col gap-1 border-t border-line-1 pt-2">
                  {result.suggestions.map((s, idx) => (
                    <li key={idx}>{s}</li>
                  ))}
                </ul>
              )}
            </div>
          )}

          {/* 确认接入（仅 reachable 时展示） */}
          {result.draft ? (
            <div className="rounded-[10px] border border-[rgba(200,247,81,0.42)] bg-[rgba(200,247,81,0.06)] p-3 flex flex-col gap-2.5">
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
                <div className="ops-field">
                  <label className="ops-field-label" htmlFor="probe-draft-name">项目名称</label>
                  <Input
                    id="probe-draft-name"
                    size="small"
                    value={customName}
                    onChange={(e) => setCustomName(e.target.value)}
                  />
                </div>
                <div className="ops-field">
                  <label className="ops-field-label" htmlFor="probe-draft-key">项目代号</label>
                  <Input
                    id="probe-draft-key"
                    size="small"
                    className="ops-mono"
                    autoCorrect="off"
                    autoCapitalize="none"
                    spellCheck={false}
                    value={customKey}
                    onChange={(e) => setCustomKey(e.target.value)}
                  />
                </div>
              </div>
              <div className="flex items-center gap-2 flex-wrap">
                <button
                  type="button"
                  className="ops-btn-volt !min-h-[32px] !text-xs"
                  disabled={saving}
                  onClick={() => void handleConfirmProbe()}
                >
                  {saving ? '接入中...' : '确认接入这个服务'}
                </button>
                <button
                  type="button"
                  className="ops-btn-ghost !min-h-[32px] !text-xs"
                  onClick={() => onApplyDraftToManual(result)}
                >
                  <SlidersHorizontal size={12} aria-hidden="true" />
                  <span>填入高级模式继续微调</span>
                </button>
              </div>
            </div>
          ) : (
            <div className="flex items-center gap-2">
              <button type="button" className="ops-btn-ghost !min-h-[32px] !text-xs" onClick={onSwitchToManual}>
                <SlidersHorizontal size={12} aria-hidden="true" />
                <span>改用手动高级模式填写</span>
              </button>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
