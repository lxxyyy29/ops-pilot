import { isTauriRuntime } from './opspilotApi';
import type {
  BackendDirStatus,
  BackendProgressEvent,
  StartBackendResult,
} from '../utils/localBackend';
import {
  formatDownloadPercent,
  isNewerVersion,
  parseSemver,
  summarizeReleaseNotes,
} from '../utils/releaseNotes';

export { isNewerVersion, parseSemver, summarizeReleaseNotes };
export type { BackendDirStatus, BackendProgressEvent, StartBackendResult };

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
  /** 从 Release notes 提取的最多 3 行精简更新说明 */
  summaryLines: string[];
  /** 更新通道：tauri-updater 支持软件内签名下载安装重启，github-api 仅引导前往下载 */
  source: 'tauri-updater' | 'github-api';
  /** NSIS 安装包直链（Web / 旧版降级展示用） */
  downloadUrl: string | null;
  /** GitHub 资产 SHA256 摘要（仅展示参考，桌面更新以 Tauri minisign 签名为准） */
  sha256: string | null;
  assetName: string | null;
}

export interface UpdateProgress {
  phase: 'downloading' | 'verifying' | 'restarting';
  downloadedBytes: number;
  totalBytes: number | null;
  percent: number | null;
}

interface TauriUpdateLike {
  currentVersion: string;
  version: string;
  date?: string;
  body?: string;
  downloadAndInstall: (
    onEvent?: (event: {
      event: 'Started' | 'Progress' | 'Finished';
      data?: { contentLength?: number; chunkLength?: number };
    }) => void,
    options?: { restartAfterInstall?: boolean; timeout?: number },
  ) => Promise<void>;
  close?: () => Promise<void>;
}

let activeTauriUpdate: TauriUpdateLike | null = null;

async function releaseActiveTauriUpdate(): Promise<void> {
  const prev = activeTauriUpdate;
  activeTauriUpdate = null;
  if (prev?.close) {
    try {
      await prev.close();
    } catch {
      // 释放失败不影响后续检查
    }
  }
}

