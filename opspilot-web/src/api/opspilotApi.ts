import type {
  ActionItemStatus,
  ActionItemView,
  ApiAuditRecord,
  ApiKeyView,
  BackfillResult,
  CacheStats,
  CircuitBreakerSnapshot,
  CreatedApiKeyView,
  DiscoverDraftResponse,
  EvidenceBundle,
  FaultDomain,
  FromPostmortemActionItemsResult,
  GovernanceStatus,
  HitlDecisionResult,
  LocalDiscoveryResponse,
  NotifyChannelTypeInfo,
  NotifyChannelUpsertRequest,
  NotifyChannelView,
  NotifyDeliveryRecord,
  NotifyDeliveryResult,
  OpsTicket,
  OpsTicketAction,
  OpsTicketEvent,
  PostmortemReport,
  ProjectDeepStatus,
  ProjectDiagnoseResult,
  ProjectProfile,
  ProjectStatusSnapshot,
  ProjectUpsertRequest,
  Severity,
  SimilarTicketView,
  SimFaultDomain,
  SimulatorStatus,
  SourceSnippetEvidence,
  TicketDataScope,
  TicketGroupingView,
  UniversalSignalRecord,
  UrlProbeResponse,
} from '../types/opspilot';

interface ApiResult<T> {
  code: number;
  message: string;
  data: T;
  traceId: string | null;
  timestamp: number;
}

export type UserRole = 'VIEWER' | 'ONCALL_SRE' | 'ADMIN';

export interface AuthUser {
  username: string;
  role: UserRole;
}

export interface LoginResult {
  token: string;
  tokenType: string;
  expiresIn: number;
  username: string;
  role: UserRole;
}

const API_BASE_STORAGE_KEY = 'opspilot_api_base_url';

/**
 * 端口口径（全仓统一，勿再混用）：
 * - 18088：演示栈 Web 入口（docker-compose.demo.yml，Nginx 反代 /api 与 /actuator），桌面端默认直连它；
 * - 80：标准栈 Web 入口（docker-compose.yml 的 OPSPILOT_WEB_PORT 默认值，Windows 上常被系统占用）；
 * - 8080：后端进程端口，仅 `mvn spring-boot:run` 本机直跑时监听；Docker 部署时后端容器不映射宿主机端口，
 *   桌面端填 8080 必然连不上（1.3.0 前默认指 8080，导致点「直连后端」无反应、一直停在演示模式）。
 */
export const DESKTOP_BACKEND_CANDIDATES = [
  'http://127.0.0.1:18088',
  'http://127.0.0.1:8080',
  'http://127.0.0.1:80',
] as const;

export function isTauriRuntime(): boolean {
  if (typeof window === 'undefined') return false;
  const w = window as unknown as Record<string, unknown>;
  return '__TAURI_INTERNALS__' in w || '__TAURI__' in w;
}

/** 用户在设置里手动保存的地址（未保存返回空串）；与自动探测到的地址区分，避免把临时地址写死。 */
export function getSavedApiBaseUrl(): string {
  try {
    return (window.localStorage.getItem(API_BASE_STORAGE_KEY) ?? '').trim().replace(/\/+$/, '');
  } catch {
    return '';
  }
}

// 未手动配置时自动探测命中的地址（仅内存，不落盘；下次启动重新探测，换部署形态不用改设置）
let adoptedApiBaseUrl = '';

export function setAdoptedApiBaseUrl(baseUrl: string): void {
  adoptedApiBaseUrl = baseUrl.trim().replace(/\/+$/, '');
}

export function getApiBaseUrl(): string {
  const saved = getSavedApiBaseUrl();
  if (saved) return saved;
  if (adoptedApiBaseUrl) return adoptedApiBaseUrl;
  return isTauriRuntime() ? DESKTOP_BACKEND_CANDIDATES[0] : '';
}

export function setApiBaseUrl(baseUrl: string): void {
  try {
    const normalized = baseUrl.trim().replace(/\/+$/, '');
    if (!normalized) {
      window.localStorage.removeItem(API_BASE_STORAGE_KEY);
    } else {
      window.localStorage.setItem(API_BASE_STORAGE_KEY, normalized);
    }
  } catch {
    // ignore
  }
}

export function buildApiUrl(path: string): string {
  const base = getApiBaseUrl();
  if (!base) return path;
  return `${base}${path.startsWith('/') ? path : `/${path}`}`;
}

const TOKEN_STORAGE_KEY = 'opspilot_jwt_token';
const USER_STORAGE_KEY = 'opspilot_auth_user';

