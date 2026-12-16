import {
  AlertTriangle,
  ArrowRight,
  Box,
  Bug,
  CheckCircle2,
  Code2,
  FolderSearch,
  GitBranch,
  GitCommitHorizontal,
  Globe,
  Link2,
  Pencil,
  Plus,
  Radar,
  RefreshCw,
  Server,
  ShieldAlert,
  Stethoscope,
  Trash2,
  X,
} from 'lucide-react';
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import type {
  ContainerRuntimeInfo,
  DiscoverDraftResponse,
  LogSourceConfig,
  ProjectDeepStatus,
  ProjectDiagnoseResult,
  ProjectProfile,
  ProjectStatusSnapshot,
  ProjectUpsertRequest,
  RemediationWebhookConfig,
  SourceSnippetEvidence,
  TopologyNode,
} from '../types/opspilot';

interface ProjectAccessViewProps {
  mode: 'live' | 'demo';
  projects: ProjectProfile[];
  selectedProjectId: number | null;
  statusSnapshot: ProjectStatusSnapshot | null;
  deepStatus: ProjectDeepStatus | null;
  busy: boolean;
  latestDiagnosis: ProjectDiagnoseResult | null;
  onSelectProject: (id: number) => void;
  onRefreshStatus: (id: number) => void;
  onDiscover: (repoRoot: string) => Promise<DiscoverDraftResponse>;
  onSaveProject: (editingId: number | null, payload: ProjectUpsertRequest) => Promise<void>;
  onDeleteProject: (id: number) => Promise<void>;
  onReadSourceSnippet: (projectId: number, relativePath: string, line?: number | null) => Promise<SourceSnippetEvidence>;
  onDiagnoseProject: (projectId: number) => void;
  onOpenTicket: (ticketId: number) => void;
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
  if (upper.includes('RUNNING')) return '容器运行中 (Running)';
  if (upper.includes('OOM') || upper.includes('137')) return '内存爆了被强杀 (OOM / ExitCode 137)';
  if (upper.includes('STOPPED_NORMALLY') || upper.includes('EXITCODE 0')) return '已手动停止 (ExitCode 0)';
  if (upper.includes('CRASH') || upper.includes('EXITCODE')) return `报错异常退出 (${raw})`;
  if (upper.includes('NOT_FOUND')) return '本机无此容器 (Not Found)';
  return raw || '未知状态';
}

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
  patrolEnabled: false,
  patrolIntervalSec: 60,
  remediationWebhooks: [],
  enabled: true,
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
  };
}