async function checkViaGitHubApi(current: string): Promise<UpdateInfo> {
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
      body?: string;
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
      summaryLines: summarizeReleaseNotes(data.body),
      source: 'github-api',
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

export interface CheckUpdateOptions {
  /** 静默检查（启动时）：出错返回 null，不回退 GitHub API 避免未发清单时弹报错 */
  silent?: boolean;
}

/**
 * 检查新版本：
 * - 桌面端优先走官方 Tauri updater（拉取 latest.json 清单，下载时校验 minisign 签名）。
 * - 手动检查若遇到远端尚未发布 latest.json，会优雅降级到 GitHub Releases API 提示前往下载。
 */
export async function checkForUpdates(
  current: string = APP_VERSION,
  options: CheckUpdateOptions = {},
): Promise<UpdateInfo> {
  if (isTauriRuntime()) {
    try {
      const { check } = await import('@tauri-apps/plugin-updater');
      const found = (await check({ timeout: 8000 })) as TauriUpdateLike | null;
      await releaseActiveTauriUpdate();
      if (!found) {
        return {
          current,
          latest: current,
          hasUpdate: false,
          releaseUrl: RELEASES_URL,
          publishedAt: null,
          summaryLines: [],
          source: 'tauri-updater',
          downloadUrl: null,
          sha256: null,
          assetName: null,
        };
      }
      activeTauriUpdate = found;
      const version = found.version.trim().replace(/^v/i, '');
      return {
        current: found.currentVersion || current,
        latest: version,
        hasUpdate: true,
        releaseUrl: `${REPO_URL}/releases/tag/v${version}`,
        publishedAt: found.date ?? null,
        summaryLines: summarizeReleaseNotes(found.body),
        source: 'tauri-updater',
        downloadUrl: null,
        sha256: null,
        assetName: null,
      };
    } catch (err) {
      await releaseActiveTauriUpdate();
      if (options.silent) throw err;
      // 手动检查兼容尚未附带 latest.json 的历史 Release
      return checkViaGitHubApi(current);
    }
  }
  return checkViaGitHubApi(current);
}

/**
 * 软件内更新（仅桌面端 Tauri updater）：
 * 下载更新包、校验 minisign 签名、启动安装器并重启。
 */
export async function installUpdate(
  info: UpdateInfo,
  onProgress?: (progress: UpdateProgress) => void,
): Promise<void> {
  if (!isTauriRuntime()) {
    throw new Error('Web 版不支持软件内更新，请前往下载页手动更新');
  }
  if (!activeTauriUpdate || activeTauriUpdate.version.replace(/^v/i, '') !== info.latest) {
    throw new Error('更新会话已过期，请重新点击检查更新');
  }

  let downloadedBytes = 0;
  let totalBytes: number | null = null;
  onProgress?.({ phase: 'downloading', downloadedBytes: 0, totalBytes: null, percent: 0 });

  await activeTauriUpdate.downloadAndInstall(
    (evt) => {
      if (evt.event === 'Started') {
        totalBytes = evt.data?.contentLength ?? null;
        onProgress?.({
          phase: 'downloading',
          downloadedBytes,
          totalBytes,
          percent: formatDownloadPercent(downloadedBytes, totalBytes),
        });
      } else if (evt.event === 'Progress') {
        downloadedBytes += evt.data?.chunkLength ?? 0;
        onProgress?.({
          phase: 'downloading',
          downloadedBytes,
          totalBytes,
          percent: formatDownloadPercent(downloadedBytes, totalBytes),
        });
      } else if (evt.event === 'Finished') {
        onProgress?.({
          phase: 'verifying',
          downloadedBytes,
          totalBytes: totalBytes ?? downloadedBytes,
          percent: 100,
        });
      }
    },
    { restartAfterInstall: true, timeout: 120_000 },
  );

  onProgress?.({
    phase: 'restarting',
    downloadedBytes,
    totalBytes: totalBytes ?? downloadedBytes,
    percent: 100,
  });

  // Windows NSIS 安装器会自动退出并重启当前应用；非 Windows 显式调 relaunch
  if (!/Windows/i.test(navigator.userAgent)) {
    const { relaunch } = await import('@tauri-apps/plugin-process');
    await relaunch();
  }
}

export async function clearPendingUpdate(): Promise<void> {
  await releaseActiveTauriUpdate();
}

export async function getLocalBackendConfig(): Promise<BackendDirStatus | null> {
  if (!isTauriRuntime()) return null;
  const { invoke } = await import('@tauri-apps/api/core');
  return invoke<BackendDirStatus>('get_local_backend_config');
}

export async function pickLocalBackendDir(): Promise<BackendDirStatus | null> {
  if (!isTauriRuntime()) {
    throw new Error('网页版不支持打开本地目录选择框');
  }
  const { invoke } = await import('@tauri-apps/api/core');
  return invoke<BackendDirStatus | null>('pick_local_backend_dir');
}

export async function resetLocalBackendDir(): Promise<BackendDirStatus | null> {
  if (!isTauriRuntime()) return null;
  const { invoke } = await import('@tauri-apps/api/core');
  return invoke<BackendDirStatus>('reset_local_backend_dir');
}

export async function startLocalBackend(): Promise<StartBackendResult> {
  if (!isTauriRuntime()) {
    return {
      ok: false,
      errorKind: 'WEB_UNSUPPORTED',
      stage: 'checking_docker',
      message: '当前为网页版，无法直接启动本机 Docker。',
      detail: '请打开 OpsPilot 桌面客户端点击「一键启动后端」，或在本地启动后再点「重新检测」。',
      projectDir: null,
      dockerStarted: false,
      usesDemoCompose: false,
    };
  }
  const { invoke } = await import('@tauri-apps/api/core');
  return invoke<StartBackendResult>('start_local_backend');
}

export async function listenLocalBackendProgress(
  onProgress: (event: BackendProgressEvent) => void,
): Promise<() => void> {
  if (!isTauriRuntime()) return () => {};
  const { listen } = await import('@tauri-apps/api/event');
  const unlisten = await listen<BackendProgressEvent>('local-backend://progress', (evt) => {
    if (evt.payload?.stage) {
      onProgress(evt.payload);
    }
  });
  return () => {
    unlisten();
  };
}

export interface StandaloneStatus {
  available: boolean;
  running: boolean;
  port: number | null;
  baseUrl: string | null;
  dataDir: string;
  logFile: string;
  secretsPath: string;
  sidecarDir: string | null;
  llmConfigured: boolean;
  uninstallNote: string;
}

export interface StandaloneSession {
  ok: boolean;
  port: number;
  baseUrl: string;
  token: string;
  username: string;
  role: 'VIEWER' | 'ONCALL_SRE' | 'ADMIN';
}

export interface StandaloneStartResult {
  ok: boolean;
  alreadyRunning: boolean;
  errorKind: StartBackendResult['errorKind'];
  stage: string;
  message: string;
  detail: string | null;
  port: number | null;
  baseUrl: string | null;
  dataDir: string;
  llmConfigured: boolean;
  authToken?: string | null;
  authUsername?: string | null;
  authRole?: string | null;
}

export interface LlmSettingsView {
  supported: boolean;
  configured: boolean;
  baseUrl: string;
  model: string;
  keyHint: string;
  secretsPath: string;
}

export async function getStandaloneStatus(): Promise<StandaloneStatus | null> {
  if (!isTauriRuntime()) return null;
  try {
    const { invoke } = await import('@tauri-apps/api/core');
    return await invoke<StandaloneStatus>('get_standalone_status');
  } catch {
    return null;
  }
}

export async function getStandaloneSession(): Promise<StandaloneSession | null> {
  if (!isTauriRuntime()) return null;
  try {
    const { invoke } = await import('@tauri-apps/api/core');
    return await invoke<StandaloneSession>('get_standalone_session');
  } catch {
    return null;
  }
}

export async function startStandaloneBackend(): Promise<StandaloneStartResult> {
  if (!isTauriRuntime()) {
    return {
      ok: false,
      alreadyRunning: false,
      errorKind: 'WEB_UNSUPPORTED',
      stage: 'locating',
      message: '网页版无法直接启动本机服务。',
      detail: '请下载安装桌面客户端，或使用 Docker 版服务。',
      port: null,
      baseUrl: null,
      dataDir: '',
      llmConfigured: false,
    };
  }
  const { invoke } = await import('@tauri-apps/api/core');
  return invoke<StandaloneStartResult>('start_standalone_backend');
}

export async function restartStandaloneBackend(): Promise<StandaloneStartResult> {
  if (!isTauriRuntime()) {
    return startStandaloneBackend();
  }
  const { invoke } = await import('@tauri-apps/api/core');
  return invoke<StandaloneStartResult>('restart_standalone_backend');
}

export async function getLlmSettings(): Promise<LlmSettingsView | null> {
  if (!isTauriRuntime()) return null;
  try {
    const { invoke } = await import('@tauri-apps/api/core');
    return await invoke<LlmSettingsView>('get_llm_settings');
  } catch {
    return null;
  }
}

export async function saveLlmSettings(params: {
  apiKey?: string;
  baseUrl?: string;
  model?: string;
}): Promise<LlmSettingsView> {
  const { invoke } = await import('@tauri-apps/api/core');
  return invoke<LlmSettingsView>('save_llm_settings', {
    apiKey: params.apiKey ?? null,
    baseUrl: params.baseUrl ?? null,
    model: params.model ?? null,
  });
}

export async function clearLlmApiKey(): Promise<LlmSettingsView> {
  const { invoke } = await import('@tauri-apps/api/core');
  return invoke<LlmSettingsView>('clear_llm_api_key');
}

export async function setDesktopNotifyEnabled(enabled: boolean): Promise<void> {
  if (!isTauriRuntime()) return;
  try {
    const { invoke } = await import('@tauri-apps/api/core');
    await invoke('set_notify_enabled', { enabled });
  } catch {
    // 忽略旧版桌面壳不支持的命令
  }
}

export async function listenStandaloneTicketsChanged(onChanged: () => void): Promise<() => void> {
  if (!isTauriRuntime()) return () => {};
  try {
    const { listen } = await import('@tauri-apps/api/event');
    const unlisten = await listen('standalone://tickets-changed', () => {
      onChanged();
    });
    return () => {
      unlisten();
    };
  } catch {
    return () => {};
  }
}

export async function getAutostartEnabled(): Promise<boolean> {
  if (!isTauriRuntime()) return false;
  try {
    const { invoke } = await import('@tauri-apps/api/core');
    return await invoke<boolean>('get_autostart_enabled');
  } catch {
    return false;
  }
}

export async function setAutostartEnabled(enabled: boolean): Promise<boolean> {
  const { invoke } = await import('@tauri-apps/api/core');
  return invoke<boolean>('set_autostart_enabled', { enabled });
}

export async function quitDesktopApp(): Promise<void> {
  if (!isTauriRuntime()) return;
  const { invoke } = await import('@tauri-apps/api/core');
  await invoke('quit_app');
}
