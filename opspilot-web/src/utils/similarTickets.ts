import type { OpsTicket, SimilarTicketView } from '../types/opspilot';

const TERMINAL_STATUSES = new Set([
  'RESOLVED',
  'DEGRADED_DONE',
  'REJECTED',
  'TIMEOUT_CLOSED',
  'FAILED',
  'EXEC_FAILED',
  'MANUAL_REQUIRED',
]);

const MAX_SUMMARY_LENGTH = 200;

function normalize(value: string | null | undefined): string | null {
  if (!value) return null;
  const trimmed = value.trim();
  return trimmed.length > 0 ? trimmed : null;
}

function truncateSummary(raw: string | null | undefined, maxLen = MAX_SUMMARY_LENGTH): string | null {
  if (raw == null) return null;
  const chars = Array.from(raw);
  if (chars.length <= maxLen) return raw;
  if (maxLen <= 1) return '…';
  return `${chars.slice(0, maxLen - 1).join('')}…`;
}

function timestampMs(value: string | null | undefined): number {
  if (!value) return 0;
  const parsed = Date.parse(value);
  return Number.isNaN(parsed) ? 0 : parsed;
}

/**
 * 演示模式本地相似历史工单计算（与后端 SimilarTicketService 同规则，不打后端、不暴露原始载荷/指纹）。
 */
export function findSimilarTicketsLocal(
  target: OpsTicket | null,
  candidates: OpsTicket[],
  limit = 5,
): SimilarTicketView[] {
  if (!target || candidates.length === 0) return [];
  const safeLimit = Math.max(1, Math.min(Math.trunc(limit), 10));

  const targetNo = normalize(target.ticketNo);
  const targetFp = normalize(target.alertFingerprint);
  const targetService = normalize(target.serviceName);
  const targetProjectId = target.targetProjectId ?? null;
  const targetDomain = normalize(target.faultDomain);
  const targetSeverity = normalize(target.severity);

  const matched: SimilarTicketView[] = [];
  for (const candidate of candidates) {
    if (candidate.id === target.id) continue;
    if (targetNo && normalize(candidate.ticketNo) === targetNo) continue;
    if (!TERMINAL_STATUSES.has(candidate.status)) continue;

    let score = 0;
    const matchReasons: string[] = [];

    if (targetFp && targetFp === normalize(candidate.alertFingerprint)) {
      score += 50;
      matchReasons.push('同一种故障');
    }
    if (targetService && targetService === normalize(candidate.serviceName)) {
      score += 20;
      matchReasons.push('同一个服务');
    }
    if (targetProjectId != null && candidate.targetProjectId != null && targetProjectId === candidate.targetProjectId) {
      score += 15;
      matchReasons.push('同一个项目');
    }
    if (targetDomain && targetDomain === normalize(candidate.faultDomain)) {
      score += 10;
      matchReasons.push('同一类问题');
    }
    if (targetSeverity && targetSeverity === normalize(candidate.severity)) {
      score += 5;
      matchReasons.push('同等级');
    }

    if (score <= 0) continue;

    matched.push({
      ticketNo: candidate.ticketNo,
      serviceName: candidate.serviceName,
      faultDomain: candidate.faultDomain,
      severity: candidate.severity,
      status: candidate.status,
      score,
      matchReasons,
      rcaSummary: truncateSummary(candidate.rcaSummary),
      createTime: candidate.createTime ?? null,
      updateTime: candidate.updateTime ?? null,
    });
  }

  matched.sort((a, b) => {
    if (b.score !== a.score) return b.score - a.score;
    const bTime = timestampMs(b.updateTime || b.createTime);
    const aTime = timestampMs(a.updateTime || a.createTime);
    if (bTime !== aTime) return bTime - aTime;
    return b.ticketNo.localeCompare(a.ticketNo);
  });

  return matched.slice(0, safeLimit);
}
