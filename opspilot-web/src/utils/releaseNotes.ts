/** 版本比较与 Release notes 摘要提取纯函数（便于单测与桌面/Web 共用） */

export function parseSemver(version: string): [number, number, number] {
  const core = version.trim().replace(/^v/i, '').split('-')[0] ?? '';
  const parts = core.split('.').map((x) => Number.parseInt(x, 10) || 0);
  return [parts[0] ?? 0, parts[1] ?? 0, parts[2] ?? 0];
}

export function isNewerVersion(candidate: string, current: string): boolean {
  const a = parseSemver(candidate);
  const b = parseSemver(current);
  for (let i = 0; i < 3; i += 1) {
    if (a[i] !== b[i]) return a[i] > b[i];
  }
  return false;
}

const DEFAULT_SUMMARY_LINES = [
  '修复已知问题并提升桌面端稳定性',
  '优化启动体验与安全签名更新校验',
  '完整更新记录可前往 GitHub Releases 查看',
];

const BOILERPLATE_PATTERNS = [
  /^下载并运行/,
  /^系统要求[：:]/,
  /^首次打开可在/,
  /^直连后端[：:]/,
  /^后端与中间件可用/,
  /^已安装带自动更新/,
  /^see the (assets|changelog)/i,
  /^download and run\b/i,
  /^ops?pilot\s+v?\d+\.\d+/i,
  /^[-*_]{3,}$/,
];

function stripMarkdownLine(raw: string): string {
  return raw
    .replace(/^\s*#{1,6}\s+/, '')
    .replace(/^\s*[-*+]\s+/, '')
    .replace(/^\s*\d+[.)]\s+/, '')
    .replace(/^\s*>\s+/, '')
    .replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/\*\*([^*]+)\*\*/g, '$1')
    .replace(/__([^_]+)__/g, '$1')
    .replace(/\*([^*]+)\*/g, '$1')
    .replace(/\s+/g, ' ')
    .trim();
}

function truncateLine(text: string, maxChars = 64): string {
  if (text.length <= maxChars) return text;
  return `${text.slice(0, Math.max(1, maxChars - 1)).trimEnd()}…`;
}

/**
 * 从 GitHub Release body 或 latest.json notes 提取最多 maxLines 行精简人话摘要。
 * 自动剔除代码块、模板安装说明、空行与重复行；无有效内容时回退默认 3 行说明。
 */
export function summarizeReleaseNotes(body: string | null | undefined, maxLines = 3): string[] {
  if (!body || !body.trim()) return DEFAULT_SUMMARY_LINES.slice(0, maxLines);

  const lines: string[] = [];
  const seen = new Set<string>();
  let inFence = false;

  for (const raw of body.replace(/\r\n/g, '\n').split('\n')) {
    const trimmed = raw.trim();
    if (trimmed.startsWith('```')) {
      inFence = !inFence;
      continue;
    }
    if (inFence || !trimmed) continue;

    const cleaned = stripMarkdownLine(trimmed);
    if (!cleaned || cleaned.length < 4) continue;
    if (BOILERPLATE_PATTERNS.some((re) => re.test(cleaned))) continue;

    const norm = cleaned.toLowerCase();
    if (seen.has(norm)) continue;
    seen.add(norm);
    lines.push(truncateLine(cleaned, 68));
    if (lines.length >= maxLines) break;
  }

  return lines.length > 0 ? lines : DEFAULT_SUMMARY_LINES.slice(0, maxLines);
}

export function formatDownloadPercent(downloaded: number, total: number | null): number | null {
  if (!total || total <= 0) return null;
  const pct = Math.round((downloaded / total) * 100);
  return Math.max(0, Math.min(100, pct));
}
