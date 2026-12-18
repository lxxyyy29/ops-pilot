import type { OpsTicket, OpsTicketAction, OpsTicketEvent, RcaVerdict } from '../types/opspilot';

function parseObject(raw: string | null | undefined): Record<string, unknown> {
  if (!raw) return {};
  try {
    const parsed: unknown = JSON.parse(raw);
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : {};
  } catch {
    return {};
  }
}

function parseVerdict(raw: string | null | undefined): RcaVerdict | null {
  if (!raw) return null;
  try {
    const parsed = JSON.parse(raw) as Partial<RcaVerdict> | null;
    if (parsed && typeof parsed === 'object' && parsed.primaryRootCause) {
      return parsed as RcaVerdict;
    }
  } catch {
    // ignore
  }
  return null;
}

function resolveVerdict(ticket: OpsTicket, events: OpsTicketEvent[]): RcaVerdict | null {
  const direct = parseVerdict(ticket.rcaVerdictJson);
  if (direct) return direct;
  for (let i = events.length - 1; i >= 0; i -= 1) {
    const payload = parseObject(events[i].payloadJson);
    const candidate = payload.verdict;
    if (
      candidate &&
      typeof candidate === 'object' &&
      (candidate as Partial<RcaVerdict>).primaryRootCause
    ) {
      return candidate as RcaVerdict;
    }
  }
  return null;
}

const EVENT_LABEL: Record<OpsTicketEvent['eventType'], string> = {
  state_change: '状态变更',
  rag_hit: '知识库命中',
  tool_call: '工具调用',
  tool_result: '工具结果',
  thought: '推理思考',
  rca_report: '根因报告',
  hitl_card: '人工确认卡片',
  verify_result: '修复复查',
  error: '异常',
  done: '排查完成',
};

function pickEventText(event: OpsTicketEvent): string {
  const payload = parseObject(event.payloadJson);
  for (const key of ['summary', 'message', 'content', 'text', 'thought', 'title', 'status', 'rcaSummary']) {
    const value = payload[key];
    if (typeof value === 'string' && value.trim()) return value.trim();
  }
  return '```json\n' + JSON.stringify(payload, null, 2) + '\n```';
}

function escapeCell(value: string): string {
  return value.replace(/\|/g, '\\|').replace(/\r?\n/g, ' ');
}

/** 将当前工单的 RCA 结论、排障时间线与 HITL 审批记录汇总为 Markdown 报告 */
export function buildTicketReportMarkdown(
  ticket: OpsTicket,
  events: OpsTicketEvent[],
  actions: OpsTicketAction[],
): string {
  const version = typeof __APP_VERSION__ === 'string' ? __APP_VERSION__ : '';
  const verdict = resolveVerdict(ticket, events);
  const lines: string[] = [];

  lines.push(`# OpsPilot 排障报告 · ${ticket.ticketNo}`, '');
  lines.push(`> 导出时间：${new Date().toLocaleString('zh-CN')} · 生成工具：OpsPilot v${version}`, '');

  lines.push('## 一、工单概览', '', '| 字段 | 值 |', '| :--- | :--- |');
  lines.push(`| 工单编号 | ${ticket.ticketNo} |`);
  lines.push(`| 服务对象 | ${escapeCell(ticket.serviceName)} |`);
  lines.push(`| 故障域 / 级别 | ${ticket.faultDomain} / ${ticket.severity} |`);
  lines.push(`| 当前状态 | ${ticket.status} |`);
  lines.push(`| 诊断模式 | ${ticket.diagnosisMode} |`);
  lines.push(`| 合并告警数 | ${ticket.alertCount} |`);
  lines.push(`| 最近触发 | ${ticket.lastFiredAt ?? '-'} |`);
  lines.push(`| 创建时间 | ${ticket.createTime ?? '-'} |`);
  lines.push(`| 告警指纹 | \`${ticket.alertFingerprint}\` |`, '');

  if (ticket.rcaSummary) {
    lines.push('## 二、根因摘要 (RCA)', '', ticket.rcaSummary, '');
  }

  if (verdict) {
    lines.push('### 根因锁定结论 (RcaVerdict)', '');
    lines.push(`- 锁定级别：\`${verdict.lockLevel}\` · 置信度：\`${verdict.confidence}\``);
    lines.push(
      `- 主要根因（${verdict.primaryRootCause?.target ?? '-'}）：${verdict.primaryRootCause?.summary ?? '-'}`,
    );
    if (verdict.primaryRootCause?.evidenceIds?.length) {
      lines.push(
        `- 证据编号：${verdict.primaryRootCause.evidenceIds.map((id) => `\`${id}\``).join('、')}`,
      );
    }
    if (verdict.cascadingImpacts?.length) {
      lines.push(`- 级联影响：${verdict.cascadingImpacts.join('；')}`);
    }
    const loc = verdict.codeOrConfigLocation;
    if (loc && loc.file) {
      lines.push(`- 代码/配置位置：\`${loc.file}${loc.line ? `:${loc.line}` : ''}\``);
    }
    if (verdict.recommendedAction?.summary) {
      lines.push(`- 建议动作（${verdict.recommendedAction.type}）：${verdict.recommendedAction.summary}`);
    }
    lines.push('');
  }

  lines.push('## 三、排障时间线', '');
  if (events.length === 0) {
    lines.push('_暂无事件记录_', '');
  } else {
    events.forEach((ev, idx) => {
      lines.push(
        `### ${idx + 1}. [${ev.createTime ?? '-'}] ${EVENT_LABEL[ev.eventType] ?? ev.eventType} · ${ev.agentName ?? 'system'}`,
        '',
        pickEventText(ev),
        '',
      );
    });
  }

  lines.push('## 四、人工确认与执行记录 (HITL)', '');
  if (actions.length === 0) {
    lines.push('_本次排障未触发高危修复动作_', '');
  } else {
    lines.push(
      '| 工具 | 风险 | 审批状态 | 审批人 | 执行结果 | 创建时间 |',
      '| :--- | :--- | :--- | :--- | :--- | :--- |',
    );
    for (const action of actions) {
      lines.push(
        `| ${escapeCell(action.toolName)} | ${action.riskLevel} | ${action.approvalStatus} | ${escapeCell(action.approver ?? '-')} | ${escapeCell(action.executeResult ?? '-')} | ${action.createTime ?? '-'} |`,
      );
    }
    lines.push('');
  }

  return lines.join('\n');
}

export function downloadTextFile(
  filename: string,
  content: string,
  mime = 'text/markdown;charset=utf-8',
): void {
  const blob = new Blob([content], { type: mime });
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  link.style.display = 'none';
  document.body.appendChild(link);
  link.click();
  link.remove();
  window.setTimeout(() => URL.revokeObjectURL(url), 1500);
}

/** 导出并触发下载，返回生成的 Markdown 内容 */
export function exportTicketReport(
  ticket: OpsTicket,
  events: OpsTicketEvent[],
  actions: OpsTicketAction[],
): string {
  const markdown = buildTicketReportMarkdown(ticket, events, actions);
  const stamp = new Date().toISOString().slice(0, 10);
  downloadTextFile(`opspilot-${ticket.ticketNo}-${stamp}.md`, markdown);
  return markdown;
}