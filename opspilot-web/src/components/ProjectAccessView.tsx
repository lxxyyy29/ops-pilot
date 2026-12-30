import { Button, Checkbox, Dropdown, Input, InputNumber, Popconfirm, Select, Switch, Table } from 'antd';
import type { MenuProps } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  Activity,
  ArrowRight,
  Box,
  Bug,
  Code2,
  Copy,
  FileText,
  FolderSearch,
  GitBranch,
  GitCommitHorizontal,
  Globe,
  LayoutGrid,
  MoreHorizontal,
  Pencil,
  Plus,
  Radar,
  RefreshCw,
  Search,
  Stethoscope,
  Table2,
  Trash2,
  X,
} from 'lucide-react';
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import type {
  ComponentHealthStatus,
  ContainerRuntimeInfo,
  DiscoverDraftResponse,
  LocalDiscoveryResponse,
  LogSourceConfig,
  ProjectDeepStatus,
  ProjectDiagnoseResult,
  ProjectProfile,
  ProjectStatusSnapshot,
  SignalConfig,
  ProjectUpsertRequest,
  RemediationWebhookConfig,
  SourceSnippetEvidence,
  TopologyNode,
  UrlProbeResponse,
} from '../types/opspilot';
import type { AuthUser } from '../api/opspilotApi';
import { AnimatedNumber } from './AnimatedNumber';
import { DemoOnboardingWalkthrough } from './DemoOnboardingWalkthrough';
import { AutoDiscoverPanel, SmartProbePanel } from './LiveOnboardingPanels';
import { PageHeader } from './PageHeader';
import { NotifyChannelPanel } from './NotifyChannelPanel';
import { ApiKeyAuditPanel, SignalsIngestPanel } from './SignalAndKeyHub';
import { TopologyReductionSvg } from './TopologyReductionSvg';
import { DashboardEmptyState, TopologyTableSkeleton } from './UiStates';

interface ProjectAccessViewProps {
  mode: 'live' | 'demo';
  authUser?: AuthUser | null;
  projects: ProjectProfile[];
  selectedProjectId: number | null;
  statusSnapshot: ProjectStatusSnapshot | null;
  deepStatus: ProjectDeepStatus | null;
  busy: boolean;
  latestDiagnosis: ProjectDiagnoseResult | null;
  onSelectProject: (id: number) => void;
  onRefreshStatus: (id: number) => void;
  onDiscover: (repoRoot: string) => Promise<DiscoverDraftResponse>;
  onDiscoverLocal: () => Promise<LocalDiscoveryResponse>;
  onProbeProjectUrl: (url: string) => Promise<UrlProbeResponse>;
  onSwitchToLive: () => void;
  onSaveProject: (editingId: number | null, payload: ProjectUpsertRequest) => Promise<void>;
  onDeleteProject: (id: number) => Promise<void>;
  onReadSourceSnippet: (projectId: number, relativePath: string, line?: number | null) => Promise<SourceSnippetEvidence>;
  onDiagnoseProject: (projectId: number) => void;
  onOpenTicket: (ticketId: number) => void;
  autoOpenCreateSignal?: number;
  autoOpenRequest?: { seq: number; tab?: 'probe' | 'discover'; initialUrl?: string } | null;
}

const PROJECT_TYPE_LABELS: Record<string, string> = {
  JAVA_SPRING: 'Java (Spring)',
  PYTHON: 'Python',
  NODE: 'Node.js',
  GO: 'Go',
  DOCKER_COMPOSE: 'Docker 多服务',
  GENERIC: '通用项目',
};

function formatContainerTag(raw: string): string {
  const upper = (raw || '').toUpperCase();
  if (upper.includes('PAUSED')) return '容器已暂停 (Paused · 冻结)';
  if (upper.includes('RUNNING')) return '容器运行中 (Running)';
  if (upper.includes('OOM_KILLED')) return `OOM 内存溢出被强杀 (${raw})`;
  if (upper.includes('SIGKILL')) return `收到 SIGKILL 被强杀（OOM 未确认）(${raw})`;
  if (upper.includes('OOM') || upper.includes('137')) return '内存爆了被强杀 (OOM / ExitCode 137)';
  if (upper.includes('STOPPED_NORMALLY') || upper.includes('EXITCODE 0')) return '已手动停止 (ExitCode 0)';
  if (upper.includes('CRASH') || upper.includes('EXITCODE')) return `报错异常退出 (${raw})`;
  if (upper.includes('NOT_FOUND')) return '本机无此容器 (Not Found)';
  return raw || '未知状态';
}

const EMPTY_SIGNAL_CONFIG: SignalConfig = {
  serverBaseUrl: '',
  healthUrl: '',
  logsUrl: '',
  metricsUrl: '',
  ingestSource: 'health',
  collectMode: 'PULL',
  intervalSec: 60,
};

const EMPTY_FORM: ProjectUpsertRequest = {
  projectKey: '',
  displayName: '',
  projectType: 'JAVA_SPRING',
  sourceMode: 'LOCAL_PATH',
  repoRoot: '',
  gitRepoUrl: '',
  gitBranch: 'main',
  basePackage: '',
  topology: [],
  logSources: [],
  probeConfig: { actuatorHealthUrl: '', metricsUrl: '' },
  patrolEnabled: true,
  patrolIntervalSec: 60,
  remediationWebhooks: [],
  enabled: true,
  gitAccessToken: '',
  clearGitAccessToken: false,
  signalConfig: { ...EMPTY_SIGNAL_CONFIG },
};

function profileToForm(p: ProjectProfile): ProjectUpsertRequest {
  return {
    projectKey: p.projectKey,
    displayName: p.displayName,
    projectType: p.projectType || 'GENERIC',
    sourceMode: p.sourceMode || 'NONE',
    repoRoot: p.repoRoot ?? '',
    gitRepoUrl: p.gitRepoUrl ?? '',
    gitBranch: p.gitBranch ?? 'main',
    basePackage: p.basePackage ?? '',
    topology: p.topology ?? [],
    logSources: p.logSources ?? [],
    probeConfig: {
      actuatorHealthUrl: p.probeConfig?.actuatorHealthUrl ?? '',
      metricsUrl: p.probeConfig?.metricsUrl ?? '',
    },
    patrolEnabled: Boolean(p.patrolEnabled),
    patrolIntervalSec: p.patrolIntervalSec || 60,
    remediationWebhooks: p.remediationWebhooks ?? [],
    enabled: p.enabled !== false,
    // 令牌只写不回显：编辑时留空表示不修改已保存令牌
    gitAccessToken: '',
    clearGitAccessToken: false,
    signalConfig: {
      serverBaseUrl: p.signalConfig?.serverBaseUrl ?? '',
      healthUrl: p.signalConfig?.healthUrl ?? '',
      logsUrl: p.signalConfig?.logsUrl ?? '',
      metricsUrl: p.signalConfig?.metricsUrl ?? '',
      ingestSource: p.signalConfig?.ingestSource ?? 'health',
      collectMode: p.signalConfig?.collectMode ?? 'PULL',
      intervalSec: p.signalConfig?.intervalSec ?? 60,
    },
  };
}

