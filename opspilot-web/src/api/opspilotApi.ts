import type {
  CacheStats,
  CircuitBreakerSnapshot,
  DiscoverDraftResponse,
  FaultDomain,
  GovernanceStatus,
  HitlDecisionResult,
  OpsTicket,
  OpsTicketAction,
  OpsTicketEvent,
  ProjectDeepStatus,
  ProjectDiagnoseResult,
  ProjectProfile,
  ProjectStatusSnapshot,
  ProjectUpsertRequest,
  RagentDiagnosisResult,
  RagentStatusSnapshot,
  Severity,
  SimFaultDomain,
  SimulatorStatus,
  SourceSnippetEvidence,
} from '../types/opspilot';

interface ApiResult<T> {
  code: number;
  message: string;
  data: T;
  traceId: string | null;
  timestamp: number;
}

/**
 * 保护 19 位雪花 ID（如 ops_ticket_action.id / actionId），防止 JS JSON.parse IEEE-754 精度丢失导致审批 404
 */
function parseJsonPreservingSnowflakeIds<T>(rawText: string): T {
  const safeText = rawText.replace(/"(id|actionId)"\s*:\s*(\d{16,})/g, '"$1":"$2"');
  return JSON.parse(safeText) as T;
}

async function requestJson<T>(url: string, init?: RequestInit): Promise<T> {
  const resp = await fetch(url, {
    headers: { 'Content-Type': 'application/json', ...(init?.headers ?? {}) },
    ...init,
  });
  const rawText = await resp.text();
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
    throw new Error(`HTTP ${resp.status}`);
  }
  const body = parseJsonPreservingSnowflakeIds<ApiResult<T>>(rawText);
  if (body.code !== 0) {
    throw new Error(body.message || `Error ${body.code}`);
  }
  return body.data;
}

export async function checkBackendHealth(): Promise<boolean> {
  try {
    const controller = new AbortController();
    const timer = window.setTimeout(() => controller.abort(), 1600);
    const resp = await fetch('/actuator/health', { signal: controller.signal });
    window.clearTimeout(timer);
    if (!resp.ok) return false;
    const data = (await resp.json()) as { status?: string };
    return data.status === 'UP';
  } catch {
    return false;
  }
}

export const liveApi = {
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
  listTickets: () => requestJson<OpsTicket[]>('/api/tickets?limit=30'),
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
    operator = 'oncall-sre',
  ) =>
    requestJson<HitlDecisionResult>(
      `/api/tickets/${ticketId}/actions/${encodeURIComponent(String(actionId))}/decision`,
      {
        method: 'POST',
        headers: { 'X-Operator': operator.trim() || 'oncall-sre' },
        body: JSON.stringify({
          decision,
          reason: reason.trim() || (decision === 'APPROVE' ? '值班 SRE 审核通过' : '值班 SRE 驳回高危操作'),
        }),
      },
    ),
  getCacheStats: () => requestJson<CacheStats>('/api/tickets/cache/stats'),
  getGovernanceStatus: () => requestJson<GovernanceStatus>('/api/governance/status'),
  resetCircuitBreaker: () =>
    requestJson<CircuitBreakerSnapshot>('/api/governance/circuit/reset', { method: 'POST' }),
  getRagentStatus: () => requestJson<RagentStatusSnapshot>('/api/targets/ragent/status'),
  seedRagentSops: () => requestJson<Array<Record<string, unknown>>>('/api/targets/ragent/sops/seed', { method: 'POST' }),
  diagnoseRagent: () => requestJson<RagentDiagnosisResult>('/api/targets/ragent/diagnose', { method: 'POST' }),
  listProjects: () => requestJson<ProjectProfile[]>('/api/projects'),
  discoverProject: (repoRoot: string) =>
    requestJson<DiscoverDraftResponse>('/api/projects/discover', {
      method: 'POST',
      body: JSON.stringify({ repoRoot }),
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
    const resp = await fetch(`/api/tickets/${encodeURIComponent(fakeNo)}`);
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
};