let unauthorizedHandler: (() => void) | null = null;

export function setUnauthorizedHandler(handler: (() => void) | null): void {
  unauthorizedHandler = handler;
}

export function getAuthToken(): string | null {
  try {
    return window.localStorage.getItem(TOKEN_STORAGE_KEY);
  } catch {
    return null;
  }
}

export function setAuthToken(token: string): void {
  try {
    window.localStorage.setItem(TOKEN_STORAGE_KEY, token);
  } catch {
    // 忽略无痕模式或存储配额异常
  }
}

export function clearAuthToken(): void {
  try {
    window.localStorage.removeItem(TOKEN_STORAGE_KEY);
    window.localStorage.removeItem(USER_STORAGE_KEY);
  } catch {
    // ignore
  }
}

export function getStoredAuthUser(): AuthUser | null {
  try {
    const raw = window.localStorage.getItem(USER_STORAGE_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Partial<AuthUser>;
    if (!parsed.username || !parsed.role) return null;
    return { username: parsed.username, role: parsed.role };
  } catch {
    return null;
  }
}

export function setStoredAuthUser(user: AuthUser): void {
  try {
    window.localStorage.setItem(USER_STORAGE_KEY, JSON.stringify(user));
  } catch {
    // ignore
  }
}

/**
 * 保护 19 位雪花 ID（如 ops_ticket_action.id / actionId），防止 JS JSON.parse IEEE-754 精度丢失导致审批 404
 * （后端 Phase 1 已添加 JacksonConfig 全局转字符串，此处保留作为双保险兼容旧版后端）
 */
function parseJsonPreservingSnowflakeIds<T>(rawText: string): T {
  const safeText = rawText.replace(/"(id|actionId)"\s*:\s*(\d{16,})/g, '"$1":"$2"');
  return JSON.parse(safeText) as T;
}

function buildAuthHeaders(extra?: HeadersInit): Record<string, string> {
  const headers: Record<string, string> = { 'Content-Type': 'application/json' };
  const token = getAuthToken();
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }
  if (extra) {
    if (extra instanceof Headers) {
      extra.forEach((v, k) => {
        headers[k] = v;
      });
    } else if (Array.isArray(extra)) {
      for (const [k, v] of extra) {
        headers[k] = v;
      }
    } else {
      Object.assign(headers, extra);
    }
  }
  return headers;
}

async function requestJson<T>(
  url: string,
  init?: RequestInit,
  options?: { skipAuthRedirect?: boolean },
): Promise<T> {
  const resp = await fetch(buildApiUrl(url), {
    ...init,
    headers: buildAuthHeaders(init?.headers),
  });
  const rawText = await resp.text();
  if (resp.status === 401 && !options?.skipAuthRedirect) {
    clearAuthToken();
    unauthorizedHandler?.();
  }
  if (!resp.ok) {
    try {
      const errBody = parseJsonPreservingSnowflakeIds<Partial<ApiResult<unknown>>>(rawText);
      if (errBody.message) {
        throw new Error(errBody.message);
      }
    } catch (inner) {
      if (inner instanceof Error && !inner.message.startsWith('Unexpected')) {
        throw inner;
      }
    }
    if (resp.status === 401) {
      throw new Error('HTTP 401（账号或密码错误，或登录已过期）');
    }
    if (resp.status === 403) {
      throw new Error('HTTP 403（请求被拒绝或无权限，请检查来源地址或账号角色）');
    }
    throw new Error(`HTTP ${resp.status}`);
  }
  const body = parseJsonPreservingSnowflakeIds<ApiResult<T>>(rawText);
  if (body.code !== 0) {
    throw new Error(body.message || `Error ${body.code}`);
  }
  return body.data;
}

export interface BackendHealthResult {
  ok: boolean;
  /** 实际探测的地址（空串表示同源反代） */
  baseUrl: string;
  /** 给人看的失败原因（连不上 / HTTP 状态 / 健康状态非 UP），成功时为 UP 说明 */
  detail: string;
}

/** 探测指定地址的 /actuator/health，并把失败原因说清楚（不再只返回 true/false 让界面装死）。 */
export async function probeBackendHealth(baseUrl: string): Promise<BackendHealthResult> {
  const base = baseUrl.trim().replace(/\/+$/, '');
  const controller = new AbortController();
  const timer = window.setTimeout(() => controller.abort(), 2500);
  try {
    const resp = await fetch(`${base}/actuator/health`, { signal: controller.signal });
    if (!resp.ok) {
      return { ok: false, baseUrl: base, detail: `HTTP ${resp.status}（地址通但健康接口异常）` };
    }
    const data = (await resp.json().catch(() => ({}))) as { status?: string };
    return data.status === 'UP'
      ? { ok: true, baseUrl: base, detail: '健康检查通过（/actuator/health = UP）' }
      : { ok: false, baseUrl: base, detail: `健康状态为 ${data.status ?? '未知'}（后端未就绪）` };
  } catch {
    return { ok: false, baseUrl: base, detail: '连接被拒绝或超时（该端口没有服务在监听）' };
  } finally {
    window.clearTimeout(timer);
  }
}

