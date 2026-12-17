import { fetchEventSource, EventStreamContentType } from '@microsoft/fetch-event-source';
import { buildApiUrl } from './opspilotApi';
import type { OpsTicketEvent } from '../types/opspilot';

export class UnauthorizedSseError extends Error {
  constructor(message = '未登录或登录已过期') {
    super(message);
    this.name = 'UnauthorizedSseError';
  }
}

export class FatalSseError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'FatalSseError';
  }
}

export interface SubscribeTicketSseOptions {
  ticketId: number | string;
  token: string;
  lastEventId?: number | string;
  maxRetries?: number;
  onEvent: (event: OpsTicketEvent) => void;
  onUnauthorized?: () => void;
  onDone?: () => void;
  onError?: (err: Error) => void;
}

const VALID_EVENT_TYPES = new Set<OpsTicketEvent['eventType']>([
  'state_change',
  'rag_hit',
  'tool_call',
  'tool_result',
  'thought',
  'rca_report',
  'hitl_card',
  'verify_result',
  'error',
  'done',
]);

/**
 * 替代原生 EventSource，支持携带 Authorization: Bearer 与 Last-Event-ID 断线回放。
 * 返回取消订阅函数（在 React useEffect cleanup 中调用）。
 */
export function subscribeTicketSse(options: SubscribeTicketSseOptions): () => void {
  const {
    ticketId,
    token,
    maxRetries = 5,
    onEvent,
    onUnauthorized,
    onDone,
    onError,
  } = options;

  const controller = new AbortController();
  let lastEventId = options.lastEventId != null ? String(options.lastEventId) : '';
  let retryCount = 0;

  const headers: Record<string, string> = {
    Accept: EventStreamContentType,
    Authorization: `Bearer ${token}`,
  };
  if (lastEventId) {
    headers['Last-Event-ID'] = lastEventId;
  }

  fetchEventSource(buildApiUrl(`/api/tickets/${encodeURIComponent(String(ticketId))}/stream`), {
    method: 'GET',
    headers,
    signal: controller.signal,
    openWhenHidden: true,
    async onopen(response) {
      if (response.status === 401) {
        onUnauthorized?.();
        throw new UnauthorizedSseError();
      }
      if (!response.ok) {
        throw new FatalSseError(`SSE 建连失败: HTTP ${response.status}`);
      }
      const contentType = response.headers.get('content-type') ?? '';
      if (!contentType.includes(EventStreamContentType)) {
        throw new FatalSseError(`非预期的 Content-Type: ${contentType}`);
      }
      retryCount = 0;
    },
    onmessage(msg) {
      if (msg.id) {
        lastEventId = msg.id;
      }
      if (!msg.event || !VALID_EVENT_TYPES.has(msg.event as OpsTicketEvent['eventType'])) {
        return;
      }
      const eventType = msg.event as OpsTicketEvent['eventType'];
      const payloadJson = typeof msg.data === 'string' && msg.data.trim() ? msg.data : '{}';

      onEvent({
        id: Number(msg.id) || Date.now(),
        ticketId: Number(ticketId),
        eventType,
        agentName: 'OpsPilot-Live',
        payloadJson,
        createTime: new Date().toISOString(),
      });

      if (eventType === 'done') {
        controller.abort();
        onDone?.();
      }
    },
    onclose() {
      // 服务端终态关闭时不再无限重连
      onDone?.();
    },
    onerror(err) {
      if (err instanceof UnauthorizedSseError || err instanceof FatalSseError) {
        onError?.(err);
        throw err; // 抛出异常即可终止 fetch-event-source 自动重试
      }
      retryCount += 1;
      if (retryCount > maxRetries) {
        const finalErr = err instanceof Error ? err : new Error('SSE 重连超过上限');
        onError?.(finalErr);
        throw finalErr;
      }
      // 更新 Last-Event-ID 实现断点补发，并按指数退避等待
      if (lastEventId) {
        headers['Last-Event-ID'] = lastEventId;
      }
      return Math.min(1000 * 2 ** (retryCount - 1), 15000);
    },
  }).catch(() => {
    // 终止或 abort 后静默收敛
  });

  return () => {
    controller.abort();
  };
}
