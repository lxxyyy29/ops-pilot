import type {
  CacheStats,
  FaultDomain,
  OpsTicket,
  OpsTicketEvent,
  Severity,
  SimulatorStatus,
} from '../types/opspilot';

interface ApiResult<T> {
  code: number;
  message: string;
  data: T;
  traceId: string | null;
  timestamp: number;
}

async function requestJson<T>(url: string, init?: RequestInit): Promise<T> {
  const resp = await fetch(url, {
    headers: { 'Content-Type': 'application/json', ...(init?.headers ?? {}) },
    ...init,
  });
  if (!resp.ok) {
    throw new Error(`HTTP ${resp.status}`);
  }
  const body = (await resp.json()) as ApiResult<T>;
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
  triggerFault: (domain: 'DB' | 'APP') =>
    requestJson<Record<string, unknown>>(
      `/api/simulator/fault/${domain}/trigger?durationSec=30&saturatePool=true`,
      { method: 'POST' },
    ),
  recoverFault: (domain: 'DB' | 'APP' | 'ALL') =>
    requestJson<Record<string, unknown>>(`/api/simulator/fault/${domain}/recover`, {
      method: 'POST',
    }),
  listTickets: () => requestJson<OpsTicket[]>('/api/tickets?limit=30'),
  getTicketEvents: (ticketId: number, afterId = 0) =>
    requestJson<OpsTicketEvent[]>(`/api/tickets/${ticketId}/events?afterId=${afterId}`),
  getCacheStats: () => requestJson<CacheStats>('/api/tickets/cache/stats'),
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
  }) =>
    requestJson<{
      ticketId: number;
      ticketNo: string;
      status: string;
      deduplicated: boolean;
      alertCount: number;
      streamUrl: string;
    }>('/api/alerts/ingest', {
      method: 'POST',
      body: JSON.stringify(payload),
    }),
};