export function ProjectAccessView({
  mode,
  projects,
  selectedProjectId,
  statusSnapshot,
  deepStatus,
  busy,
  latestDiagnosis,
  onSelectProject,
  onRefreshStatus,
  onDiscover,
  onSaveProject,
  onDeleteProject,
  onReadSourceSnippet,
  onDiagnoseProject,
  onOpenTicket,
}: ProjectAccessViewProps) {
  const dialogRef = useRef<HTMLDialogElement | null>(null);
  const titleId = useId();

  const [modalOpen, setModalOpen] = useState(false);
  const [deployEnv, setDeployEnv] = useState<'local' | 'remote'>('local');
  const [editingId, setEditingId] = useState<number | null>(null);
  const [form, setForm] = useState<ProjectUpsertRequest>(EMPTY_FORM);
  const [discoverPath, setDiscoverPath] = useState('');
  const [discovering, setDiscovering] = useState(false);
  const [discoveredFiles, setDiscoveredFiles] = useState<string[]>([]);
  const [saving, setSaving] = useState(false);
  const [formError, setFormError] = useState<string | null>(null);
  const [activeSnippet, setActiveSnippet] = useState<SourceSnippetEvidence | null>(null);
  const [snippetLoadingKey, setSnippetLoadingKey] = useState<string | null>(null);
  const [snippetError, setSnippetError] = useState<string | null>(null);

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

  const openCreateModal = (env: 'local' | 'remote' = 'local') => {
    setEditingId(null);
    setDeployEnv(env);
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
                accept4xxAsAlive: true,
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
    setEditingId(project.id);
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
                  accept4xxAsAlive: true,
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

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!form.projectKey.trim() || !form.displayName.trim()) {
      setFormError('projectKey 和项目名称不能为空');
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
      accept4xxAsAlive: true,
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

  const rootCauses = statusSnapshot?.rootCauseCandidates ?? [];
  const cascadingNodes = statusSnapshot?.cascadingNodes ?? [];
  const overall = statusSnapshot?.overallStatus ?? 'DEGRADED';

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
      {/* 顶部多项目切换与操作栏 */}
      <section className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 14 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 12 }}>
          <div className="project-pill-bar" role="tablist" aria-label="已接入项目切换">
            {projects.map((p) => {
              const active = selectedProject?.id === p.id;
              return (
                <button
                  key={p.id}
                  type="button"
                  role="tab"
                  aria-selected={active}
                  className={`project-pill ${active ? 'active' : ''}`}
                  onClick={() => onSelectProject(p.id)}
                >
                  <Link2 size={13} aria-hidden="true" />
                  <span>{p.displayName}</span>
                  <span className="badge badge-neutral" style={{ fontSize: 10.5, padding: '1px 6px' }}>
                    {PROJECT_TYPE_LABELS[p.projectType] ?? p.projectType}
                  </span>
                </button>
              );
            })}
          </div>

          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
            <button type="button" className="btn btn-cyan btn-sm" onClick={() => openCreateModal('local')}>
              <Plus size={14} aria-hidden="true" /> 接入新项目
            </button>
            {selectedProject && (
              <>
                <button
                  type="button"
                  className="btn btn-sm"
                  disabled={busy}
                  onClick={() => onRefreshStatus(selectedProject.id)}
                >
                  <RefreshCw size={13} aria-hidden="true" /> {busy ? '检查中...' : '重新检查'}
                </button>
                <button
                  type="button"
                  className="btn btn-sm"
                  onClick={() => openEditModal(selectedProject)}
                >
                  <Pencil size={13} aria-hidden="true" /> 修改配置
                </button>
                <button
                  type="button"
                  className="btn btn-sm"
                  style={{ color: '#fda4af' }}
                  onClick={() => {
                    if (window.confirm(`确认删除项目「${selectedProject.displayName}」的监控配置吗？`)) {
                      onDeleteProject(selectedProject.id);
                    }
                  }}
                >
                  <Trash2 size={13} aria-hidden="true" /> 删除
                </button>
              </>
            )}
          </div>
        </div>

        {/* 当前项目档案摘要 */}
        {selectedProject && (
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10, paddingTop: 10, borderTop: '1px solid var(--border-subtle)' }}>
            <div style={{ display: 'flex', gap: 10, flexWrap: 'wrap', alignItems: 'center', fontSize: 12.5, color: '#cbd5e1' }}>
              <span className={`badge ${overall === 'HEALTHY' ? 'badge-ok' : overall === 'DOWN' ? 'badge-danger' : 'badge-warn'}`}>
                {overall === 'HEALTHY' ? <CheckCircle2 size={12} aria-hidden="true" /> : <AlertTriangle size={12} aria-hidden="true" />}
                正常在线 {statusSnapshot?.upCount ?? 0} / {statusSnapshot?.totalCount ?? selectedProject.topology.length} 个服务
              </span>
              <span className="badge badge-info">
                {selectedProject.sourceMode === 'REMOTE_GIT' ? (
                  <>
                    <GitBranch size={11} aria-hidden="true" /> 关联远端代码库
                  </>
                ) : selectedProject.sourceMode === 'LOCAL_PATH' ? (
                  <>
                    <FolderSearch size={11} aria-hidden="true" /> 本机项目
                  </>
                ) : (
                  <>
                    <Globe size={11} aria-hidden="true" /> 服务器远端监控
                  </>
                )}
              </span>
              <span className="ticket-sub">
                监控日志：{selectedProject.logSources.length} 个 · 定时自动巡检：
                {selectedProject.patrolEnabled ? `已开启（每 ${selectedProject.patrolIntervalSec} 秒）` : '未开启'}
              </span>
              {mode === 'demo' && <span className="badge badge-neutral">演示模式（切到直连后端即可真实检查）</span>}
            </div>

            <button
              type="button"
              className="btn btn-cyan btn-sm"
              disabled={busy}
              onClick={() => onDiagnoseProject(selectedProject.id)}
            >
              <Stethoscope size={13} aria-hidden="true" /> {busy ? '体检排查中...' : '一键体检找故障 (深度 RCA)'}
            </button>
          </div>
        )}

        {selectedProject && (
          <details className="disclosure">
            <summary style={{ fontSize: 12 }}>
              进阶用法：让外部服务器出故障时自动通知本平台（告警 Webhook · <code className="mono">projectKey: &quot;{selectedProject.projectKey}&quot;</code>）
            </summary>
            <div className="disclosure-body">
              <div className="ticket-sub" style={{ marginBottom: 6 }}>
                往 <code className="mono">POST /api/alerts/ingest</code> 发送下面这段 JSON，平台就会自动给该项目建单并排查原因：
              </div>
              <pre className="code-block" style={{ fontSize: 11.5 }}>{JSON.stringify(
                {
                  serviceName: selectedProject.displayName,
                  alertFingerprint: `webhook:${selectedProject.projectKey}:health-down`,
                  projectKey: selectedProject.projectKey,
                  severity: 'P1',
                  payload: { summary: `${selectedProject.displayName} 服务器接口告警` },
                },
                null,
                2,
              )}</pre>
            </div>
          </details>
        )}
      </section>

      {/* 依赖拓扑根因归约高亮区 */}
      {statusSnapshot && (rootCauses.length > 0 || cascadingNodes.length > 0) && (
        <section className="card" style={{ padding: 16, borderColor: 'rgba(244, 63, 94, 0.45)', display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
            <ShieldAlert size={16} color="#f43f5e" aria-hidden="true" />
            <strong style={{ fontSize: 14 }}>已帮你理清因果关系（依赖拓扑根因归约）：先修左边「真正源头」，右边「被连累的服务」就会跟着恢复</strong>
          </div>

          <div className="grid-2">
            <div className="stat-tile" style={{ borderColor: 'rgba(244, 63, 94, 0.45)', gap: 6 }}>
              <span className="stat-label" style={{ color: '#fda4af', fontWeight: 600 }}>
                真正源头 (一级根因 · {rootCauses.length} 个 · 必须先修它们)
              </span>
              <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
                {rootCauses.map((n) => (
                  <span key={n.id} className="badge badge-danger">
                    {n.name}
                  </span>
                ))}
              </div>
            </div>

            <div className="stat-tile" style={{ borderColor: 'rgba(245, 158, 11, 0.4)', gap: 6 }}>
              <span className="stat-label" style={{ color: '#fcd34d', fontWeight: 600 }}>
                被连累的服务 (连带受影响 · {cascadingNodes.length} 个 · 源头挂了才连不上)
              </span>
              <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
                {cascadingNodes.length === 0 ? (
                  <span className="ticket-sub">目前没有被连累的其他服务</span>
                ) : (
                  cascadingNodes.map((n) => (
                    <span key={n.id} className="badge badge-warn">
                      {n.name}
                    </span>
                  ))
                )}
              </div>
            </div>
          </div>
        </section>
      )}

      {/* 最新一次通用项目深度锁定工单快捷入口 */}
      {selectedProject && latestDiagnosis && latestDiagnosis.projectKey === selectedProject.projectKey && (
        <section className="card" style={{ padding: 16, borderColor: 'rgba(34, 211, 238, 0.42)', display: 'flex', flexDirection: 'column', gap: 10 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 10 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap' }}>
              <Radar size={15} color="#22d3ee" aria-hidden="true" />
              <strong style={{ fontSize: 13.5 }}>最新体检单：{latestDiagnosis.ticketNo}</strong>
              <span className="badge badge-info">{latestDiagnosis.status}</span>
              {latestDiagnosis.deduplicated && (
                <span className="badge badge-warn">已合并到同一条记录（共 {latestDiagnosis.alertCount} 次）</span>
              )}
            </div>
            <button type="button" className="btn btn-cyan btn-sm" onClick={() => onOpenTicket(latestDiagnosis.ticketId)}>
              去智能排障台看详细诊断卡 <ArrowRight size={13} aria-hidden="true" />
            </button>
          </div>
          {latestDiagnosis.rcaSummary && (
            <div className="timeline-body" style={{ background: 'rgba(9, 13, 20, 0.55)', padding: 11, borderRadius: 10 }}>
              {latestDiagnosis.rcaSummary}
            </div>
          )}
        </section>
      )}

      {/* 拓扑组件实时健康卡片网格 */}
      <section aria-label="项目拓扑组件健康状态">
        {!selectedProject ? (
          <div className="card" style={{ padding: 28, textAlign: 'center', color: '#94a3b8' }}>
            暂无已接入项目，请点击右上角「接入新项目」一键自动发现或手工录入。
          </div>
        ) : !statusSnapshot ? (
          <div className="card" style={{ padding: 24, textAlign: 'center', color: '#94a3b8' }}>
            正在并发探测「{selectedProject.displayName}」的拓扑节点...
          </div>
        ) : (
          <div className="grid-3">
            {statusSnapshot.components.map((comp) => {
              const isRootCause = !comp.up && comp.role === 'ROOT_CAUSE_CANDIDATE';
              const isCascading = !comp.up && comp.role === 'CASCADING_IMPACT';
              const cardClass = isRootCause ? 'card-root-cause' : isCascading ? 'card-cascading' : '';
              return (
                <article
                  key={comp.id}
                  className={`card ${cardClass}`}
                  style={{ padding: 15, display: 'flex', flexDirection: 'column', gap: 8 }}
                >
                  <div className="timeline-head">
                    <span className="timeline-label" style={{ fontSize: 13 }}>
                      <Server
                        size={14}
                        color={comp.up ? '#10b981' : isRootCause ? '#f43f5e' : '#f59e0b'}
                        aria-hidden="true"
                      />
                      <span>{comp.name}</span>
                    </span>
                    {comp.up ? (
                      <span className="badge badge-ok">正常在线</span>
                    ) : isRootCause ? (
                      <span className="badge badge-danger">真正源头 (一级根因)</span>
                    ) : (
                      <span className="badge badge-warn">被连累 (连带受损)</span>
                    )}
                  </div>

                  <div style={{ fontSize: 12.5, color: comp.up ? '#6ee7b7' : isRootCause ? '#fda4af' : '#fcd34d' }}>
                    {comp.detail}
                  </div>

                  <div className="ticket-sub mono" style={{ fontSize: 11.5 }}>
                    [{comp.domain} · {comp.protocol}] {comp.endpoint}
                  </div>

                  {comp.containerName && (
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                      <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                        <span className="ticket-sub mono" style={{ fontSize: 11.5, display: 'inline-flex', alignItems: 'center', gap: 4 }}>
                          <Box size={11} aria-hidden="true" /> 容器：{comp.containerName}
                        </span>
                        {(() => {
                          const cInfo = containerMap.get(comp.containerName);
                          if (!cInfo) return null;
                          const cls = cInfo.running
                            ? 'badge-ok'
                            : cInfo.oomKilled || cInfo.exitCode === 137 || (cInfo.found && cInfo.exitCode !== 0)
                              ? 'badge-danger'
                              : 'badge-warn';
                          return (
                            <span className={`badge ${cls}`} style={{ fontSize: 10.5, padding: '1px 6px' }} title={cInfo.diagnosisTag}>
                              {formatContainerTag(cInfo.diagnosisTag)}
                            </span>
                          );
                        })()}
                      </div>
                      {(() => {
                        const cInfo = containerMap.get(comp.containerName);
                        if (!cInfo || cInfo.tailLogs.length === 0) return null;
                        return (
                          <details className="disclosure" style={{ marginTop: 2 }}>
                            <summary style={{ fontSize: 11 }}>容器退出前日志（{cInfo.tailLogs.length} 行）</summary>
                            <div className="disclosure-body">
                              <pre className="code-block" style={{ fontSize: 11, maxHeight: 140 }}>
                                {cInfo.tailLogs.join('\n')}
                              </pre>
                            </div>
                          </details>
                        );
                      })()}
                    </div>
                  )}

                  {comp.dependsOn.length > 0 && (
                    <div className="ticket-sub" style={{ fontSize: 11.5 }}>
                      依赖节点：<code className="mono">{comp.dependsOn.join(', ')}</code>
                    </div>
                  )}

                  {isCascading && comp.blockedBy.length > 0 && (
                    <div
                      style={{
                        fontSize: 11.5,
                        color: '#fde68a',
                        background: 'rgba(245, 158, 11, 0.12)',
                        padding: '5px 8px',
                        borderRadius: 6,
                      }}
                    >
                      受上游离线依赖阻塞：{comp.blockedBy.join('、')}
                    </div>
                  )}

                  {isRootCause && comp.dockerHint && (
                    <div className="ticket-sub" style={{ fontSize: 11.5, color: '#e2e8f0' }}>
                      优先恢复：<code className="mono">{comp.dockerHint}</code>
                    </div>
                  )}
                </article>
              );
            })}
          </div>
        )}
      </section>

      {/* 多语言根异常深度提取 & 脱敏源码上下文预览 */}
      {deepStatus && (
        <section className="card" style={{ padding: 16, display: 'flex', flexDirection: 'column', gap: 12 }}>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <Bug size={15} color="#f43f5e" aria-hidden="true" />
              <strong style={{ fontSize: 14 }}>
                日志里的真实报错（4 语言堆栈去噪 · 已揪出 {deepStatus.rootExceptions.length} 条根异常）
              </strong>
            </div>
            <span className="ticket-sub">支持 Java / Python / Node / Go · 已自动过滤构建/框架杂音并完成密钥脱敏</span>
          </div>

          {deepStatus.rootExceptions.length === 0 ? (
            <div className="ticket-sub">目前日志里没有发现报错记录。</div>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
              {deepStatus.rootExceptions.map((ex, idx) => {
                const key = `${ex.sourceName}-${ex.exceptionType}-${idx}`;
                return (
                  <article
                    key={key}
                    style={{
                      border: '1px solid var(--border-default)',
                      borderLeft: '3px solid #f43f5e',
                      borderRadius: 10,
                      padding: 12,
                      background: 'rgba(9, 13, 20, 0.55)',
                      display: 'flex',
                      flexDirection: 'column',
                      gap: 7,
                    }}
                  >
                    <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: 8 }}>
                      <div style={{ display: 'flex', alignItems: 'center', gap: 7, flexWrap: 'wrap' }}>
                        <span className="badge badge-info">{ex.language}</span>
                        <span className="badge badge-neutral">{ex.sourceName} ({ex.sourceType})</span>
                        <strong className="mono" style={{ fontSize: 12.5, color: '#fda4af' }}>
                          {ex.exceptionType}
                        </strong>
                      </div>
                      {ex.sourceFile && (
                        <button
                          type="button"
                          className="btn btn-cyan btn-sm"
                          disabled={snippetLoadingKey === key}
                          onClick={() => handleLoadSnippet(key, ex.sourceFile!, ex.lineNumber)}
                        >
                          <Code2 size={12} aria-hidden="true" />
                          {snippetLoadingKey === key ? '读取中...' : '看报错的那段代码 (脱敏 ±25 行)'}
                        </button>
                      )}
                    </div>

                    {ex.rootMessage && (
                      <div style={{ fontSize: 12.5, color: '#e2e8f0' }}>{ex.rootMessage}</div>
                    )}

                    {ex.sourceFile && (
                      <div className="ticket-sub mono" style={{ fontSize: 11.5, color: '#67e8f9' }}>
                        业务定位：{ex.sourceFile}
                        {ex.lineNumber ? `:${ex.lineNumber}` : ''}
                        {ex.businessClassOrFunc ? ` （${ex.businessClassOrFunc}）` : ''}
                      </div>
                    )}

                    {ex.keyFrames.length > 0 && (
                      <details className="disclosure">
                        <summary style={{ fontSize: 11.5 }}>展开关键业务堆栈帧（{ex.keyFrames.length} 帧）</summary>
                        <div className="disclosure-body">
                          <pre className="code-block" style={{ fontSize: 11 }}>
                            {ex.keyFrames.join('\n')}
                          </pre>
                        </div>
                      </details>
                    )}
                  </article>
                );
              })}
            </div>
          )}

          {snippetError && (
            <div style={{ fontSize: 12.5, color: '#fda4af' }}>读取源码失败：{snippetError}</div>
          )}

          {activeSnippet && (
            <div style={{ border: '1px solid rgba(34, 211, 238, 0.45)', borderRadius: 10, padding: 12, background: 'var(--bg-code)' }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8, flexWrap: 'wrap', gap: 8 }}>
                <span className="mono" style={{ fontSize: 12, color: '#22d3ee' }}>
                  只读源码窗口：{activeSnippet.relativePath}（L{activeSnippet.startLine}–L{activeSnippet.endLine} / 共 {activeSnippet.totalLines} 行）
                </span>
                <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
                  {activeSnippet.redacted && <span className="badge badge-warn">已自动脱敏密钥</span>}
                  <button type="button" className="btn btn-sm" onClick={() => setActiveSnippet(null)}>
                    收起
                  </button>
                </div>
              </div>
              <pre className="code-block" style={{ maxHeight: 320 }}>{activeSnippet.content}</pre>
            </div>
          )}

          {deepStatus.recentCommits.length > 0 && (
            <details className="disclosure">
              <summary>
                <GitCommitHorizontal size={13} aria-hidden="true" />
                近期 Git 提交变更（{deepStatus.recentCommits.length} 条 · 排查最近回归）
              </summary>
              <div className="disclosure-body" style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
                {deepStatus.recentCommits.map((c) => (
                  <div key={c.commitHash} className="code-block" style={{ padding: '7px 10px' }}>
                    <span style={{ color: '#22d3ee' }}>{c.commitHash}</span> · {c.date} · {c.author} — {c.subject}
                    {c.changedFiles.length > 0 ? `\n  变更文件: ${c.changedFiles.join(', ')}` : ''}
                  </div>
                ))}
              </div>
            </details>
          )}
        </section>
      )}

      {/* 原生 <dialog> 新建/编辑项目档案弹窗 */}
      <dialog
        ref={dialogRef}
        className="ops-dialog"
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
        <form className="dialog-shell" onSubmit={handleSubmit}>
          <div className="dialog-header">
            <h2 id={titleId} style={{ margin: 0, fontSize: 15.5 }}>
              {editingId ? '修改项目监控配置' : '接入新项目（本机项目 & 云服务器项目都支持）'}
            </h2>
            <button type="button" className="btn btn-sm" onClick={closeModal} aria-label="关闭弹窗">
              <X size={14} aria-hidden="true" />
            </button>
          </div>

          <div className="dialog-body scroller">
            {formError && (
              <div
                role="alert"
                style={{
                  padding: '9px 12px',
                  borderRadius: 8,
                  background: 'rgba(244, 63, 94, 0.14)',
                  border: '1px solid rgba(244, 63, 94, 0.45)',
                  color: '#fecdd3',
                  fontSize: 12.5,
                }}
              >
                {formError}
              </div>
            )}

            {/* 顶部二选一：本机项目 vs 云服务器项目 */}
            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 10 }}>
              <button
                type="button"
                className={`card ${deployEnv === 'local' ? 'project-pill active' : ''}`}
                style={{
                  padding: '11px 14px',
                  borderRadius: 10,
                  textAlign: 'left',
                  cursor: 'pointer',
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 3,
                  border: deployEnv === 'local' ? '1px solid rgba(34, 211, 238, 0.6)' : '1px solid var(--border-default)',
                  background: deployEnv === 'local' ? 'rgba(34, 211, 238, 0.12)' : 'var(--bg-surface-2)',
                }}
                onClick={() => handleSwitchDeployEnv('local')}
              >
                <span style={{ fontSize: 13.5, fontWeight: 700, color: deployEnv === 'local' ? '#67e8f9' : '#e2e8f0', display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                  <FolderSearch size={14} aria-hidden="true" /> 1. 本机电脑上的项目
                </span>
                <span style={{ fontSize: 11.5, color: '#94a3b8' }}>
                  贴入电脑文件夹路径，自动帮你填好所有服务和日志
                </span>
              </button>

              <button
                type="button"
                className={`card ${deployEnv === 'remote' ? 'project-pill active' : ''}`}
                style={{
                  padding: '11px 14px',
                  borderRadius: 10,
                  textAlign: 'left',
                  cursor: 'pointer',
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 3,
                  border: deployEnv === 'remote' ? '1px solid rgba(34, 211, 238, 0.6)' : '1px solid var(--border-default)',
                  background: deployEnv === 'remote' ? 'rgba(34, 211, 238, 0.12)' : 'var(--bg-surface-2)',
                }}
                onClick={() => handleSwitchDeployEnv('remote')}
              >
                <span style={{ fontSize: 13.5, fontWeight: 700, color: deployEnv === 'remote' ? '#67e8f9' : '#e2e8f0', display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                  <Globe size={14} aria-hidden="true" /> 2. 云服务器 / 远端项目
                </span>
                <span style={{ fontSize: 11.5, color: '#94a3b8' }}>
                  直接填服务器网址或 IP:端口，还可选挂 Git 仓库看报错代码
                </span>
              </button>
            </div>

            {deployEnv === 'local' ? (
              <div className="card" style={{ padding: 13, background: 'rgba(34, 211, 238, 0.05)', borderColor: 'rgba(34, 211, 238, 0.28)' }}>
                <div style={{ fontSize: 12.5, fontWeight: 600, marginBottom: 8, color: '#67e8f9' }}>
                  省事一步：贴入项目在本机电脑里的文件夹路径，自动扫描填充
                </div>
                <div style={{ display: 'flex', gap: 8 }}>
                  <input
                    type="text"
                    className="field-input mono"
                    placeholder="例如：C:\workspace\12306-main"
                    value={discoverPath}
                    onChange={(e) => setDiscoverPath(e.target.value)}
                  />
                  <button
                    type="button"
                    className="btn btn-cyan btn-sm"
                    disabled={discovering}
                    onClick={handleRunDiscover}
                    style={{ flexShrink: 0 }}
                  >
                    <FolderSearch size={13} aria-hidden="true" /> {discovering ? '扫描中...' : '自动扫描填充'}
                  </button>
                </div>
                {discoveredFiles.length > 0 && (
                  <div className="ticket-sub" style={{ marginTop: 8 }}>
                    已自动找到这些配置文件：<code className="mono">{discoveredFiles.slice(0, 6).join(', ')}</code>
                  </div>
                )}
              </div>
            ) : (
              <div className="card" style={{ padding: 13, background: 'rgba(16, 185, 129, 0.06)', borderColor: 'rgba(16, 185, 129, 0.3)' }}>
                <div style={{ fontSize: 12.5, fontWeight: 600, marginBottom: 4, color: '#6ee7b7' }}>
                  接入云服务器项目只需 3 步：
                </div>
                <div style={{ fontSize: 12, color: '#cbd5e1', lineHeight: 1.6 }}>
                  ① 下面填个项目名称和代号；② 在「服务列表」填入你的服务器网址（如 <code className="mono">https://你的域名/health</code>）或端口（如 <code className="mono">1.2.3.4:3306</code>）；③ 想看报错代码就选「关联 Git 代码库」，想拉日志或一键恢复就展开底部「高级配置」。
                </div>
              </div>
            )}

            {/* Step 2: 项目基础与源码模式 */}
            <div className="grid-2">
              <div className="field-group">
                <label className="field-label" htmlFor="proj-key">项目英文代号 (projectKey) *</label>
                <input
                  id="proj-key"
                  className="field-input mono"
                  required
                  placeholder="英文/数字/短横线，如 my-blog-server"
                  value={form.projectKey}
                  onChange={(e) => setForm((p) => ({ ...p, projectKey: e.target.value }))}
                />
              </div>

              <div className="field-group">
                <label className="field-label" htmlFor="proj-name">项目中文名称 *</label>
                <input
                  id="proj-name"
                  className="field-input"
                  required
                  placeholder="方便自己认的名字，如 我的云端博客"
                  value={form.displayName}
                  onChange={(e) => setForm((p) => ({ ...p, displayName: e.target.value }))}
                />
              </div>

              <div className="field-group">
                <label className="field-label" htmlFor="proj-type">项目开发语言 (技术栈)</label>
                <select
                  id="proj-type"
                  className="field-select"
                  value={form.projectType}
                  onChange={(e) => setForm((p) => ({ ...p, projectType: e.target.value }))}
                >
                  <option value="JAVA_SPRING">Java (Spring Boot)</option>
                  <option value="PYTHON">Python</option>
                  <option value="NODE">Node.js / 前端服务</option>
                  <option value="GO">Go</option>
                  <option value="DOCKER_COMPOSE">Docker 多服务组合</option>
                  <option value="GENERIC">其他 / 不确定</option>
                </select>
              </div>

              <div className="field-group">
                <label className="field-label" htmlFor="proj-source-mode">要不要关联代码 (源码定位方式)</label>
                <select
                  id="proj-source-mode"
                  className="field-select"
                  value={form.sourceMode}
                  onChange={(e) => setForm((p) => ({ ...p, sourceMode: e.target.value }))}
                >
                  <option value="NONE">不关联代码 (NONE · 纯远端黑盒探测)</option>
                  <option value="REMOTE_GIT">关联远端 Git 仓库 (REMOTE_GIT · 只读浅克隆沙箱)</option>
                  <option value="LOCAL_PATH">关联本机文件夹 (LOCAL_PATH · 本地白名单目录)</option>
                </select>
              </div>

              {form.sourceMode === 'LOCAL_PATH' && (
                <div className="field-group">
                  <label className="field-label" htmlFor="proj-repo-root">本机代码文件夹路径 (repoRoot)</label>
                  <input
                    id="proj-repo-root"
                    className="field-input mono"
                    value={form.repoRoot ?? ''}
                    onChange={(e) => setForm((p) => ({ ...p, repoRoot: e.target.value }))}
                  />
                </div>
              )}

              {form.sourceMode === 'REMOTE_GIT' && (
                <>
                  <div className="field-group">
                    <label className="field-label" htmlFor="proj-git-url">Git 仓库网址 (HTTPS)</label>
                    <input
                      id="proj-git-url"
                      className="field-input mono"
                      placeholder="https://github.com/你的用户名/仓库名.git"
                      value={form.gitRepoUrl ?? ''}
                      onChange={(e) => setForm((p) => ({ ...p, gitRepoUrl: e.target.value }))}
                    />
                  </div>
                  <div className="field-group">
                    <label className="field-label" htmlFor="proj-git-branch">代码分支 (gitBranch)</label>
                    <input
                      id="proj-git-branch"
                      className="field-input mono"
                      value={form.gitBranch ?? 'main'}
                      onChange={(e) => setForm((p) => ({ ...p, gitBranch: e.target.value }))}
                    />
                  </div>
                </>
              )}

              <div className="field-group">
                <label className="field-label" htmlFor="proj-base-pkg">你的代码包名或目录前缀 (basePackage · 选填，过滤框架堆栈)</label>
                <input
                  id="proj-base-pkg"
                  className="field-input mono"
                  placeholder="不确定可以留空，如 com.mycompany.shop"
                  value={form.basePackage ?? ''}
                  onChange={(e) => setForm((p) => ({ ...p, basePackage: e.target.value }))}
                />
              </div>
            </div>

            {/* 定时巡检开关 */}
            <div style={{ display: 'flex', alignItems: 'center', gap: 16, flexWrap: 'wrap', padding: '10px 12px', borderRadius: 8, background: 'var(--bg-code)', border: '1px solid var(--border-subtle)' }}>
              <label style={{ display: 'inline-flex', alignItems: 'center', gap: 8, fontSize: 13, cursor: 'pointer' }}>
                <input
                  type="checkbox"
                  checked={form.patrolEnabled}
                  onChange={(e) => setForm((p) => ({ ...p, patrolEnabled: e.target.checked }))}
                />
                开启后台自动巡检（异常自动建单 · 活跃指纹去重防刷屏）
              </label>
              <label style={{ display: 'inline-flex', alignItems: 'center', gap: 6, fontSize: 12.5, color: '#94a3b8' }}>
                每隔多少秒查一次：
                <input
                  type="number"
                  min={15}
                  max={3600}
                  className="field-input mono"
                  style={{ width: 88, padding: '4px 8px' }}
                  value={form.patrolIntervalSec}
                  onChange={(e) => setForm((p) => ({ ...p, patrolIntervalSec: Number(e.target.value) || 60 }))}
                />
              </label>
            </div>

            {/* 服务列表编辑器（带清晰中文列标题） */}
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                <span className="field-label">这个项目包含哪些服务（填网址或 服务器IP:端口，共 {form.topology.length} 个）</span>
                <button type="button" className="btn btn-sm" onClick={addTopologyNode}>
                  <Plus size={12} aria-hidden="true" /> 添加一个服务
                </button>
              </div>
              {form.topology.length > 0 && (
                <div
                  className="ticket-sub"
                  style={{
                    display: 'grid',
                    gridTemplateColumns: '1fr 1.2fr 84px 80px 1.7fr 1fr 1.2fr 34px',
                    gap: 6,
                    padding: '0 2px',
                  }}
                >
                  <span>服务编号</span>
                  <span>中文名称</span>
                  <span>类型</span>
                  <span>检查方式</span>
                  <span>网址 或 IP:端口</span>
                  <span>本机容器(选填)</span>
                  <span>依赖谁 (dependsOn)</span>
                  <span />
                </div>
              )}
              {form.topology.map((node, idx) => (
                <div
                  key={`${node.id}-${idx}`}
                  style={{
                    display: 'grid',
                    gridTemplateColumns: '1fr 1.2fr 84px 80px 1.7fr 1fr 1.2fr 34px',
                    gap: 6,
                    alignItems: 'center',
                  }}
                >
                  <input
                    className="field-input mono"
                    placeholder="如 web"
                    value={node.id}
                    onChange={(e) => updateTopologyNode(idx, { id: e.target.value })}
                  />
                  <input
                    className="field-input"
                    placeholder="如 主网站"
                    value={node.name}
                    onChange={(e) => updateTopologyNode(idx, { name: e.target.value })}
                  />
                  <select
                    className="field-select"
                    value={node.domain}
                    onChange={(e) => updateTopologyNode(idx, { domain: e.target.value })}
                  >
                    <option value="APP">网站/接口</option>
                    <option value="DB">数据库</option>
                    <option value="REDIS">缓存</option>
                    <option value="MQ">消息队列</option>
                  </select>
                  <select
                    className="field-select"
                    value={node.protocol}
                    onChange={(e) => updateTopologyNode(idx, { protocol: e.target.value })}
                  >
                    <option value="HTTP">网址</option>
                    <option value="TCP">端口</option>
                  </select>
                  <input
                    className="field-input mono"
                    placeholder="https://... 或 IP:端口"
                    value={node.endpoint}
                    onChange={(e) => updateTopologyNode(idx, { endpoint: e.target.value })}
                  />
                  <input
                    className="field-input mono"
                    placeholder="选填"
                    value={node.containerName ?? ''}
                    onChange={(e) => updateTopologyNode(idx, { containerName: e.target.value || null })}
                  />
                  <input
                    className="field-input mono"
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
                  <button
                    type="button"
                    className="btn btn-sm"
                    onClick={() => removeTopologyNode(idx)}
                    aria-label="删除服务"
                  >
                    <Trash2 size={12} aria-hidden="true" />
                  </button>
                </div>
              ))}
            </div>

            {/* 渐进披露：多源日志 & 远端自愈接口 */}
            <details className="disclosure">
              <summary>
                高级配置（选填）：配置报错日志来源（{form.logSources.length}）与服务器一键恢复接口（白名单 HITL Webhook · {form.remediationWebhooks.length}）
              </summary>
              <div className="disclosure-body" style={{ display: 'flex', flexDirection: 'column', gap: 14 }}>
                <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                    <span className="field-label">日志来源（本机文件 / Docker 容器 / 服务器日志网址）</span>
                    <button type="button" className="btn btn-sm" onClick={addLogSource}>
                      <Plus size={12} aria-hidden="true" /> 添加日志来源
                    </button>
                  </div>
                  {form.logSources.map((src, idx) => (
                    <div
                      key={`${src.id}-${idx}`}
                      style={{ display: 'grid', gridTemplateColumns: '1fr 150px 2fr 1fr auto', gap: 6 }}
                    >
                      <input
                        className="field-input"
                        placeholder="日志名称"
                        value={src.name}
                        onChange={(e) => updateLogSource(idx, { name: e.target.value })}
                      />
                      <select
                        className="field-select"
                        value={src.type}
                        onChange={(e) => updateLogSource(idx, { type: e.target.value as LogSourceConfig['type'] })}
                      >
                        <option value="LOCAL_FILE">本机日志文件</option>
                        <option value="DOCKER_CONTAINER">本机容器日志</option>
                        <option value="REMOTE_HTTP_TAIL">服务器日志网址</option>
                      </select>
                      <input
                        className="field-input mono"
                        placeholder="文件名 / 容器名 / https://服务器日志网址"
                        value={src.pathOrTarget}
                        onChange={(e) => updateLogSource(idx, { pathOrTarget: e.target.value })}
                      />
                      <input
                        className="field-input mono"
                        placeholder="密码环境变量名(选填)"
                        value={src.authHeaderEnv ?? ''}
                        onChange={(e) => updateLogSource(idx, { authHeaderEnv: e.target.value || null })}
                      />
                      <button type="button" className="btn btn-sm" onClick={() => removeLogSource(idx)} aria-label="删除日志源">
                        <Trash2 size={12} aria-hidden="true" />
                      </button>
                    </div>
                  ))}
                </div>

                <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
                    <span className="field-label">服务器一键恢复接口（只有你点同意后才会调用）</span>
                    <button type="button" className="btn btn-sm" onClick={addWebhook}>
                      <Plus size={12} aria-hidden="true" /> 添加恢复接口
                    </button>
                  </div>
                  {form.remediationWebhooks.map((wh, idx) => (
                    <div
                      key={`${wh.id}-${idx}`}
                      style={{ display: 'grid', gridTemplateColumns: '1fr 1fr 2fr 90px auto', gap: 6 }}
                    >
                      <input
                        className="field-input"
                        placeholder="恢复动作名称"
                        value={wh.name}
                        onChange={(e) => updateWebhook(idx, { name: e.target.value })}
                      />
                      <input
                        className="field-input mono"
                        placeholder="对应服务编号"
                        value={wh.targetNodeId}
                        onChange={(e) => updateWebhook(idx, { targetNodeId: e.target.value })}
                      />
                      <input
                        className="field-input mono"
                        placeholder="https://你的服务器/recover"
                        value={wh.url}
                        onChange={(e) => updateWebhook(idx, { url: e.target.value })}
                      />
                      <select
                        className="field-select"
                        value={wh.method}
                        onChange={(e) => updateWebhook(idx, { method: e.target.value })}
                      >
                        <option value="POST">POST</option>
                        <option value="PUT">PUT</option>
                      </select>
                      <button type="button" className="btn btn-sm" onClick={() => removeWebhook(idx)} aria-label="删除 Webhook">
                        <Trash2 size={12} aria-hidden="true" />
                      </button>
                    </div>
                  ))}
                </div>
              </div>
            </details>
          </div>

          <div className="dialog-footer">
            <button type="button" className="btn" onClick={closeModal}>
              取消
            </button>
            <button type="submit" className="btn btn-cyan" disabled={saving}>
              {saving ? '保存中...' : editingId ? '保存修改' : '保存并接入项目'}
            </button>
          </div>
        </form>
      </dialog>
    </div>
  );
}
