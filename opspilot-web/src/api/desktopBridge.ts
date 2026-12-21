import { isTauriRuntime } from './opspilotApi';

/** 与 package.json / tauri.conf.json 保持同一版本号（vite define 注入） */
export const APP_VERSION: string = typeof __APP_VERSION__ === 'string' ? __APP_VERSION__ : '0.0.0';

export const REPO_URL = 'https://github.com/lxxyyy29/ops-pilot';
export const RELEASES_URL = `${REPO_URL}/releases`;
export const RELEASE_LATEST_API = 'https://api.github.com/repos/lxxyyy29/ops-pilot/releases/latest';

export function isDesktopApp(): boolean {
  return isTauriRuntime();
}

/** 在桌面端用系统默认浏览器打开外链，Web 端退回新标签页 */
export async function openExternalUrl(url: string): Promise<void> {
  if (isTauriRuntime()) {
    try {
      const opener = await import('@tauri-apps/plugin-opener');
      await opener.openUrl(url);
      return;
    } catch {
      // 插件不可用时退回 window.open
    }
  }
  window.open(url, '_blank', 'noopener,noreferrer');
}

let notificationPermission: boolean | null = null;

async function ensureNotificationPermission(): Promise<boolean> {
  if (notificationPermission !== null) return notificationPermission;

  if (isTauriRuntime()) {
    try {
      const notif = await import('@tauri-apps/plugin-notification');
      let granted = await notif.isPermissionGranted();
      if (!granted) {
        const state = await notif.requestPermission();
        granted = state === 'granted';
      }
      notificationPermission = granted;
      return granted;
    } catch {
      notificationPermission = false;
      return false;
    }
  }

  if (typeof Notification === 'undefined') {
    notificationPermission = false;
    return false;
  }
  if (Notification.permission === 'granted') {
    notificationPermission = true;
    return true;
  }
  if (Notification.permission === 'denied') {
    notificationPermission = false;
    return false;
  }
  try {
    const result = await Notification.requestPermission();
    notificationPermission = result === 'granted';
  } catch {
    notificationPermission = false;
  }
  return notificationPermission;
}

/** 主动请求一次通知权限（由设置开关等用户手势触发） */
export async function requestNotificationPermission(): Promise<boolean> {
  notificationPermission = null;
  return ensureNotificationPermission();
}

export function getNotificationPermissionState(): 'granted' | 'denied' | 'prompt' | 'unsupported' {
  if (isTauriRuntime()) return 'prompt';
  if (typeof Notification === 'undefined') return 'unsupported';
  if (Notification.permission === 'granted') return 'granted';
  if (Notification.permission === 'denied') return 'denied';
  return 'prompt';
}

/** 发送一条系统通知：桌面端走 Tauri 原生通知，浏览器走 Web Notification */
export async function sendSystemNotification(title: string, body: string): Promise<boolean> {
  const granted = await ensureNotificationPermission();
  if (!granted) return false;

  if (isTauriRuntime()) {
    try {
      const notif = await import('@tauri-apps/plugin-notification');
      notif.sendNotification({ title, body });
      return true;
    } catch {
      return false;
    }
  }

  try {
    const n = new Notification(title, { body, icon: '/pwa-192x192.png' });
    window.setTimeout(() => n.close(), 8000);
    return true;
  } catch {
    return false;
  }
}

export interface UpdateInfo {
  current: string;
  latest: string;
  hasUpdate: boolean;
  releaseUrl: string;
  publishedAt: string | null;
  /** NSIS 安装包直链（桌面端一键更新用），无资产时为 null */
  downloadUrl: string | null;
  /** GitHub 资产 SHA256 摘要（小写十六进制），缺失时拒绝自动安装 */
  sha256: string | null;
  assetName: string | null;
}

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

/** 查询 GitHub Releases 最新正式版并与当前版本比较 */
export async function checkForUpdates(current: string = APP_VERSION): Promise<UpdateInfo> {
  const controller = new AbortController();
  const timer = window.setTimeout(() => controller.abort(), 8000);
  try {
    const resp = await fetch(RELEASE_LATEST_API, {
      signal: controller.signal,
      headers: { Accept: 'application/vnd.github+json' },
      cache: 'no-store',
    });
    if (!resp.ok) {
      if (resp.status === 403 || resp.status === 429) {
        throw new Error('GitHub 接口访问受限（可能触发限流），请稍后再试');
      }
      throw new Error(`HTTP ${resp.status}`);
    }
    const data = (await resp.json()) as {
      tag_name?: string;
      html_url?: string;
      published_at?: string;
      assets?: Array<{ name?: string; browser_download_url?: string; digest?: string | null }>;
    };
    const tag = (data.tag_name ?? '').trim().replace(/^v/i, '');
    if (!tag) throw new Error('未获取到最新版本信息');
    const asset = (data.assets ?? []).find((a) => (a.name ?? '').endsWith('-setup.exe'));
    const digest = (asset?.digest ?? '').trim().toLowerCase();
    return {
      current,
      latest: tag,
      hasUpdate: isNewerVersion(tag, current),
      releaseUrl: data.html_url || RELEASES_URL,
      publishedAt: data.published_at ?? null,
      downloadUrl: asset?.browser_download_url ?? null,
      sha256: digest.startsWith('sha256:') ? digest.slice('sha256:'.length) : null,
      assetName: asset?.name ?? null,
    };
  } catch (err) {
    if (err instanceof DOMException && err.name === 'AbortError') {
      throw new Error('请求超时，请检查网络后重试');
    }
    throw err;
  } finally {
    window.clearTimeout(timer);
  }
}
/**
 * 一键更新（仅桌面端）：调用 Rust 命令下载安装包、校验 SHA256、静默安装并自动重启。
 * 成功时进程会退出并由安装 helper 拉起新版，本函数不会正常返回到 UI。
 * Web 端或缺校验值时抛错，调用方应退回「前往下载」。
 */
export async function installUpdate(info: UpdateInfo): Promise<void> {
  if (!isTauriRuntime()) throw new Error('Web 版不支持自动更新，请刷新页面或前往下载');
  if (!info.downloadUrl || !info.sha256) {
    throw new Error('新版安装包缺少校验信息，请前往下载页手动更新');
  }
  const { invoke } = await import('@tauri-apps/api/core');
  await invoke('download_and_install_update', { url: info.downloadUrl, sha256: info.sha256 });
}
