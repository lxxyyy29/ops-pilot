import type { OpsTicket, TicketGroupingView } from '../types/opspilot';

const TERMINAL_STATUSES = new Set([
  'RESOLVED',
  'DEGRADED_DONE',
  'REJECTED',
  'TIMEOUT_CLOSED',
  'FAILED',
  'EXEC_FAILED',
  'MANUAL_REQUIRED',
]);

function pad2(value: number): string {
  return String(value).padStart(2, '0');
}

export function formatGroupingTime(raw: string | null | undefined): string {
  if (!raw) return '—';
  const trimmed = raw.trim();
  if (!trimmed) return '—';
  const parsed = new Date(trimmed);
  if (!Number.isNaN(parsed.getTime())) {
    return `${parsed.getFullYear()}-${pad2(parsed.getMonth() + 1)}-${pad2(parsed.getDate())} ${pad2(parsed.getHours())}:${pad2(parsed.getMinutes())}:${pad2(parsed.getSeconds())}`;
  }
  return trimmed.replace('T', ' ').replace(/\.\d+$/, '');
}

/**
 * 演示模式本地计算「为什么只建了这一张单」（与后端 TicketGroupingService 同规则，不打后端、不暴露原始特征）。
 */
export function buildTicketGroupingLocal(ticket: OpsTicket): TicketGroupingView {
  const rawCount = ticket.alertCount;
  const alertCount = typeof rawCount === 'number' && Number.isFinite(rawCount) && rawCount >= 1
    ? Math.trunc(rawCount)
    : 1;
  const mergedCount = Math.max(alertCount - 1, 0);
  const firstFiredAt = ticket.createTime ?? null;
  const lastFiredAt = ticket.lastFiredAt ?? ticket.updateTime ?? ticket.createTime ?? null;
  const stillActive = !TERMINAL_STATUSES.has(ticket.status);
  const hasActiveMarker = Boolean(ticket.activeFingerprint && ticket.activeFingerprint.trim().length > 0);

  const reasons: string[] = [];
  let explanation: string;
  if (alertCount > 1) {
    explanation = `同一种故障前后触发了 ${alertCount} 次，系统只保留了这一张单，避免同类告警刷屏。`;
    reasons.push(`共收到 ${alertCount} 次同一种故障告警，额外合并了 ${mergedCount} 次`);
  } else {
    explanation = '这张单目前只收到 1 次告警，没有合并其他告警。';
    reasons.push('目前只收到 1 次告警，没有合并其他告警');
  }

  if (firstFiredAt && lastFiredAt) {
    if (alertCount > 1) {
      reasons.push(`首次触发：${formatGroupingTime(firstFiredAt)}；最近触发：${formatGroupingTime(lastFiredAt)}`);
    } else {
      reasons.push(`触发时间：${formatGroupingTime(firstFiredAt)}`);
    }
  } else if (firstFiredAt) {
    reasons.push(`首次触发：${formatGroupingTime(firstFiredAt)}`);
  } else if (lastFiredAt) {
    reasons.push(`最近触发：${formatGroupingTime(lastFiredAt)}`);
  }

  if (stillActive) {
    reasons.push('这张单还没结束，期间同一种故障再来会继续合并进来，不会新建');
    if (hasActiveMarker) {
      reasons.push('当前处于持续合并保护中，不会因为同一种故障再新建重复工单');
    }
  } else {
    reasons.push('这张单已结束，一般告警再来会新建一张；项目巡检/手动诊断在结束后 10 分钟内可能合并复用这张');
    if (hasActiveMarker) {
      reasons.push('当前记录仍保留活跃合并状态，如后续出现异常复用请核查工单状态');
    }
  }

  return {
    ticketNo: ticket.ticketNo,
    alertCount,
    mergedCount,
    firstFiredAt,
    lastFiredAt,
    stillActive,
    explanation,
    reasons,
  };
}