/**
 * 检查后端是否可达。桌面端未手动配置地址时，依次探测 18088（演示栈）→ 8080（本机直跑）→ 80（标准栈），
 * 命中哪个用哪个（仅内存记忆），避免默认地址与实际部署形态对不上时点「直连后端」毫无反应。
 */
export async function checkBackendHealth(): Promise<boolean> {
  const saved = getSavedApiBaseUrl();
  if (saved || !isTauriRuntime()) {
    return (await probeBackendHealth(saved)).ok;
  }
  if (adoptedApiBaseUrl && (await probeBackendHealth(adoptedApiBaseUrl)).ok) {
    return true;
  }
  adoptedApiBaseUrl = '';
  for (const candidate of DESKTOP_BACKEND_CANDIDATES) {
    if ((await probeBackendHealth(candidate)).ok) {
      adoptedApiBaseUrl = candidate;
      return true;
    }
  }
  return false;
}

export const liveApi = {
  // Phase 1: 无状态 JWT 认证接口（对齐 AuthController）
  login: async (username: string, password: string): Promise<LoginResult> => {
    const res = await requestJson<LoginResult>(
      '/api/auth/login',
      {
        method: 'POST',
        body: JSON.stringify({ username: username.trim(), password }),
      },
      { skipAuthRedirect: true },
    );
    setAuthToken(res.token);
    setStoredAuthUser({ username: res.username, role: res.role });
    return res;
  },
  fetchMe: async (): Promise<AuthUser> => {
    const user = await requestJson<AuthUser>('/api/auth/me', undefined, {
      skipAuthRedirect: true,
    });
    setStoredAuthUser(user);
    return user;
  },
  logout: (): void => {
    clearAuthToken();
  },

  getSimulatorStatus: () => requestJson<SimulatorStatus>('/api/simulator/status'),
  triggerFault: (domain: SimFaultDomain) => {
    const params =
      domain === 'DB'
        ? 'durationSec=30'
        : domain === 'APP'
          ? 'saturatePool=true'
          : domain === 'REDIS'
            ? 'sizeKb=512'
            : 'burstCount=5000';
    return requestJson<Record<string, unknown>>(
      `/api/simulator/fault/${domain}/trigger?${params}`,
      { method: 'POST' },
    );
  },
  recoverFault: (domain: SimFaultDomain | 'ALL') =>
    requestJson<Record<string, unknown>>(`/api/simulator/fault/${domain}/recover`, {
      method: 'POST',
    }),
  listTickets: (scope: TicketDataScope = 'projects', limit = 30) =>
    requestJson<OpsTicket[]>(
      `/api/tickets?scope=${encodeURIComponent(scope)}&limit=${Math.max(1, Math.min(100, limit))}`,
    ),
  getTicket: (ticketNo: string) =>
    requestJson<OpsTicket>(`/api/tickets/${encodeURIComponent(ticketNo)}`),
  getSimilarTickets: (ticketNo: string, limit = 5) =>
    requestJson<SimilarTicketView[]>(
      `/api/tickets/${encodeURIComponent(ticketNo)}/similar?limit=${limit}`,
    ),
  getTicketGrouping: (ticketNo: string) =>
    requestJson<TicketGroupingView>(
      `/api/tickets/${encodeURIComponent(ticketNo)}/grouping`,
    ),
  listActionItems: (ticketNo: string) =>
    requestJson<ActionItemView[]>(
      `/api/tickets/${encodeURIComponent(ticketNo)}/action-items`,
    ),
  createActionItem: (
    ticketNo: string,
    payload: { title: string; owner?: string | null; dueDate?: string | null },
  ) =>
    requestJson<ActionItemView>(
      `/api/tickets/${encodeURIComponent(ticketNo)}/action-items`,
      {
        method: 'POST',
        body: JSON.stringify(payload),
      },
    ),
  generateActionItemsFromPostmortem: (ticketNo: string) =>
    requestJson<FromPostmortemActionItemsResult>(
      `/api/tickets/${encodeURIComponent(ticketNo)}/action-items/from-postmortem`,
      { method: 'POST' },
    ),
  updateActionItem: (
    id: number,
    payload: { status?: ActionItemStatus; owner?: string | null; dueDate?: string | null },
  ) =>
    requestJson<ActionItemView>(
      `/api/action-items/${id}`,
      {
        method: 'PATCH',
        body: JSON.stringify(payload),
      },
    ),
  getTicketEvents: (ticketId: number, afterId = 0) =>
    requestJson<OpsTicketEvent[]>(`/api/tickets/${ticketId}/events?afterId=${afterId}`),
  listTicketActions: (ticketId: number) =>
    requestJson<OpsTicketAction[]>(`/api/tickets/${ticketId}/actions`).then((actions) =>
      actions.map((item) => ({ ...item, id: String(item.id) })),
    ),
  submitHitlDecision: (
    ticketId: number,
    actionId: string | number,
    decision: 'APPROVE' | 'REJECT',
    reason: string,
    _operator?: string,
  ) =>
    requestJson<HitlDecisionResult>(
      `/api/tickets/${ticketId}/actions/${encodeURIComponent(String(actionId))}/decision`,
      {
        method: 'POST',
        // Phase 1 零信任：审批人身份由服务端从已验签 JWT 解析，前端不再发送 X-Operator
        body: JSON.stringify({
          decision,
          reason:
            reason.trim() ||
            (decision === 'APPROVE' ? '值班 SRE 审核通过' : '值班 SRE 驳回高危操作'),
        }),
      },
    ),
  getCacheStats: () => requestJson<CacheStats>('/api/tickets/cache/stats'),
  getGovernanceStatus: () => requestJson<GovernanceStatus>('/api/governance/status'),
  resetCircuitBreaker: () =>
    requestJson<CircuitBreakerSnapshot>('/api/governance/circuit/reset', { method: 'POST' }),
  listProjects: () => requestJson<ProjectProfile[]>('/api/projects'),
  discoverProject: (repoRoot: string) =>
    requestJson<DiscoverDraftResponse>('/api/projects/discover', {
      method: 'POST',
      body: JSON.stringify({ repoRoot }),
    }),
  discoverLocalProjects: () =>
    requestJson<LocalDiscoveryResponse>('/api/projects/discover-local'),
  probeProjectUrl: (url: string) =>
    requestJson<UrlProbeResponse>('/api/projects/probe-url', {
      method: 'POST',
      body: JSON.stringify({ url }),
    }),
  createProject: (payload: ProjectUpsertRequest) =>
    requestJson<ProjectProfile>('/api/projects', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  updateProject: (id: number, payload: ProjectUpsertRequest) =>
    requestJson<ProjectProfile>(`/api/projects/${id}`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  deleteProject: (id: number) =>
    requestJson<{ deleted: boolean; id: number }>(`/api/projects/${id}`, {
      method: 'DELETE',
    }),
  getProjectStatus: (id: number) =>
    requestJson<ProjectStatusSnapshot>(`/api/projects/${id}/status`),
  getProjectDeepStatus: (id: number) =>
    requestJson<ProjectDeepStatus>(`/api/projects/${id}/deep-status`),
  readProjectSourceSnippet: (id: number, relativePath: string, line?: number | null) => {
    const qs = new URLSearchParams({ path: relativePath });
    if (line && line > 0) {
      qs.set('line', String(line));
    }
    return requestJson<SourceSnippetEvidence>(`/api/projects/${id}/source?${qs.toString()}`);
  },
  diagnoseProject: (id: number, options?: { sync?: boolean; reason?: string; severity?: Severity }) =>
    requestJson<ProjectDiagnoseResult>(`/api/projects/${id}/diagnose`, {
      method: 'POST',
      body: JSON.stringify(options ?? {}),
    }),
  probeFakeTicketNo: async (fakeNo: string) => {
    const resp = await fetch(buildApiUrl(`/api/tickets/${encodeURIComponent(fakeNo)}`), {
      headers: buildAuthHeaders(),
    });
    if (resp.status === 401) {
      clearAuthToken();
      unauthorizedHandler?.();
    }
    return resp.status;
  },
  ingestAlert: (payload: {
    serviceName: string;
    alertFingerprint: string;
    faultDomain: FaultDomain;
    severity: Severity;
    payload: Record<string, unknown>;
    projectKey?: string;
  }) =>
    requestJson<{
      ticketId: number;
      ticketNo: string;
      status: string;
      deduplicated: boolean;
      alertCount: number;
      targetProjectId?: number | null;
      projectKey?: string;
      streamUrl: string;
    }>('/api/alerts/ingest', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),

  // v1.0/v1.1 通用接入、只读证据包、历史信号回填、API Key 与调用审计
  getTicketEvidence: (ticketNo: string) =>
    requestJson<EvidenceBundle>(`/api/evidence/tickets/${encodeURIComponent(ticketNo)}`),
  listIngestSources: () => requestJson<string[]>('/api/ingest/sources'),
  listSignals: (params?: { service?: string; unlinkedOnly?: boolean; limit?: number }) => {
    const qs = new URLSearchParams();
    if (params?.service && params.service.trim()) qs.set('service', params.service.trim());
    if (params?.unlinkedOnly) qs.set('unlinkedOnly', 'true');
    qs.set('limit', String(params?.limit ?? 50));
    return requestJson<UniversalSignalRecord[]>(`/api/ingest/signals?${qs.toString()}`);
  },
  backfillSignals: (limit = 100) =>
    requestJson<BackfillResult>(`/api/ingest/backfill?limit=${limit}`, { method: 'POST' }),
  listApiKeys: () => requestJson<ApiKeyView[]>('/api/admin/api-keys'),
  createApiKey: (keyName: string, role: string, dailyQuota = 0) =>
    requestJson<CreatedApiKeyView>('/api/admin/api-keys', {
      method: 'POST',
      body: JSON.stringify({ keyName, role, dailyQuota }),
    }),
  updateApiKeyQuota: (id: number, dailyQuota: number) =>
    requestJson<{ id: number; dailyQuota: number }>(`/api/admin/api-keys/${id}/quota`, {
      method: 'PUT',
      body: JSON.stringify({ dailyQuota }),
    }),
  setApiKeyEnabled: (id: number, enabled: boolean) =>
    requestJson<{ id: number; enabled: boolean }>(
      `/api/admin/api-keys/${id}/enabled?enabled=${enabled}`,
      { method: 'PUT' },
    ),
  deleteApiKey: (id: number) =>
    requestJson<{ deleted: boolean; id: number }>(`/api/admin/api-keys/${id}`, {
      method: 'DELETE',
    }),
  listApiAudit: (limit = 50) =>
    requestJson<ApiAuditRecord[]>(`/api/admin/api-keys/audit?limit=${limit}`),

  // P0-2 多渠道 IM 通知与卡片内审批配置（仅 ADMIN）
  listNotifyChannelTypes: () =>
    requestJson<NotifyChannelTypeInfo[]>('/api/admin/notify-channels/types'),
  listNotifyChannels: () =>
    requestJson<NotifyChannelView[]>('/api/admin/notify-channels'),
  createNotifyChannel: (payload: NotifyChannelUpsertRequest) =>
    requestJson<NotifyChannelView>('/api/admin/notify-channels', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
  updateNotifyChannel: (id: number, payload: NotifyChannelUpsertRequest) =>
    requestJson<NotifyChannelView>(`/api/admin/notify-channels/${id}`, {
      method: 'PUT',
      body: JSON.stringify(payload),
    }),
  setNotifyChannelEnabled: (id: number, enabled: boolean) =>
    requestJson<{ id: number; enabled: boolean }>(
      `/api/admin/notify-channels/${id}/enabled?enabled=${enabled}`,
      { method: 'PUT' },
    ),
  deleteNotifyChannel: (id: number) =>
    requestJson<{ deleted: boolean; id: number }>(`/api/admin/notify-channels/${id}`, {
      method: 'DELETE',
    }),
  sendNotifyChannelTest: (id: number) =>
    requestJson<NotifyDeliveryResult>(`/api/admin/notify-channels/${id}/test`, {
      method: 'POST',
    }),
  listNotifyDeliveries: (params?: { channelId?: number; limit?: number }) => {
    const qs = new URLSearchParams();
    if (params?.channelId) qs.set('channelId', String(params.channelId));
    qs.set('limit', String(params?.limit ?? 50));
    return requestJson<NotifyDeliveryRecord[]>(`/api/admin/notify-channels/deliveries?${qs.toString()}`);
  },

  // P1-1 一键复盘报告（过证据防线校验）与推送 IM
  getTicketPostmortem: (ticketNo: string) =>
    requestJson<PostmortemReport>(`/api/evidence/tickets/${encodeURIComponent(ticketNo)}/postmortem`),
  pushTicketPostmortem: (ticketNo: string) =>
    requestJson<NotifyDeliveryResult[]>(
      `/api/tickets/${encodeURIComponent(ticketNo)}/postmortem/push`,
      { method: 'POST' },
    ),
};