export function ProjectAccessView({
  mode,
  authUser = null,
  projects,
  selectedProjectId,
  statusSnapshot,
  deepStatus,
  busy,
  latestDiagnosis,
  onSelectProject,
  onRefreshStatus,
  onDiscover,
  onDiscoverLocal,
  onProbeProjectUrl,
  onSwitchToLive,
  onSaveProject,
  onDeleteProject,
  onReadSourceSnippet,
  onDiagnoseProject,
  onOpenTicket,
  autoOpenCreateSignal = 0,
  autoOpenRequest = null,
}: ProjectAccessViewProps) {
  const dialogRef = useRef<HTMLDialogElement | null>(null);
  const titleId = useId();

  const [hubTab, setHubTab] = useState<'topology' | 'signals' | 'keys' | 'notify'>('topology');
  const [modalOpen, setModalOpen] = useState(false);
  const [walkthroughOpen, setWalkthroughOpen] = useState(false);
  const [onboardTab, setOnboardTab] = useState<'probe' | 'discover' | 'manual'>('probe');
  const [deployEnv, setDeployEnv] = useState<'local' | 'remote'>('local');
  const [editingId, setEditingId] = useState<number | null>(null);
  const [form, setForm] = useState<ProjectUpsertRequest>(EMPTY_FORM);
  const [discoverPath, setDiscoverPath] = useState('');
  const [discovering, setDiscovering] = useState(false);
  const [discoveredFiles, setDiscoveredFiles] = useState<string[]>([]);
  const [saving, setSaving] = useState(false);
  const [formError, setFormError] = useState<string | null>(null);
  const [signalCheck, setSignalCheck] = useState<string | null>(null);
  const [signalChecking, setSignalChecking] = useState(false);
  const [activeSnippet, setActiveSnippet] = useState<SourceSnippetEvidence | null>(null);
  const [snippetLoadingKey, setSnippetLoadingKey] = useState<string | null>(null);
  const [snippetError, setSnippetError] = useState<string | null>(null);

  const [domainFilter, setDomainFilter] = useState<string>('ALL');
  const [roleFilter, setRoleFilter] = useState<string>('ALL');
  const [compKeyword, setCompKeyword] = useState<string>('');
  const [viewMode, setViewMode] = useState<'table' | 'cards'>('table');
  const [inspectContainer, setInspectContainer] = useState<ContainerRuntimeInfo | null>(null);
  const [copyFeedback, setCopyFeedback] = useState<string | null>(null);

  const selectedProject = projects.find((p) => p.id === selectedProjectId) ?? projects[0] ?? null;

  const containerMap = useMemo(() => {
    const map = new Map<string, ContainerRuntimeInfo>();
    for (const c of deepStatus?.containers ?? []) {
      map.set(c.containerName, c);
    }
    return map;
  }, [deepStatus]);

  useEffect(() => {
    setActiveSnippet(null);
    setSnippetError(null);
    setInspectContainer(null);
  }, [selectedProjectId]);

  const handleLoadSnippet = async (key: string, relativePath: string, line?: number | null) => {
    if (!selectedProject) return;
    setSnippetLoadingKey(key);
    setSnippetError(null);
    try {
      const res = await onReadSourceSnippet(selectedProject.id, relativePath, line);
      setActiveSnippet(res);
    } catch (err) {
      setSnippetError(err instanceof Error ? err.message : String(err));
    } finally {
      setSnippetLoadingKey(null);
    }
  };

  useEffect(() => {
    const dlg = dialogRef.current;
    if (!dlg) return;
    if (modalOpen && !dlg.open) {
      dlg.showModal();
    } else if (!modalOpen && dlg.open) {
      dlg.close();
    }
  }, [modalOpen]);

  const [autoProbeUrl, setAutoProbeUrl] = useState('');
  const [autoProbeSeq, setAutoProbeSeq] = useState(0);

  const openCreateModal = (
    env: 'local' | 'remote' = 'remote',
    tab: 'probe' | 'discover' | 'manual' = 'probe',
    initialUrl?: string,
  ) => {
    if (mode === 'demo') {
      setWalkthroughOpen(true);
      return;
    }
    setEditingId(null);
    setDeployEnv(env);
    setOnboardTab(tab);
    if (initialUrl && initialUrl.trim()) {
      setAutoProbeUrl(initialUrl.trim());
      setAutoProbeSeq((s) => s + 1);
    } else {
      setAutoProbeUrl('');
    }
    setForm(
      env === 'remote'
        ? {
            ...EMPTY_FORM,
            sourceMode: 'NONE',
            topology: [
              {
                id: 'web',
                name: '主网站 / 接口服务',
                domain: 'APP',
                protocol: 'HTTP',
                endpoint: 'https://你的域名或服务器IP/health',
                containerName: null,
                accept4xxAsAlive: false,
                dependsOn: [],
                dockerHint: '',
              },
            ],
          }
        : EMPTY_FORM,
    );
    setDiscoverPath('');
    setDiscoveredFiles([]);
    setFormError(null);
    setModalOpen(true);
  };

  const openEditModal = (project: ProjectProfile) => {
    if (mode === 'demo') {
      setWalkthroughOpen(true);
      return;
    }
    setEditingId(project.id);
    setOnboardTab('manual');
    setDeployEnv(project.sourceMode === 'LOCAL_PATH' ? 'local' : 'remote');
    setForm(profileToForm(project));
    setDiscoverPath(project.repoRoot ?? '');
    setDiscoveredFiles([]);
    setFormError(null);
    setModalOpen(true);
  };

  const handleSwitchDeployEnv = (env: 'local' | 'remote') => {
    setDeployEnv(env);
    setFormError(null);
    if (env === 'remote') {
      setForm((prev) => ({
        ...prev,
        sourceMode: prev.sourceMode === 'LOCAL_PATH' ? 'NONE' : prev.sourceMode,
        repoRoot: null,
        topology:
          prev.topology.length === 0
            ? [
                {
                  id: 'web',
                  name: '主网站 / 接口服务',
                  domain: 'APP',
                  protocol: 'HTTP',
                  endpoint: 'https://你的域名或服务器IP/health',
                  containerName: null,
                  accept4xxAsAlive: false,
                  dependsOn: [],
                  dockerHint: '',
                },
              ]
            : prev.topology,
      }));
    } else {
      setForm((prev) => ({
        ...prev,
        sourceMode: prev.sourceMode === 'NONE' ? 'LOCAL_PATH' : prev.sourceMode,
      }));
    }
  };

  const lastAutoOpenRef = useRef(0);
  useEffect(() => {
    const seq = autoOpenRequest?.seq ?? autoOpenCreateSignal;
    if (seq > lastAutoOpenRef.current) {
      lastAutoOpenRef.current = seq;
      if (mode === 'demo') {
        setWalkthroughOpen(true);
      } else {
        openCreateModal('local', autoOpenRequest?.tab ?? 'probe', autoOpenRequest?.initialUrl);
      }
    }
  }, [autoOpenCreateSignal, autoOpenRequest, mode]);

  const handleQuickSaveFromOnboarding = async (payload: ProjectUpsertRequest) => {
    await onSaveProject(null, payload);
    closeModal();
  };

  const handleDiscoverDirFromAutoPanel = async (repoRoot: string) => {
    const targetPath = repoRoot.trim();
    if (!targetPath) {
      setFormError('请先填写本地项目根目录路径再点击扫描目录');
      return;
    }
    setDiscoverPath(targetPath);
    setDiscovering(true);
    setFormError(null);
    try {
      const draft = await onDiscover(targetPath);
      setForm((prev) => ({
        ...prev,
        projectKey: prev.projectKey.trim() || draft.projectKey,
        displayName: prev.displayName.trim() || draft.displayName,
        projectType: draft.projectType,
        sourceMode: 'LOCAL_PATH',
        repoRoot: draft.repoRoot,
        basePackage: draft.basePackage ?? prev.basePackage,
        topology: draft.topology,
        logSources: draft.logSources,
      }));
      setDiscoveredFiles(draft.discoveredFiles ?? []);
      setOnboardTab('manual');
    } catch (err) {
      setFormError(err instanceof Error ? err.message : String(err));
    } finally {
      setDiscovering(false);
    }
  };

  const handleApplyProbeDraftToManual = (res: UrlProbeResponse, overrideProjectType?: string) => {
    if (!res.draft) return;
    const d = res.draft;
    setDeployEnv('remote');
    setForm((prev) => ({
      ...prev,
      projectKey: d.projectKey,
      displayName: d.displayName,
      projectType: overrideProjectType || d.projectType || 'GENERIC',
      sourceMode: d.sourceMode || 'NONE',
      topology: d.topology,
      logSources: d.logSources,
      probeConfig: {
        actuatorHealthUrl: d.signalConfig?.healthUrl ?? '',
        metricsUrl: d.signalConfig?.metricsUrl ?? '',
      },
      signalConfig: d.signalConfig ?? { ...EMPTY_SIGNAL_CONFIG },
    }));
    setFormError(null);
    setOnboardTab('manual');
  };

  const closeModal = () => {
    setModalOpen(false);
    setFormError(null);
  };

  const handleRunDiscover = async () => {
    const targetPath = (discoverPath || form.repoRoot || '').trim();
    if (!targetPath) {
      setFormError('请先填写本地项目根目录路径再点击自动发现');
      return;
    }
    setDiscovering(true);
    setFormError(null);
    try {
      const draft = await onDiscover(targetPath);
      setForm((prev) => ({
        ...prev,
        projectKey: prev.projectKey.trim() || draft.projectKey,
        displayName: prev.displayName.trim() || draft.displayName,
        projectType: draft.projectType,
        sourceMode: 'LOCAL_PATH',
        repoRoot: draft.repoRoot,
        basePackage: draft.basePackage ?? prev.basePackage,
        topology: draft.topology,
        logSources: draft.logSources,
      }));
      setDiscoveredFiles(draft.discoveredFiles ?? []);
    } catch (err) {
      setFormError(err instanceof Error ? err.message : String(err));
    } finally {
      setDiscovering(false);
    }
  };

  const editingProject = editingId ? projects.find((p) => p.id === editingId) : undefined;

  const updateSignalConfig = (patch: Partial<SignalConfig>) => {
    setForm((prev) => ({
      ...prev,
      signalConfig: { ...(prev.signalConfig ?? EMPTY_SIGNAL_CONFIG), ...patch },
    }));
  };

  /** 连通性自检：从当前浏览器直连 health/logs/metrics 地址（跨域被拦不等于服务器不通，文案里说明） */
  const handleSignalSelfCheck = async () => {
    const sc = form.signalConfig ?? EMPTY_SIGNAL_CONFIG;
    const base = sc.serverBaseUrl?.trim().replace(/\/+$/, '') ?? '';
    const targets: Array<[string, string]> = [
      ['health', sc.healthUrl?.trim() || (base ? `${base}/health` : '')],
      ['logs', sc.logsUrl?.trim() ?? ''],
      ['metrics', sc.metricsUrl?.trim() || (base ? `${base}/metrics` : '')],
    ].filter(([, url]) => url) as Array<[string, string]>;
    if (targets.length === 0) {
      setSignalCheck('先填服务器地址或 health/logs/metrics 任一地址再自检');
      return;
    }
    setSignalChecking(true);
    setSignalCheck(null);
    const results: string[] = [];
    for (const [name, url] of targets) {
      const controller = new AbortController();
      const timer = window.setTimeout(() => controller.abort(), 4000);
      try {
        const resp = await fetch(url, { signal: controller.signal });
        results.push(`${name}：HTTP ${resp.status}`);
      } catch {
        results.push(`${name}：浏览器直连失败（可能未启动，也可能被跨域 CORS 拦；以保存后巡检/信号落库为准）`);
      } finally {
        window.clearTimeout(timer);
      }
    }
    setSignalCheck(results.join('；'));
    setSignalChecking(false);
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!form.projectKey.trim() || !form.displayName.trim()) {
      setFormError('请填写项目代号和项目名称');
      return;
    }
    setSaving(true);
    setFormError(null);
    try {
      const normalized: ProjectUpsertRequest = {
        ...form,
        projectKey: form.projectKey.trim(),
        displayName: form.displayName.trim(),
        repoRoot: form.repoRoot?.trim() || null,
        gitRepoUrl: form.gitRepoUrl?.trim() || null,
        gitBranch: form.gitBranch?.trim() || 'main',
        basePackage: form.basePackage?.trim() || null,
        probeConfig:
          form.probeConfig?.actuatorHealthUrl?.trim() || form.probeConfig?.metricsUrl?.trim()
            ? {
                actuatorHealthUrl: form.probeConfig?.actuatorHealthUrl?.trim() || null,
                metricsUrl: form.probeConfig?.metricsUrl?.trim() || null,
              }
            : null,
        gitAccessToken: form.gitAccessToken?.trim() || null,
        clearGitAccessToken: Boolean(form.clearGitAccessToken),
        signalConfig: (() => {
          const sc = form.signalConfig;
          if (!sc) return null;
          const cleaned: SignalConfig = {
            serverBaseUrl: sc.serverBaseUrl?.trim() || null,
            healthUrl: sc.healthUrl?.trim() || null,
            logsUrl: sc.logsUrl?.trim() || null,
            metricsUrl: sc.metricsUrl?.trim() || null,
            ingestSource: sc.ingestSource || null,
            collectMode: sc.collectMode || null,
            intervalSec: sc.intervalSec ?? null,
          };
          return cleaned.serverBaseUrl || cleaned.healthUrl || cleaned.logsUrl || cleaned.metricsUrl
            ? cleaned
            : null;
        })(),
      };
      await onSaveProject(editingId, normalized);
      closeModal();
    } catch (err) {
      setFormError(err instanceof Error ? err.message : String(err));
    } finally {
      setSaving(false);
    }
  };

  const addTopologyNode = () => {
    const idx = form.topology.length + 1;
    const next: TopologyNode = {
      id: `svc-${idx}`,
      name: `服务节点 ${idx}`,
      domain: 'APP',
      protocol: 'HTTP',
      endpoint: 'http://127.0.0.1:8080/actuator/health',
      containerName: '',
      accept4xxAsAlive: false,
      dependsOn: [],
      dockerHint: '',
    };
    setForm((prev) => ({ ...prev, topology: [...prev.topology, next] }));
  };

  const updateTopologyNode = (index: number, patch: Partial<TopologyNode>) => {
    setForm((prev) => ({
      ...prev,
      topology: prev.topology.map((n, i) => (i === index ? { ...n, ...patch } : n)),
    }));
  };

  const removeTopologyNode = (index: number) => {
    setForm((prev) => ({
      ...prev,
      topology: prev.topology.filter((_, i) => i !== index),
    }));
  };

  const addLogSource = () => {
    const idx = form.logSources.length + 1;
    const next: LogSourceConfig = {
      id: `log-${idx}`,
      name: `日志源 ${idx}`,
      type: 'LOCAL_FILE',
      pathOrTarget: 'backend.log',
      authHeaderEnv: null,
    };
    setForm((prev) => ({ ...prev, logSources: [...prev.logSources, next] }));
  };

  const updateLogSource = (index: number, patch: Partial<LogSourceConfig>) => {
    setForm((prev) => ({
      ...prev,
      logSources: prev.logSources.map((s, i) => (i === index ? { ...s, ...patch } : s)),
    }));
  };

  const removeLogSource = (index: number) => {
    setForm((prev) => ({
      ...prev,
      logSources: prev.logSources.filter((_, i) => i !== index),
    }));
  };

  const addWebhook = () => {
    const idx = form.remediationWebhooks.length + 1;
    const next: RemediationWebhookConfig = {
      id: `wh-${idx}`,
      name: `自愈动作 ${idx}`,
      targetNodeId: form.topology[0]?.id ?? '',
      url: 'http://127.0.0.1:8080/internal/ops/recover',
      method: 'POST',
      bodyTemplate: '{}',
      authHeaderEnv: null,
    };
    setForm((prev) => ({ ...prev, remediationWebhooks: [...prev.remediationWebhooks, next] }));
  };

  const updateWebhook = (index: number, patch: Partial<RemediationWebhookConfig>) => {
    setForm((prev) => ({
      ...prev,
      remediationWebhooks: prev.remediationWebhooks.map((w, i) => (i === index ? { ...w, ...patch } : w)),
    }));
  };

  const removeWebhook = (index: number) => {
    setForm((prev) => ({
      ...prev,
      remediationWebhooks: prev.remediationWebhooks.filter((_, i) => i !== index),
    }));
  };

  const handleCopyCommand = async (text: string) => {
    try {
      await navigator.clipboard.writeText(text);
      setCopyFeedback(`已复制：${text}`);
      window.setTimeout(() => setCopyFeedback(null), 2400);
    } catch {
      setCopyFeedback('复制失败，请手动选中命令');
      window.setTimeout(() => setCopyFeedback(null), 2400);
    }
  };

  const rootCauses = statusSnapshot?.rootCauseCandidates ?? [];
  const cascadingNodes = statusSnapshot?.cascadingNodes ?? [];
  const overall = statusSnapshot?.overallStatus ?? 'DEGRADED';
  const upCount = statusSnapshot?.upCount ?? 0;
  const totalNodes = statusSnapshot?.totalCount ?? selectedProject?.topology.length ?? 0;

  const filteredComponents = useMemo(() => {
    const list = statusSnapshot?.components ?? [];
    const kw = compKeyword.trim().toLowerCase();
    return list.filter((c) => {
      if (domainFilter !== 'ALL' && c.domain !== domainFilter) return false;
      if (roleFilter === 'ROOT' && !(!c.up && c.role === 'ROOT_CAUSE_CANDIDATE')) return false;
      if (roleFilter === 'CASCADING' && c.role !== 'CASCADING_IMPACT') return false;
      if (roleFilter === 'HEALTHY' && !(c.up && c.role === 'HEALTHY')) return false;
      if (kw) {
        const hay = `${c.name} ${c.id} ${c.endpoint} ${c.containerName ?? ''} ${c.detail}`.toLowerCase();
        if (!hay.includes(kw)) return false;
      }
      return true;
    });
  }, [statusSnapshot, domainFilter, roleFilter, compKeyword]);

  const hasCompFilter = domainFilter !== 'ALL' || roleFilter !== 'ALL' || compKeyword.trim() !== '';
  const resetCompFilters = () => {
    setDomainFilter('ALL');
    setRoleFilter('ALL');
    setCompKeyword('');
  };

  const topologyColumns: ColumnsType<ComponentHealthStatus> = [
    {
      title: '服务组件',
      dataIndex: 'name',
      key: 'name',
      width: 240,
      render: (_val, comp) => {
        const isCascading = comp.role === 'CASCADING_IMPACT';
        return (
          <div className="flex flex-col gap-1 min-w-0">
            <div className="text-[13.5px] font-semibold text-ink-1 truncate">{comp.name}</div>
            <div className="flex items-center gap-2 flex-wrap">
              <span className="ops-domain-code">
                {comp.domain}{comp.protocol ? ` · ${comp.protocol}` : ''}
              </span>
              {comp.dependsOn.length > 0 && (
                <span className="ops-mono text-[11px] text-ink-4 truncate">
                  依赖: {comp.dependsOn.join(', ')}
                </span>
              )}
            </div>
            {isCascading && comp.blockedBy.length > 0 && (
              <div className="text-[11px] text-amber">
                受上游阻塞：{comp.blockedBy.join('、')}
              </div>
            )}
          </div>
        );
      },
    },
    {
      title: '健康与归因角色',
      dataIndex: 'role',
      key: 'role',
      width: 175,
      render: (_val, comp) => {
        const isRoot = !comp.up && comp.role === 'ROOT_CAUSE_CANDIDATE';
        const isCascading = comp.role === 'CASCADING_IMPACT';
        return (
          <div className="flex flex-col items-start gap-1">
            <span
              className={`inline-flex items-center gap-1.5 text-xs font-medium ${
                isRoot ? 'text-flame' : isCascading ? 'text-amber' : comp.up ? 'text-mint' : 'text-amber'
              }`}
            >
              <span
                className={`ops-dot ${
                  isRoot ? 'ops-dot-flame' : isCascading ? 'ops-dot-amber' : comp.up ? 'ops-dot-mint' : 'ops-dot-amber'
                }`}
                aria-hidden="true"
              />
              <span>
                {isRoot
                  ? '真正源头 (一级根因)'
                  : isCascading
                    ? comp.up
                      ? '在线 · 依赖受损'
                      : '被连累 (连带受损)'
                    : comp.up
                      ? '正常在线'
                      : '被连累 (连带受损)'}
              </span>
            </span>
            <span className="ops-mono text-[11px] text-ink-4">耗时 {comp.latencyMs}ms</span>
          </div>
        );
      },
    },
    {
      title: '探测地址 / 诊断摘要',
      dataIndex: 'endpoint',
      key: 'endpoint',
      render: (_val, comp) => {
        const isRoot = !comp.up && comp.role === 'ROOT_CAUSE_CANDIDATE';
        const isCascading = comp.role === 'CASCADING_IMPACT';
        return (
          <div className="flex flex-col gap-0.5 min-w-0">
            <span className="ops-mono text-xs text-ink-2 truncate" title={comp.endpoint}>
              {comp.endpoint}
            </span>
            <span
              className={`text-xs ${
                isRoot ? 'text-flame' : isCascading ? 'text-amber' : comp.up ? 'text-mint' : 'text-amber'
              }`}
            >
              {comp.detail}
            </span>
          </div>
        );
      },
    },
    {
      title: '容器运行态',
      dataIndex: 'containerName',
      key: 'containerName',
      width: 210,
      render: (_val, comp) => {
        if (!comp.containerName) {
          return <span className="ops-mono text-xs text-ink-4">—</span>;
        }
        const cInfo = containerMap.get(comp.containerName);
        const cls = !cInfo
          ? 'ops-badge-neutral'
          : cInfo.running
            ? 'ops-badge-ok'
            : (cInfo.diagnosisTag?.toUpperCase().includes('PAUSED')
              || cInfo.oomKilled || cInfo.exitCode === 137 || (cInfo.found && cInfo.exitCode !== 0))
              ? 'ops-badge-danger'
              : 'ops-badge-warn';
        return (
          <div className="flex flex-col items-start gap-1">
            <span className="ops-mono text-xs text-ink-2 inline-flex items-center gap-1">
              <Box size={11} aria-hidden="true" /> {comp.containerName}
            </span>
            {cInfo && (
              <span className={`ops-badge ${cls}`} title={cInfo.diagnosisTag}>
                {formatContainerTag(cInfo.diagnosisTag)}
              </span>
            )}
          </div>
        );
      },
    },
    {
      title: '操作',
      key: 'actions',
      width: 148,
      fixed: 'right',
      render: (_val, comp) => {
        const isRoot = !comp.up && comp.role === 'ROOT_CAUSE_CANDIDATE';
        const cInfo = comp.containerName ? containerMap.get(comp.containerName) : undefined;
        const hasLogs = Boolean(cInfo && cInfo.tailLogs.length > 0);

        const moreItems: MenuProps['items'] = [];
        if (comp.dockerHint) {
          moreItems.push({
            key: 'copy',
            icon: <Copy size={13} aria-hidden="true" />,
            label: '复制恢复命令',
            onClick: () => handleCopyCommand(comp.dockerHint),
          });
        }
        if (hasLogs && cInfo) {
          moreItems.push({
            key: 'logs',
            icon: <FileText size={13} aria-hidden="true" />,
            label: `查看退出前日志 (${cInfo.tailLogs.length} 行)`,
            onClick: () => setInspectContainer(cInfo),
          });
        }
        if (selectedProject && mode === 'live') {
          moreItems.push({
            key: 'edit',
            icon: <Pencil size={13} aria-hidden="true" />,
            label: '编辑项目服务关系',
            onClick: () => openEditModal(selectedProject),
          });
        }

        return (
          <div className="ops-row-actions flex items-center gap-1">
            {isRoot && selectedProject ? (
              <button
                type="button"
                className="ops-btn-volt-link !min-h-[30px] !px-2 !text-xs"
                disabled={busy}
                onClick={() => onDiagnoseProject(selectedProject.id)}
              >
                深度排查
              </button>
            ) : hasLogs && cInfo ? (
              <button
                type="button"
                className="ops-btn-text !min-h-[30px] !px-2 !text-xs"
                onClick={() => setInspectContainer(cInfo)}
              >
                看日志
              </button>
            ) : (
              <button
                type="button"
                className="ops-btn-text !min-h-[30px] !px-2 !text-xs"
                disabled={!selectedProject || busy}
                onClick={() => selectedProject && onRefreshStatus(selectedProject.id)}
              >
                复探
              </button>
            )}

            {moreItems.length > 0 && (
              <Dropdown menu={{ items: moreItems }} trigger={['click']} placement="bottomRight">
                <Button
                  type="text"
                  size="small"
                  aria-label="更多操作"
                  icon={<MoreHorizontal size={14} aria-hidden="true" />}
                />
              </Dropdown>
            )}
          </div>
        );
      },
    },
  ];

  const DOMAIN_FILTER_CHIPS = [
    { value: 'ALL', label: '全部' },
    { value: 'APP', label: 'APP' },
    { value: 'DB', label: 'DB' },
    { value: 'REDIS', label: 'Redis' },
    { value: 'MQ', label: 'MQ' },
  ] as const;

  return (
    <div className="flex flex-col gap-4">
      <PageHeader
        eyebrow="04 / ACCESS & NOTIFY"
        title="项目接入与通知中心"
        lead="不用改业务代码：接入项目监控和日志信号，故障时在飞书/钉钉群里审批，也能给 AI 编程助手提供只读证据。"
        action={
          mode === 'demo' ? (
            <div className="flex items-center gap-2 flex-wrap">
              <button
                type="button"
                className="ops-btn-ghost"
                aria-label="接入流程走查"
                data-testid="access-demo-walkthrough"
                onClick={() => setWalkthroughOpen(true)}
              >
                <Radar size={14} aria-hidden="true" />
                <span>接入流程走查</span>
              </button>
              <button
                type="button"
                className="ops-btn-volt"
                data-testid="access-switch-live"
                onClick={onSwitchToLive}
              >
                <span>切到直连后端接入</span>
                <ArrowRight size={14} aria-hidden="true" />
              </button>
            </div>
          ) : (
            <button
              type="button"
              className="ops-btn-ghost"
              aria-label="接入新项目"
              data-testid="access-create-project"
              onClick={() => openCreateModal('local')}
            >
              <Plus size={14} aria-hidden="true" />
              <span>接入新项目</span>
            </button>
          )
        }
      />

      <div className="ops-segmented-tabs" role="tablist" aria-label="接入中心分区">
        <button
          type="button"
          role="tab"
          aria-selected={hubTab === 'topology'}
          className={`ops-segmented-tab ${hubTab === 'topology' ? 'is-active' : ''}`}
          aria-label="项目监控与服务关系图"
          data-testid="access-tab-topology"
          onClick={() => setHubTab('topology')}
        >
          项目监控与服务关系图
        </button>
        <button
          type="button"
          role="tab"
          aria-selected={hubTab === 'signals'}
          className={`ops-segmented-tab ${hubTab === 'signals' ? 'is-active' : ''}`}
          aria-label="日志 / 变更信号接入"
          data-testid="access-tab-signals"
          onClick={() => setHubTab('signals')}
        >
          日志 / 变更信号接入
        </button>
        <button
          type="button"
          role="tab"
          aria-selected={hubTab === 'keys'}
          className={`ops-segmented-tab ${hubTab === 'keys' ? 'is-active' : ''}`}
          aria-label="AI 凭证与审计 (MCP)"
          data-testid="access-tab-keys"
          onClick={() => setHubTab('keys')}
        >
          AI 凭证与审计 (MCP)
        </button>
        <button
          type="button"
          role="tab"
          aria-selected={hubTab === 'notify'}
          className={`ops-segmented-tab ${hubTab === 'notify' ? 'is-active' : ''}`}
          aria-label="IM 通知与群卡片审批"
          data-testid="access-tab-notify"
          onClick={() => setHubTab('notify')}
        >
          IM 通知与群卡片审批
        </button>
      </div>

      {hubTab === 'signals' && (
        <SignalsIngestPanel mode={mode} authUser={authUser} onOpenTicket={onOpenTicket} />
      )}

      {hubTab === 'keys' && (
        <ApiKeyAuditPanel mode={mode} authUser={authUser} />
      )}

      {hubTab === 'notify' && (
        <NotifyChannelPanel mode={mode} authUser={authUser} />
      )}

      {hubTab === 'topology' && (
      <>
      {mode === 'demo' && (
        <section
          className="ops-panel p-3.5 border-[rgba(245,165,36,0.34)] bg-[rgba(245,165,36,0.06)] flex items-center justify-between gap-3 flex-wrap"
          aria-label="演示模式隔离提示"
          data-testid="demo-isolation-banner"
        >
          <div className="flex flex-col gap-0.5 min-w-0 flex-1">
            <strong className="text-xs text-amber">当前是演示模式（仅浏览示例，不会接入真实项目）</strong>
            <span className="text-[11.5px] text-ink-2 leading-relaxed">
              演示数据与真实后端严格隔离。你可以先点「开始引导走查」看看 3 档接入长什么样，或直接切到直连后端接入自己的项目。
            </span>
          </div>
          <div className="flex items-center gap-2 shrink-0 flex-wrap">
            <button
              type="button"
              className="ops-btn-volt !min-h-[32px] !text-xs"
              onClick={() => setWalkthroughOpen(true)}
            >
              <span>开始引导走查</span>
            </button>
            <button
              type="button"
              className="ops-btn-ghost !min-h-[32px] !text-xs"
              onClick={onSwitchToLive}
            >
              <span>切到直连后端</span>
              <ArrowRight size={12} aria-hidden="true" />
            </button>
          </div>
        </section>
      )}
      {/* 顶部项目条：项目名 + 20px 状态读数 + 操作组（唯一实心青柠「立即体检」） */}
      <section className="ops-panel p-4 flex flex-col gap-3" aria-label="当前监控项目概览">
        <div className="flex items-center justify-between gap-4 flex-wrap">
          <div className="flex items-center gap-4 flex-wrap min-w-0">
            {selectedProject ? (
              <>
                <div className="flex flex-col gap-1 min-w-0">
                  <div className="flex items-center gap-2.5 flex-wrap">
                    <h2 className="m-0 ops-display text-[16px] font-semibold text-ink-1">
                      {selectedProject.displayName}
                    </h2>
                    <span className="ops-mono-chip">
                      {selectedProject.sourceMode === 'REMOTE_GIT' ? (
                        <span className="inline-flex items-center gap-1">
                          <GitBranch size={11} aria-hidden="true" /> 远端 Git
                        </span>
                      ) : selectedProject.sourceMode === 'LOCAL_PATH' ? (
                        <span className="inline-flex items-center gap-1">
                          <FolderSearch size={11} aria-hidden="true" /> 本机项目
                        </span>
                      ) : (
                        <span
                          className="inline-flex items-center gap-1"
                          title="sourceMode=NONE：仅探测运行态接口与日志，未关联源码仓库"
                        >
                          <Globe size={11} aria-hidden="true" /> 远端监控（无源码）
                        </span>
                      )}
                    </span>
                    {mode === 'demo' && <span className="ops-mono-chip">演示模式</span>}
                  </div>
                  <div className="ops-mono text-[11.5px] text-ink-3 flex items-center gap-2 flex-wrap">
                    <span>{PROJECT_TYPE_LABELS[selectedProject.projectType] ?? selectedProject.projectType}</span>
                    <span className="text-ink-4" aria-hidden="true">·</span>
                    <span>日志源 {selectedProject.logSources.length} 个</span>
                    <span className="text-ink-4" aria-hidden="true">·</span>
                    <span>
                      自动巡检 {selectedProject.patrolEnabled ? `每 ${selectedProject.patrolIntervalSec}s` : '未开启'}
                    </span>
                  </div>
                </div>

                <div className="pl-4 border-l border-line-1 flex items-baseline gap-2">
                  <span className="text-xs text-ink-3">{overall === 'HEALTHY' ? '正常在线' : '在线节点'}</span>
                  <span className="ops-mono text-[20px] font-semibold ops-tabular">
                    <span className={overall === 'HEALTHY' ? 'text-mint' : 'text-flame'}>
                      <AnimatedNumber value={upCount} />
                    </span>
                    <span className="text-ink-4 mx-1">/</span>
                    <span className="text-ink-1">
                      <AnimatedNumber value={totalNodes} />
                    </span>
                  </span>
                </div>
              </>
            ) : (
              <span className="ops-display text-[16px] font-semibold text-ink-1">我的项目监控中心</span>
            )}
          </div>

          <div className="flex items-center gap-2 flex-wrap shrink-0">
            {selectedProject && (
              <>
                <button
                  type="button"
                  className="ops-btn-volt"
                  disabled={busy || overall === 'HEALTHY'}
                  title={
                    overall === 'HEALTHY'
                      ? `当前项目各服务健康（${upCount}/${totalNodes} 在线），无需故障诊断`
                      : '触发故障深度诊断'
                  }
                  onClick={() => onDiagnoseProject(selectedProject.id)}
                >
                  <Stethoscope size={14} aria-hidden="true" />
                  <span>{busy ? '诊断中...' : '故障诊断'}</span>
                </button>
                <button
                  type="button"
                  className="ops-btn-ghost"
                  disabled={busy}
                  onClick={() => onRefreshStatus(selectedProject.id)}
                >
                  <RefreshCw size={13} className={busy ? 'motion-safe:animate-spin' : ''} aria-hidden="true" />
                  <span>重新检查</span>
                </button>
                {mode === 'demo' ? (
                  <span className="ops-badge ops-badge-neutral">演示样本（只读）</span>
                ) : (
                  <>
                    <button
                      type="button"
                      className="ops-btn-ghost"
                      onClick={() => openEditModal(selectedProject)}
                    >
                      <Pencil size={13} aria-hidden="true" />
                      <span>修改配置</span>
                    </button>
                    <Popconfirm
                      title="确认删除项目监控配置？"
                      description={`删除后将移除「${selectedProject.displayName}」的服务关系与巡检档案。`}
                      okText="确认删除"
                      cancelText="取消"
                      okButtonProps={{ danger: true }}
                      onConfirm={() => onDeleteProject(selectedProject.id)}
                    >
                      <button
                        type="button"
                        className="ops-btn-text text-flame hover:!bg-[rgba(255,91,51,0.10)]"
                      >
                        <Trash2 size={13} aria-hidden="true" />
                        <span>删除</span>
                      </button>
                    </Popconfirm>
                  </>
                )}
              </>
            )}
          </div>
        </div>

        {selectedProject && (
          <details className="ops-disclosure">
            <summary>
              告警 Webhook 接入指南 ·{' '}
              <code className="ops-mono text-ink-2">projectKey: &quot;{selectedProject.projectKey}&quot;</code>
            </summary>
            <div className="ops-disclosure-body flex flex-col gap-2">
              <div className="text-xs text-ink-3">
                往 <code className="ops-mono text-volt">POST /api/alerts/ingest</code> 发送以下 JSON，平台自动为该项目建单并排查：
              </div>
              <pre className="ops-code-block">
                {JSON.stringify(
                  {
                    serviceName: selectedProject.displayName,
                    alertFingerprint: `webhook:${selectedProject.projectKey}:health-down`,
                    projectKey: selectedProject.projectKey,
                    severity: 'P1',
                    payload: { summary: `${selectedProject.displayName} 服务器接口告警` },
                  },
                  null,
                  2,
                )}
              </pre>
            </div>
          </details>
        )}
      </section>

      {/* 紧凑查询条（与排障台同款） */}
      <section className="ops-query-bar" aria-label="项目与服务节点筛选">
        {projects.length > 0 && (
          <Select
            id="proj-filter-select"
            aria-label="切换监控项目"
            className="w-full sm:w-[260px]"
            placeholder="选择已接入项目"
            value={selectedProject?.id}
            onChange={onSelectProject}
            options={projects.map((p) => ({
              value: p.id,
              label: `${p.displayName}`,
            }))}
          />
        )}

        <div className="ops-chip-group" role="group" aria-label="组件域筛选">
          {DOMAIN_FILTER_CHIPS.map((chip) => {
            const active = domainFilter === chip.value;
            return (
              <button
                key={chip.value}
                type="button"
                className={`ops-chip ${active ? 'active' : ''}`}
                aria-pressed={active}
                onClick={() => setDomainFilter(chip.value)}
              >
                {chip.label}
              </button>
            );
          })}
        </div>

        <Select
          id="proj-filter-role"
          aria-label="健康与归因状态筛选"
          className="w-full sm:w-[162px]"
          value={roleFilter}
          onChange={setRoleFilter}
          options={[
            { value: 'ALL', label: '全部状态' },
            { value: 'ROOT', label: '真正源头 (根因)' },
            { value: 'CASCADING', label: '被连累服务' },
            { value: 'HEALTHY', label: '正常在线' },
          ]}
        />

        <Input
          id="proj-filter-keyword"
          aria-label="节点关键词搜索"
          allowClear
          className="flex-1 min-w-[150px]"
          prefix={<Search size={13} className="text-ink-3" aria-hidden="true" />}
          placeholder="搜索组件名或端口"
          value={compKeyword}
          onChange={(e) => setCompKeyword(e.target.value)}
        />

        <div className="flex items-center gap-1.5 ml-auto shrink-0">
          <button
            type="button"
            className="ops-btn-text !min-h-[32px]"
            disabled={!hasCompFilter}
            onClick={resetCompFilters}
          >
            重置
          </button>

          <div
            className="inline-flex rounded-[8px] border border-line-1 bg-code p-0.5 shrink-0"
            role="group"
            aria-label="组件视图切换"
          >
            <button
              type="button"
              className={`px-2.5 py-1 rounded-[6px] cursor-pointer border-0 inline-flex items-center gap-1 text-xs transition-colors ${
                viewMode === 'table'
                  ? 'bg-surface-3 text-ink-1 font-medium shadow-[0_1px_2px_rgba(0,0,0,0.35)]'
                  : 'bg-transparent text-ink-3 hover:text-ink-1'
              }`}
              aria-pressed={viewMode === 'table'}
              title="表格视图"
              onClick={() => setViewMode('table')}
            >
              <Table2 size={13} aria-hidden="true" />
              <span>表格</span>
            </button>
            <button
              type="button"
              className={`px-2.5 py-1 rounded-[6px] cursor-pointer border-0 inline-flex items-center gap-1 text-xs transition-colors ${
                viewMode === 'cards'
                  ? 'bg-surface-3 text-ink-1 font-medium shadow-[0_1px_2px_rgba(0,0,0,0.35)]'
                  : 'bg-transparent text-ink-3 hover:text-ink-1'
              }`}
              aria-pressed={viewMode === 'cards'}
              title="卡片视图"
              onClick={() => setViewMode('cards')}
            >
              <LayoutGrid size={13} aria-hidden="true" />
              <span>卡片</span>
            </button>
          </div>
        </div>
      </section>

      {copyFeedback && (
        <div className="rounded-[10px] bg-[rgba(200,247,81,0.10)] border border-[rgba(200,247,81,0.28)] px-3.5 py-2 text-xs text-volt ops-mono">
          {copyFeedback}
        </div>
      )}

      {/* 视觉核心：手绘 SVG 依赖服务关系图 */}
      {statusSnapshot && (rootCauses.length > 0 || cascadingNodes.length > 0) && (
        <TopologyReductionSvg rootCauses={rootCauses} cascadingNodes={cascadingNodes} busy={busy} />
      )}

      {/* 最新一次深度锁定工单快捷入口 */}
      {selectedProject && latestDiagnosis && latestDiagnosis.projectKey === selectedProject.projectKey && (
        <section className="ops-panel p-4 border-[rgba(200,247,81,0.32)] flex flex-col gap-3">
          <div className="flex items-center justify-between gap-3 flex-wrap">
            <div className="flex items-center gap-2 flex-wrap">
              <Radar size={15} className="text-volt" aria-hidden="true" />
              <strong className="text-[13.5px] text-ink-1">
                最新体检单：<span className="ops-mono">{latestDiagnosis.ticketNo}</span>
              </strong>
              <span className="ops-badge ops-badge-volt">{latestDiagnosis.status}</span>
              {latestDiagnosis.deduplicated && (
                <span className="ops-badge ops-badge-warn">
                  已合并同一记录（共 {latestDiagnosis.alertCount} 次）
                </span>
              )}
            </div>
            <button
              type="button"
              className="ops-btn-volt-link !min-h-[32px]"
              onClick={() => onOpenTicket(latestDiagnosis.ticketId)}
            >
              <span>去智能排障台看诊断卡</span>
              <ArrowRight size={13} className="ops-arrow-shift" aria-hidden="true" />
            </button>
          </div>
          {latestDiagnosis.rcaSummary && (
            <div className="ops-code-block text-[13px]">{latestDiagnosis.rcaSummary}</div>
          )}
        </section>
      )}

      {/* 服务表格 / 卡片区 */}
      <section aria-label="项目各服务健康状态" className="flex flex-col gap-3">
        {!selectedProject ? (
          <div className="ops-panel">
            <DashboardEmptyState
              title="暂无已接入项目"
              description={
                mode === 'demo'
                  ? '当前是演示模式，不会写入真实项目。可先走查接入流程，或切到直连后端接入。'
                  : '支持自动发现本机容器/端口、粘贴地址智能探测，也保留全手动高级配置。'
              }
              actionLabel={mode === 'demo' ? '开始接入走查' : '接入第一个项目'}
              onAction={() => openCreateModal('local')}
            />
          </div>
        ) : !statusSnapshot ? (
          <TopologyTableSkeleton rows={4} />
        ) : filteredComponents.length === 0 ? (
          <div className="ops-panel">
            <DashboardEmptyState
              title="当前筛选条件下没有匹配的服务节点"
              description="请尝试放宽组件域、健康角色或关键词筛选条件。"
              actionLabel="重置筛选"
              onAction={resetCompFilters}
            />
          </div>
        ) : viewMode === 'table' ? (
          <div
            tabIndex={0}
            role="region"
            aria-label="项目各服务健康状态表"
            className="ops-table-wrap scroller"
          >
            <Table<ComponentHealthStatus>
              className="ops-antd-table"
              rowKey="id"
              size="middle"
              loading={busy}
              pagination={false}
              columns={topologyColumns}
              dataSource={filteredComponents}
              scroll={{ x: 960 }}
            />
          </div>
        ) : (
          <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-3 gap-4">
            {filteredComponents.map((comp) => {
              const isRootCause = !comp.up && comp.role === 'ROOT_CAUSE_CANDIDATE';
              const isCascading = comp.role === 'CASCADING_IMPACT';
              const cInfo = comp.containerName ? containerMap.get(comp.containerName) : undefined;
              return (
                <article
                  key={comp.id}
                  className={`ops-panel p-4 flex flex-col gap-2.5 ${
                    isRootCause
                      ? 'border-[rgba(255,91,51,0.42)]'
                      : isCascading
                        ? 'border-[rgba(255,178,36,0.36)]'
                        : ''
                  }`}
                >
                  <div className="flex items-center justify-between gap-2">
                    <span className="text-[13.5px] font-semibold text-ink-1 truncate">{comp.name}</span>
                    <span
                      className={`inline-flex items-center gap-1.5 text-xs font-medium shrink-0 ${
                        isRootCause ? 'text-flame' : isCascading ? 'text-amber' : comp.up ? 'text-mint' : 'text-amber'
                      }`}
                    >
                      <span
                        className={`ops-dot ${
                          isRootCause ? 'ops-dot-flame' : isCascading ? 'ops-dot-amber' : comp.up ? 'ops-dot-mint' : 'ops-dot-amber'
                        }`}
                        aria-hidden="true"
                      />
                      <span>
                        {isRootCause
                          ? '真正源头'
                          : isCascading
                            ? comp.up
                              ? '在线 · 依赖受损'
                              : '被连累'
                            : comp.up
                              ? '正常在线'
                              : '被连累'}
                      </span>
                    </span>
                  </div>

                  <div className={`text-xs ${isRootCause ? 'text-flame' : isCascading ? 'text-amber' : comp.up ? 'text-mint' : 'text-amber'}`}>
                    {comp.detail}
                  </div>

                  <div className="ops-mono text-xs text-ink-3 truncate" title={comp.endpoint}>
                    [{comp.domain}{comp.protocol ? ` · ${comp.protocol}` : ''}] {comp.endpoint}
                  </div>

                  {comp.containerName && (
                    <div className="flex items-center gap-2 flex-wrap pt-1">
                      <span className="ops-mono text-xs text-ink-2 inline-flex items-center gap-1">
                        <Box size={11} aria-hidden="true" /> {comp.containerName}
                      </span>
                      {cInfo && (
                        <span
                          className={`ops-badge ${
                            cInfo.running
                              ? 'ops-badge-ok'
                              : (cInfo.diagnosisTag?.toUpperCase().includes('PAUSED')
                                || cInfo.oomKilled || cInfo.exitCode === 137 || (cInfo.found && cInfo.exitCode !== 0))
                                ? 'ops-badge-danger'
                                : 'ops-badge-warn'
                          }`}
                        >
                          {formatContainerTag(cInfo.diagnosisTag)}
                        </span>
                      )}
                    </div>
                  )}

                  {isCascading && comp.blockedBy.length > 0 && (
                    <div className="text-xs text-amber">
                      受上游离线依赖阻塞：{comp.blockedBy.join('、')}
                    </div>
                  )}

                  {isRootCause && comp.dockerHint && (
                    <div className="text-xs text-ink-2">
                      优先恢复：<code className="ops-mono text-volt">{comp.dockerHint}</code>
                    </div>
                  )}

                  <div className="flex items-center justify-end gap-1.5 pt-2.5 mt-auto border-t border-line-1">
                    {cInfo && cInfo.tailLogs.length > 0 && (
                      <button
                        type="button"
                        className="ops-btn-text !min-h-[30px] !text-xs"
                        onClick={() => setInspectContainer(cInfo)}
                      >
                        退出日志 ({cInfo.tailLogs.length})
                      </button>
                    )}
                    {comp.dockerHint && (
                      <button
                        type="button"
                        className="ops-btn-text !min-h-[30px] !text-xs"
                        onClick={() => handleCopyCommand(comp.dockerHint)}
                      >
                        复制命令
                      </button>
                    )}
                  </div>
                </article>
              );
            })}
          </div>
        )}

        {/* 容器退出前日志展开面板 */}
        {inspectContainer && (
          <div className="ops-panel p-4 border-[rgba(200,247,81,0.30)] flex flex-col gap-2">
            <div className="flex items-center justify-between gap-2 flex-wrap">
              <span className="ops-mono text-xs text-volt font-semibold">
                容器退出前日志：{inspectContainer.containerName} · {formatContainerTag(inspectContainer.diagnosisTag)}
              </span>
              <button
                type="button"
                className="ops-btn-text !min-h-[30px] !text-xs"
                onClick={() => setInspectContainer(null)}
              >
                关闭日志
              </button>
            </div>
            <pre className="ops-code-block max-h-[220px]">
              {inspectContainer.tailLogs.join('\n') || '暂无日志内容'}
            </pre>
          </div>
        )}
      </section>

      {/* 运行态指标（Actuator / Prometheus，可选配置） */}
      {deepStatus && (
        <section className="ops-panel p-4 flex flex-col gap-3">
          <div className="flex items-center justify-between gap-3 flex-wrap">
            <div className="flex items-center gap-2">
              <Activity size={15} className="text-volt shrink-0" aria-hidden="true" />
              <strong className="text-sm text-ink-1">运行态指标（Actuator / Prometheus）</strong>
            </div>
            <span className="ops-mono text-[11px] text-ink-3">
              {deepStatus.runtimeMetrics.configured
                ? `Actuator：${deepStatus.runtimeMetrics.actuatorStatus || 'UNKNOWN'}`
                : '未配置指标端点'}
            </span>
          </div>
          {!deepStatus.runtimeMetrics.configured ? (
            <div className="text-xs text-ink-3 leading-relaxed">
              {deepStatus.runtimeMetrics.actuatorSummary
                || '未配置运行态指标端点：请在项目档案的 probeConfig 中填写 Actuator 健康检查地址或 Prometheus 指标地址'}
            </div>
          ) : (
            <div className="flex flex-col gap-2">
              <div className="flex items-center gap-2 flex-wrap text-xs">
                <span className={`ops-badge ${deepStatus.runtimeMetrics.actuatorReachable ? 'ops-badge-ok' : 'ops-badge-warn'}`}>
                  Actuator {deepStatus.runtimeMetrics.actuatorReachable ? '可达' : '不可达'} · {deepStatus.runtimeMetrics.actuatorStatus}
                </span>
                {deepStatus.runtimeMetrics.metricsUrl && (
                  <span className={`ops-badge ${deepStatus.runtimeMetrics.metricsReachable ? 'ops-badge-ok' : 'ops-badge-warn'}`}>
                    Prometheus {deepStatus.runtimeMetrics.metricsReachable ? '可达' : '不可达'}
                  </span>
                )}
              </div>
              {deepStatus.runtimeMetrics.actuatorSummary && (
                <pre className="ops-code-block max-h-[130px]">{deepStatus.runtimeMetrics.actuatorSummary}</pre>
              )}
              {Object.keys(deepStatus.runtimeMetrics.keyMetrics).length > 0 && (
                <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-2">
                  {Object.entries(deepStatus.runtimeMetrics.keyMetrics).map(([k, v]) => (
                    <div key={k} className="rounded-[8px] border border-line-1 px-3 py-2 flex flex-col gap-0.5 min-w-0">
                      <span className="ops-mono text-[11px] text-ink-3 truncate" title={k}>{k}</span>
                      <span className="ops-mono text-xs text-ink-1 truncate" title={v}>{v}</span>
                    </div>
                  ))}
                </div>
              )}
            </div>
          )}
        </section>
      )}

      {/* 多语言根异常深度提取 & 脱敏源码上下文预览 */}
      {deepStatus && (
        <section className="ops-panel p-4 flex flex-col gap-3">
          <div className="flex items-center justify-between gap-3 flex-wrap">
            <div className="flex items-center gap-2">
              <Bug size={15} className="text-flame shrink-0" aria-hidden="true" />
              <strong className="text-sm text-ink-1">
                日志里的真实报错（5 语言堆栈去噪 · 已揪出 {deepStatus.rootExceptions.length} 条根异常）
              </strong>
            </div>
            <span className="ops-mono text-[11px] text-ink-3">
              Java / Python / Node / Go / PHP · 自动过滤杂音并密钥脱敏
            </span>
          </div>

          {deepStatus.rootExceptions.length === 0 ? (
            <DashboardEmptyState
              title="日志中暂未发现报错异常"
              description="已扫描全部已配置日志源，目前未检出根异常堆栈。"
            />
          ) : (
            <div className="flex flex-col divide-y divide-line-1">
              {deepStatus.rootExceptions.map((ex, idx) => {
                const key = `${ex.sourceName}-${ex.exceptionType}-${idx}`;
                return (
                  <article key={key} className="py-3 first:pt-1 last:pb-0 flex flex-col gap-2 pl-3 border-l-2 border-flame">
                    <div className="flex items-center justify-between gap-2 flex-wrap">
                      <div className="flex items-center gap-2 flex-wrap">
                        <span className="ops-domain-code">{ex.language}</span>
                        <span className="ops-mono text-[11px] text-ink-3">
                          {ex.sourceName} ({ex.sourceType})
                        </span>
                        <strong className="ops-mono text-xs text-flame">{ex.exceptionType}</strong>
                      </div>
                      {ex.sourceFile && (
                        selectedProject?.sourceMode === 'NONE' ? (
                          <span
                            className="ops-mono text-[11px] text-ink-3"
                            title="当前项目未关联源码仓库（sourceMode=NONE），请在项目配置中关联 Git 或本机目录后查看代码"
                          >
                            未关联源码仓库（仅定位路径）
                          </span>
                        ) : (
                          <button
                            type="button"
                            className="ops-btn-volt-link !min-h-[30px] !text-xs"
                            disabled={snippetLoadingKey === key}
                            onClick={() => handleLoadSnippet(key, ex.sourceFile!, ex.lineNumber)}
                          >
                            <Code2 size={13} aria-hidden="true" />
                            <span>{snippetLoadingKey === key ? '读取中...' : '看报错代码 (脱敏 ±25 行)'}</span>
                          </button>
                        )
                      )}
                    </div>

                    {ex.rootMessage && (
                      <div className="text-[13px] text-ink-1 leading-relaxed">{ex.rootMessage}</div>
                    )}

                    {ex.sourceFile && (
                      <div className="ops-mono text-xs text-volt">
                        业务定位：{ex.sourceFile}
                        {ex.lineNumber ? `:${ex.lineNumber}` : ''}
                        {ex.businessClassOrFunc ? ` （${ex.businessClassOrFunc}）` : ''}
                      </div>
                    )}

                    {ex.keyFrames.length > 0 && (
                      <details className="ops-log-disclosure">
                        <summary>展开关键业务堆栈帧（{ex.keyFrames.length} 帧）</summary>
                        <div className="mt-2">
                          <pre className="ops-code-block">{ex.keyFrames.join('\n')}</pre>
                        </div>
                      </details>
                    )}
                  </article>
                );
              })}
            </div>
          )}

          {snippetError && <div className="text-xs text-flame">读取源码失败：{snippetError}</div>}

          {activeSnippet && (
            <div className="rounded-[10px] border border-[rgba(200,247,81,0.32)] bg-code p-3.5 flex flex-col gap-2">
              <div className="flex items-center justify-between gap-2 flex-wrap">
                <span className="ops-mono text-xs text-volt">
                  只读源码窗口：{activeSnippet.relativePath}（L{activeSnippet.startLine}–L
                  {activeSnippet.endLine} / 共 {activeSnippet.totalLines} 行）
                </span>
                <div className="flex items-center gap-2">
                  {activeSnippet.redacted && (
                    <span className="ops-badge ops-badge-warn">已自动脱敏密钥</span>
                  )}
                  <button
                    type="button"
                    className="ops-btn-text !min-h-[28px] !text-xs"
                    onClick={() => setActiveSnippet(null)}
                  >
                    收起
                  </button>
                </div>
              </div>
              <pre className="ops-code-block max-h-[320px] border-0 p-0">{activeSnippet.content}</pre>
            </div>
          )}

          {deepStatus.recentCommits.length > 0 && (
            <details className="ops-disclosure">
              <summary>
                <GitCommitHorizontal size={13} aria-hidden="true" />
                近期 Git 提交变更（{deepStatus.recentCommits.length} 条 · 排查最近回归）
              </summary>
              <div className="ops-disclosure-body flex flex-col gap-2">
                {deepStatus.recentCommits.map((c) => (
                  <div key={c.commitHash} className="ops-code-block py-2 px-3">
                    <span className="text-volt">{c.commitHash}</span> · {c.date} · {c.author} — {c.subject}
                    {c.changedFiles.length > 0 ? `\n  变更文件: ${c.changedFiles.join(', ')}` : ''}
                  </div>
                ))}
              </div>
            </details>
          )}
        </section>
      )}

      </>
      )}

      {/* 原生 <dialog> 新建/编辑项目档案弹窗 */}
      <dialog
        ref={dialogRef}
        className={`ops-dialog${!editingId && onboardTab === 'probe' ? ' ops-dialog-onboard' : ''}`}
        aria-labelledby={titleId}
        onCancel={(e) => {
          e.preventDefault();
          closeModal();
        }}
        onClick={(e) => {
          if (e.target === dialogRef.current) {
            closeModal();
          }
        }}
      >
        <form className="ops-dialog-shell" onSubmit={handleSubmit}>
          <div className="ops-dialog-header">
            <h1 id={titleId} className="m-0 ops-display text-[15px] font-semibold text-ink-1">
              {editingId ? '修改项目监控配置' : '接入新项目'}
            </h1>
            <button
              type="button"
              className="ops-icon-btn !w-8 !h-8"
              onClick={closeModal}
              aria-label="关闭弹窗"
            >
              <X size={15} aria-hidden="true" />
            </button>
          </div>

          {!editingId && (
            <div
              className="ops-onboard-tabs"
              role="tablist"
              aria-label="选择项目接入方式"
              onKeyDown={(e) => {
                const order: Array<'probe' | 'discover' | 'manual'> = ['probe', 'discover', 'manual'];
                const cur = order.indexOf(onboardTab);
                let next: 'probe' | 'discover' | 'manual' | null = null;
                if (e.key === 'ArrowRight') {
                  next = order[(cur + 1) % order.length];
                } else if (e.key === 'ArrowLeft') {
                  next = order[(cur - 1 + order.length) % order.length];
                }
                if (next) {
                  e.preventDefault();
                  setOnboardTab(next);
                  document.getElementById(`onboard-tab-${next}`)?.focus();
                }
              }}
            >
              <button
                type="button"
                role="tab"
                id="onboard-tab-probe"
                aria-selected={onboardTab === 'probe'}
                data-testid="onboard-tab-probe"
                className="ops-onboard-tab"
                onClick={() => {
                  setFormError(null);
                  setOnboardTab('probe');
                }}
              >
                <Globe size={13} aria-hidden="true" />
                <span>1. 自动识别</span>
              </button>
              <button
                type="button"
                role="tab"
                id="onboard-tab-discover"
                aria-selected={onboardTab === 'discover'}
                data-testid="onboard-tab-discover"
                className="ops-onboard-tab"
                onClick={() => {
                  setFormError(null);
                  setOnboardTab('discover');
                }}
              >
                <Radar size={13} aria-hidden="true" />
                <span>2. 本地发现</span>
              </button>
              <button
                type="button"
                role="tab"
                id="onboard-tab-manual"
                aria-selected={onboardTab === 'manual'}
                data-testid="onboard-tab-manual"
                className="ops-onboard-tab"
                onClick={() => {
                  setFormError(null);
                  setOnboardTab('manual');
                }}
              >
                <Pencil size={13} aria-hidden="true" />
                <span>3. 手动调整</span>
              </button>
            </div>
          )}

          <div className="ops-dialog-body scroller">
            {formError && (
              <div
                role="alert"
                className="rounded-[10px] px-3 py-2 bg-[rgba(255,91,51,0.12)] border border-[rgba(255,91,51,0.40)] text-flame text-xs"
              >
                {formError}
              </div>
            )}

            {!editingId && (
              <div role="tabpanel" aria-labelledby="onboard-tab-probe" hidden={onboardTab !== 'probe'}>
                <SmartProbePanel
                  onProbeUrl={onProbeProjectUrl}
                  onQuickSave={handleQuickSaveFromOnboarding}
                  onApplyDraftToManual={handleApplyProbeDraftToManual}
                  onSwitchToManual={() => setOnboardTab('manual')}
                  initialUrl={autoProbeUrl}
                  autoProbeSeq={autoProbeSeq}
                />
              </div>
            )}

            {!editingId && (
              <div role="tabpanel" aria-labelledby="onboard-tab-discover" hidden={onboardTab !== 'discover'}>
                <AutoDiscoverPanel
                  active={modalOpen && !editingId && onboardTab === 'discover'}
                  onDiscoverLocal={onDiscoverLocal}
                  onQuickSave={handleQuickSaveFromOnboarding}
                  onDiscoverDirectory={handleDiscoverDirFromAutoPanel}
                  onSwitchToManual={() => setOnboardTab('manual')}
                  onSwitchToProbe={() => setOnboardTab('probe')}
                  onApplyToManual={(payload) => {
                    setDeployEnv('local');
                    setForm((prev) => ({ ...prev, ...payload }));
                    setFormError(null);
                    setOnboardTab('manual');
                  }}
                  discoverPath={discoverPath}
                  setDiscoverPath={setDiscoverPath}
                  discoveringDir={discovering}
                  discoveredFiles={discoveredFiles}
                />
              </div>
            )}

            <div
              role={editingId ? undefined : 'tabpanel'}
              aria-labelledby={editingId ? undefined : 'onboard-tab-manual'}
              hidden={!editingId && onboardTab !== 'manual'}
              className="flex flex-col gap-4"
            >
            {/* 顶部二选一：本机项目 vs 云服务器项目 */}
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <button
                type="button"
                className={`rounded-[10px] p-3 text-left cursor-pointer flex flex-col gap-1 border transition-colors ${
                  deployEnv === 'local'
                    ? 'border-[rgba(200,247,81,0.45)] bg-[rgba(200,247,81,0.08)]'
                    : 'border-line-2 bg-surface-2 hover:border-line-3'
                }`}
                onClick={() => handleSwitchDeployEnv('local')}
              >
                <span
                  className={`text-[13px] font-semibold inline-flex items-center gap-2 ${
                    deployEnv === 'local' ? 'text-volt' : 'text-ink-1'
                  }`}
                >
                  <FolderSearch size={14} aria-hidden="true" /> 1. 本机电脑上的项目
                </span>
                <span className="text-xs text-ink-3">
                  贴入电脑文件夹路径，自动帮你填好所有服务和日志
                </span>
              </button>

              <button
                type="button"
                className={`rounded-[10px] p-3 text-left cursor-pointer flex flex-col gap-1 border transition-colors ${
                  deployEnv === 'remote'
                    ? 'border-[rgba(200,247,81,0.45)] bg-[rgba(200,247,81,0.08)]'
                    : 'border-line-2 bg-surface-2 hover:border-line-3'
                }`}
                onClick={() => handleSwitchDeployEnv('remote')}
              >
                <span
                  className={`text-[13px] font-semibold inline-flex items-center gap-2 ${
                    deployEnv === 'remote' ? 'text-volt' : 'text-ink-1'
                  }`}
                >
                  <Globe size={14} aria-hidden="true" /> 2. 云服务器 / 远端项目
                </span>
                <span className="text-xs text-ink-3">
                  直接填服务器网址或 IP:端口，还可选挂 Git 仓库看报错代码
                </span>
              </button>
            </div>

            {deployEnv === 'local' ? (
              <div className="rounded-[10px] p-3 bg-code border border-line-1 flex flex-col gap-2">
                <div className="text-xs font-semibold text-volt">
                  省事一步：贴入项目在本机电脑里的文件夹路径，自动扫描填充
                </div>
                <div className="flex items-center gap-2">
                  <Input
                    className="ops-mono"
                    placeholder="例如：D:\workspace\my-project"
                    aria-label="本机项目文件夹路径"
                    value={discoverPath}
                    onChange={(e) => setDiscoverPath(e.target.value)}
                  />
                  <button
                    type="button"
                    className="ops-btn-volt !min-h-[32px] shrink-0"
                    disabled={discovering}
                    onClick={handleRunDiscover}
                  >
                    <FolderSearch size={13} aria-hidden="true" />
                    <span>{discovering ? '扫描中...' : '自动扫描填充'}</span>
                  </button>
                </div>
                {discoveredFiles.length > 0 && (
                  <div className="text-xs text-ink-3">
                    已自动找到配置文件：
                    <code className="ops-mono text-ink-2">{discoveredFiles.slice(0, 6).join(', ')}</code>
                  </div>
                )}
              </div>
            ) : (
              <div className="rounded-[10px] p-3 bg-code border border-line-1 flex flex-col gap-1">
                <div className="text-xs font-semibold text-mint">接入云服务器项目只需 3 步：</div>
                <div className="text-xs text-ink-2 leading-relaxed">
                  ① 下面填个项目名称和代号；② 在「服务列表」填入服务器网址（如{' '}
                  <code className="ops-mono">https://你的域名/health</code>）或端口（如{' '}
                  <code className="ops-mono">1.2.3.4:3306</code>）；③ 想看报错代码就选「关联 Git 代码库」，想拉日志或一键恢复就展开底部「高级配置」。
                </div>
              </div>
            )}

            {/* Step 2: 项目基础与源码模式 */}
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-4 items-end">
              <div className="ops-field">
                <label className="ops-field-label" htmlFor="proj-key">
                  项目代号 *
                </label>
                <Input
                  id="proj-key"
                  className="ops-mono"
                  required
                  placeholder="英文/数字/短横线，如 my-blog-server"
                  value={form.projectKey}
                  onChange={(e) => setForm((p) => ({ ...p, projectKey: e.target.value }))}
                />
              </div>

              <div className="ops-field">
                <label className="ops-field-label" htmlFor="proj-name">
                  项目名称 *
                </label>
                <Input
                  id="proj-name"
                  required
                  placeholder="方便自己认的名字，如 我的云端博客"
                  value={form.displayName}
                  onChange={(e) => setForm((p) => ({ ...p, displayName: e.target.value }))}
                />
              </div>

              <div className="ops-field">
                <label className="ops-field-label" htmlFor="proj-type">
                  服务语言
                </label>
                <Select
                  id="proj-type"
                  className="w-full"
                  getPopupContainer={(node) => node.parentElement ?? document.body}
                  value={form.projectType}
                  onChange={(val) => setForm((p) => ({ ...p, projectType: val }))}
                  options={[
                    { value: 'JAVA_SPRING', label: 'Java (Spring Boot)' },
                    { value: 'PYTHON', label: 'Python' },
                    { value: 'NODE', label: 'Node.js / 前端服务' },
                    { value: 'GO', label: 'Go' },
                    { value: 'DOCKER_COMPOSE', label: 'Docker 多服务组合' },
                    { value: 'GENERIC', label: '其他 / 不确定' },
                  ]}
                />
              </div>

              <div className="ops-field">
                <label className="ops-field-label" htmlFor="proj-source-mode">
                  关联代码（可选，用于定位报错行）
                </label>
                <Select
                  id="proj-source-mode"
                  className="w-full"
                  getPopupContainer={(node) => node.parentElement ?? document.body}
                  value={form.sourceMode}
                  onChange={(val) => setForm((p) => ({ ...p, sourceMode: val }))}
                  options={[
                    { value: 'NONE', label: '不关联代码（只看运行状态和日志）' },
                    { value: 'REMOTE_GIT', label: '关联 Git 仓库（只读拉取）' },
                    { value: 'LOCAL_PATH', label: '关联本机代码文件夹' },
                  ]}
                />
              </div>

              {form.sourceMode === 'LOCAL_PATH' && (
                <div className="ops-field">
                  <label className="ops-field-label" htmlFor="proj-repo-root">
                    本机代码文件夹
                  </label>
                  <Input
                    id="proj-repo-root"
                    className="ops-mono"
                    value={form.repoRoot ?? ''}
                    onChange={(e) => setForm((p) => ({ ...p, repoRoot: e.target.value }))}
                  />
                </div>
              )}

              {form.sourceMode === 'REMOTE_GIT' && (
                <>
                  <div className="ops-field">
                    <label className="ops-field-label" htmlFor="proj-git-url">
                      Git 仓库网址 (HTTPS)
                    </label>
                    <Input
                      id="proj-git-url"
                      className="ops-mono"
                      placeholder="https://github.com/你的用户名/仓库名.git"
                      value={form.gitRepoUrl ?? ''}
                      onChange={(e) => setForm((p) => ({ ...p, gitRepoUrl: e.target.value }))}
                    />
                  </div>
                  <div className="ops-field">
                    <label className="ops-field-label" htmlFor="proj-git-branch">
                      分支名称
                    </label>
                    <Input
                      id="proj-git-branch"
                      className="ops-mono"
                      value={form.gitBranch ?? 'main'}
                      onChange={(e) => setForm((p) => ({ ...p, gitBranch: e.target.value }))}
                    />
                  </div>
                  <div className="ops-field">
                    <label className="ops-field-label" htmlFor="proj-git-token">
                      私有仓库只读令牌（公开仓库留空）
                    </label>
                    <Input.Password
                      id="proj-git-token"
                      className="ops-mono"
                      autoComplete="new-password"
                      placeholder={
                        editingProject?.gitTokenConfigured
                          ? '已保存令牌（留空不修改，填新值则替换）'
                          : '如 GitHub 只读访问令牌，只给该仓库读取权限'
                      }
                      value={form.gitAccessToken ?? ''}
                      onChange={(e) => setForm((p) => ({ ...p, gitAccessToken: e.target.value }))}
                    />
                    <span className="text-xs text-ink-3">
                      令牌加密保存，不会回显、不进日志；请使用最小只读权限的专用令牌，不要填账号密码。
                    </span>
                    {editingProject?.gitTokenConfigured && (
                      <Checkbox
                        checked={Boolean(form.clearGitAccessToken)}
                        onChange={(e) =>
                          setForm((p) => ({ ...p, clearGitAccessToken: e.target.checked }))
                        }
                      >
                        清除已保存的令牌
                      </Checkbox>
                    )}
                  </div>
                </>
              )}

              <div className="ops-field">
                <label className="ops-field-label" htmlFor="proj-base-pkg">
                  代码目录前缀（可选）
                </label>
                <Input
                  id="proj-base-pkg"
                  className="ops-mono"
                  placeholder="不确定可以留空，如 com.mycompany.shop"
                  value={form.basePackage ?? ''}
                  onChange={(e) => setForm((p) => ({ ...p, basePackage: e.target.value }))}
                />
              </div>
            </div>

            {/* 定时巡检开关 */}
            <div className="flex items-center justify-between gap-4 flex-wrap p-3 rounded-[10px] bg-code border border-line-1">
              <div className="flex items-center gap-3">
                <Switch
                  size="small"
                  checked={form.patrolEnabled}
                  onChange={(checked) => setForm((p) => ({ ...p, patrolEnabled: checked }))}
                />
                <span className="text-[13px] text-ink-1">
                  开启后台自动巡检（异常自动建单 · 相同故障自动合并防刷屏）
                </span>
              </div>
              <div className="inline-flex items-center gap-2 text-xs text-ink-3">
                <span>巡检间隔（秒）：</span>
                <InputNumber
                  min={15}
                  max={3600}
                  size="small"
                  className="ops-mono w-24"
                  value={form.patrolIntervalSec}
                  onChange={(val) => setForm((p) => ({ ...p, patrolIntervalSec: Number(val) || 60 }))}
                />
              </div>
            </div>

            {/* 高级：服务器信号配置折叠区 */}
            <details className="ops-disclosure">
              <summary>高级：监控地址与信号上报方式（选填）</summary>
              <div className="ops-disclosure-body flex flex-col gap-3">
                <span className="text-xs text-ink-3">
                  填写健康检查或指标地址后，巡检与排查会自动拉取；日志地址会自动登记为远端日志源。
                </span>
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                  <div className="ops-field">
                    <label className="ops-field-label" htmlFor="proj-signal-server">服务根地址</label>
                    <Input id="proj-signal-server" className="ops-mono" placeholder="https://你的域名 或 http://IP:端口"
                      value={form.signalConfig?.serverBaseUrl ?? ''}
                      onChange={(e) => updateSignalConfig({ serverBaseUrl: e.target.value })} />
                  </div>
                  <div className="ops-field">
                    <label className="ops-field-label" htmlFor="proj-signal-health">健康检查地址</label>
                    <Input id="proj-signal-health" className="ops-mono" placeholder="https://…/actuator/health 或 /health"
                      value={form.signalConfig?.healthUrl ?? ''}
                      onChange={(e) => updateSignalConfig({ healthUrl: e.target.value })} />
                  </div>
                  <div className="ops-field">
                    <label className="ops-field-label" htmlFor="proj-signal-logs">日志读取地址</label>
                    <Input id="proj-signal-logs" className="ops-mono" placeholder="https://…/logs/tail（返回最近日志文本）"
                      value={form.signalConfig?.logsUrl ?? ''}
                      onChange={(e) => updateSignalConfig({ logsUrl: e.target.value })} />
                  </div>
                  <div className="ops-field">
                    <label className="ops-field-label" htmlFor="proj-signal-metrics">监控指标地址</label>
                    <Input id="proj-signal-metrics" className="ops-mono" placeholder="https://…/actuator/prometheus 或 /metrics"
                      value={form.signalConfig?.metricsUrl ?? ''}
                      onChange={(e) => updateSignalConfig({ metricsUrl: e.target.value })} />
                  </div>
                  <div className="ops-field">
                    <label className="ops-field-label" htmlFor="proj-signal-mode">采集方式</label>
                    <Select id="proj-signal-mode" className="w-full"
                      getPopupContainer={(node) => node.parentElement ?? document.body}
                      value={form.signalConfig?.collectMode ?? 'PULL'}
                      onChange={(val) => updateSignalConfig({ collectMode: val })}
                      options={[
                        { value: 'PULL', label: '定时去查（主动拉取上面地址）' },
                        { value: 'PUSH', label: '由服务主动发过来（推送上报）' },
                      ]} />
                  </div>
                  <div className="ops-field">
                    <label className="ops-field-label" htmlFor="proj-signal-source">推送数据格式（主动上报时用）</label>
                    <Select id="proj-signal-source" className="w-full"
                      getPopupContainer={(node) => node.parentElement ?? document.body}
                      value={form.signalConfig?.ingestSource ?? 'health'}
                      onChange={(val) => updateSignalConfig({ ingestSource: val })}
                      options={[
                        { value: 'health', label: '健康状态' },
                        { value: 'jsonlog', label: 'JSON 日志' },
                        { value: 'prometheus', label: '监控指标文本' },
                        { value: 'docker', label: '容器事件' },
                        { value: 'change', label: '发布/变更记录' },
                        { value: 'k8s', label: 'Kubernetes 事件' },
                        { value: 'otlp', label: '链路追踪（OTLP）' },
                      ]} />
                  </div>
                </div>
                <div className="flex items-center gap-3 flex-wrap">
                  <span className="text-xs text-ink-3">采集间隔（秒）：</span>
                  <InputNumber min={15} max={3600} size="small" className="ops-mono w-24"
                    value={form.signalConfig?.intervalSec ?? 60}
                    onChange={(val) => updateSignalConfig({ intervalSec: Number(val) || 60 })} />
                  <Button size="small" loading={signalChecking} onClick={() => void handleSignalSelfCheck()}>
                    连通性自检
                  </Button>
                  <span className="text-xs text-ink-3">
                    主动上报需先在「AI 凭证与审计」签发凭证。
                  </span>
                </div>
                {signalCheck && <span className="text-xs text-ink-2">{signalCheck}</span>}
              </div>
            </details>

            {/* 服务列表编辑器 */}
            <div className="flex flex-col gap-2">
              <div className="flex items-center justify-between gap-2">
                <span className="ops-field-label text-ink-2">
                  这个项目包含哪些服务（填网址或 服务器IP:端口，共 {form.topology.length} 个）
                </span>
                <button
                  type="button"
                  className="ops-btn-volt-link !min-h-[30px] !text-xs"
                  onClick={addTopologyNode}
                >
                  <Plus size={13} aria-hidden="true" />
                  <span>添加一个服务</span>
                </button>
              </div>

              {form.topology.length === 0 ? (
                <div className="rounded-[10px] border border-dashed border-line-2 p-4 text-center text-xs text-ink-3">
                  暂未添加服务节点，点击右上角「添加一个服务」或使用上方自动扫描填充。
                </div>
              ) : (
                <div className="flex flex-col gap-2 overflow-x-auto pb-1">
                  <div className="grid grid-cols-[96px_116px_88px_72px_minmax(150px,1.5fr)_100px_100px_32px] gap-2 px-1 text-xs text-ink-3 min-w-[780px]">
                    <span>服务编号</span>
                    <span>中文名称</span>
                    <span>类型</span>
                    <span>方式</span>
                    <span>网址 或 IP:端口</span>
                    <span>本机容器</span>
                    <span>依赖谁</span>
                    <span />
                  </div>
                  {form.topology.map((node, idx) => (
                    <div
                      key={`${node.id}-${idx}`}
                      className="grid grid-cols-[96px_116px_88px_72px_minmax(150px,1.5fr)_100px_100px_32px] gap-2 items-center min-w-[780px]"
                    >
                      <Input
                        size="small"
                        className="ops-mono"
                        placeholder="如 web"
                        value={node.id}
                        onChange={(e) => updateTopologyNode(idx, { id: e.target.value })}
                      />
                      <Input
                        size="small"
                        placeholder="如 主网站"
                        value={node.name}
                        onChange={(e) => updateTopologyNode(idx, { name: e.target.value })}
                      />
                      <Select
                        size="small"
                        getPopupContainer={(el) => el.parentElement ?? document.body}
                        value={node.domain}
                        onChange={(val) => updateTopologyNode(idx, { domain: val })}
                        options={[
                          { value: 'APP', label: '网站/接口' },
                          { value: 'DB', label: '数据库' },
                          { value: 'REDIS', label: '缓存' },
                          { value: 'MQ', label: '消息队列' },
                        ]}
                      />
                      <Select
                        size="small"
                        getPopupContainer={(el) => el.parentElement ?? document.body}
                        value={node.protocol}
                        onChange={(val) => updateTopologyNode(idx, { protocol: val })}
                        options={[
                          { value: 'HTTP', label: '网址' },
                          { value: 'TCP', label: '端口' },
                        ]}
                      />
                      <Input
                        size="small"
                        className="ops-mono"
                        placeholder="https://... 或 IP:端口"
                        value={node.endpoint}
                        onChange={(e) => updateTopologyNode(idx, { endpoint: e.target.value })}
                      />
                      <Input
                        size="small"
                        className="ops-mono"
                        placeholder="选填"
                        value={node.containerName ?? ''}
                        onChange={(e) => updateTopologyNode(idx, { containerName: e.target.value || null })}
                      />
                      <Input
                        size="small"
                        className="ops-mono"
                        placeholder="如 db,redis"
                        value={(node.dependsOn ?? []).join(',')}
                        onChange={(e) =>
                          updateTopologyNode(idx, {
                            dependsOn: e.target.value
                              .split(',')
                              .map((s) => s.trim())
                              .filter(Boolean),
                          })
                        }
                      />
                      <Button
                        type="text"
                        danger
                        size="small"
                        onClick={() => removeTopologyNode(idx)}
                        aria-label="删除服务"
                        icon={<Trash2 size={13} aria-hidden="true" />}
                      />
                    </div>
                  ))}
                </div>
              )}
            </div>

            {/* 高级配置折叠区：日志源 & 远端自愈 Webhook */}
            <details className="ops-disclosure">
              <summary>
                高级：报错日志来源（{form.logSources.length}）与一键恢复接口（{form.remediationWebhooks.length}，需你确认）
              </summary>
              <div className="ops-disclosure-body flex flex-col gap-4">
                <div className="flex flex-col gap-2">
                  <div className="flex items-center justify-between gap-2">
                    <span className="ops-field-label text-ink-2">
                      日志来源（本机文件 / Docker 容器 / 服务器日志网址）
                    </span>
                    <button
                      type="button"
                      className="ops-btn-volt-link !min-h-[28px] !text-xs"
                      onClick={addLogSource}
                    >
                      <Plus size={12} aria-hidden="true" />
                      <span>添加日志来源</span>
                    </button>
                  </div>
                  {form.logSources.map((src, idx) => (
                    <div
                      key={`${src.id}-${idx}`}
                      className="grid grid-cols-[1fr_140px_2fr_1fr_32px] gap-2 items-center"
                    >
                      <Input
                        size="small"
                        placeholder="日志名称"
                        value={src.name}
                        onChange={(e) => updateLogSource(idx, { name: e.target.value })}
                      />
                      <Select
                        size="small"
                        getPopupContainer={(el) => el.parentElement ?? document.body}
                        value={src.type}
                        onChange={(val) => updateLogSource(idx, { type: val as LogSourceConfig['type'] })}
                        options={[
                          { value: 'LOCAL_FILE', label: '本机日志文件' },
                          { value: 'DOCKER_CONTAINER', label: '本机容器日志' },
                          { value: 'REMOTE_HTTP_TAIL', label: '服务器日志网址' },
                        ]}
                      />
                      <Input
                        size="small"
                        className="ops-mono"
                        placeholder="文件名 / 容器名 / https://服务器日志网址"
                        value={src.pathOrTarget}
                        onChange={(e) => updateLogSource(idx, { pathOrTarget: e.target.value })}
                      />
                      <Input
                        size="small"
                        className="ops-mono"
                        placeholder="ENV_VAR 或 X-Test-Token:ENV_VAR"
                        value={src.authHeaderEnv ?? ''}
                        onChange={(e) => updateLogSource(idx, { authHeaderEnv: e.target.value || null })}
                      />
                      <Button
                        type="text"
                        danger
                        size="small"
                        onClick={() => removeLogSource(idx)}
                        aria-label="删除日志源"
                        icon={<Trash2 size={13} aria-hidden="true" />}
                      />
                    </div>
                  ))}
                </div>

                <div className="flex flex-col gap-2">
                  <div className="flex items-center justify-between gap-2">
                    <span className="ops-field-label text-ink-2">
                      服务器一键恢复接口（只有你点同意后才会调用）
                    </span>
                    <button
                      type="button"
                      className="ops-btn-volt-link !min-h-[28px] !text-xs"
                      onClick={addWebhook}
                    >
                      <Plus size={12} aria-hidden="true" />
                      <span>添加恢复接口</span>
                    </button>
                  </div>
                  {form.remediationWebhooks.map((wh, idx) => (
                    <div
                      key={`${wh.id}-${idx}`}
                      className="flex flex-col gap-1.5 rounded-md border border-line/70 p-2"
                    >
                      <div className="grid grid-cols-[120px_1fr_1fr_2fr_84px_32px] gap-2 items-center">
                        <Input
                          size="small"
                          className="ops-mono"
                          placeholder="webhookId"
                          value={wh.id}
                          onChange={(e) => updateWebhook(idx, { id: e.target.value })}
                        />
                        <Input
                          size="small"
                          placeholder="恢复动作名称"
                          value={wh.name}
                          onChange={(e) => updateWebhook(idx, { name: e.target.value })}
                        />
                        <Input
                          size="small"
                          className="ops-mono"
                          placeholder="对应服务编号"
                          value={wh.targetNodeId}
                          onChange={(e) => updateWebhook(idx, { targetNodeId: e.target.value })}
                        />
                        <Input
                          size="small"
                          className="ops-mono"
                          placeholder="http(s)://你的服务器/heal"
                          value={wh.url}
                          onChange={(e) => updateWebhook(idx, { url: e.target.value })}
                        />
                        <Select
                          size="small"
                          getPopupContainer={(el) => el.parentElement ?? document.body}
                          value={wh.method}
                          onChange={(val) => updateWebhook(idx, { method: val })}
                          options={[
                            { value: 'POST', label: 'POST' },
                            { value: 'PUT', label: 'PUT' },
                          ]}
                        />
                        <Button
                          type="text"
                          danger
                          size="small"
                          onClick={() => removeWebhook(idx)}
                          aria-label="删除 Webhook"
                          icon={<Trash2 size={13} aria-hidden="true" />}
                        />
                      </div>
                      <div className="grid grid-cols-1 sm:grid-cols-2 gap-2 items-center">
                        <Input
                          size="small"
                          className="ops-mono"
                          placeholder='请求体 JSON（如 {"action":"restart","container":"app-redis"}）'
                          value={wh.bodyTemplate ?? ''}
                          onChange={(e) => updateWebhook(idx, { bodyTemplate: e.target.value || null })}
                        />
                        <Input
                          size="small"
                          className="ops-mono"
                          placeholder="鉴权环境变量（如 X-Heal-Token:OPS_HEAL_AGENT_TOKEN）"
                          value={wh.authHeaderEnv ?? ''}
                          onChange={(e) => updateWebhook(idx, { authHeaderEnv: e.target.value || null })}
                        />
                      </div>
                    </div>
                  ))}
                </div>
              </div>
            </details>
            </div>
          </div>

          <div className="ops-dialog-footer">
            <button type="button" className="ops-btn-text" onClick={closeModal}>
              {editingId || onboardTab === 'manual' ? '取消' : '关闭'}
            </button>
            {(editingId || onboardTab === 'manual') && (
              <button type="submit" className="ops-btn-volt" disabled={saving}>
                {saving ? '保存中...' : editingId ? '保存修改' : '保存并接入项目'}
              </button>
            )}
          </div>
        </form>
      </dialog>

      <DemoOnboardingWalkthrough
        open={walkthroughOpen}
        onClose={() => setWalkthroughOpen(false)}
        onSwitchToLive={onSwitchToLive}
      />
    </div>
  );
}
