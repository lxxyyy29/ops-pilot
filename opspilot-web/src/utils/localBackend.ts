/**
 * 本地后端一键启动状态机、进度与错误引导纯函数（Web / 桌面共用，便于单测）。
 */

export type BackendStartupStage =
  | 'idle'
  | 'locating'
  | 'checking_docker'
  | 'starting_docker'
  | 'starting_stack'
  | 'waiting_health'
  | 'ready'
  | 'failed';

export type BackendErrorKind =
  | 'DIR_MISSING'
  | 'DOCKER_NOT_READY'
  | 'SIDECAR_MISSING'
  | 'PORT_EXHAUSTED'
  | 'JVM_EXITED'
  | 'START_FAILED'
  | 'WEB_UNSUPPORTED'
  | 'TIMEOUT'
  | 'BUSY';

export type BackendLaunchMode = 'standalone' | 'docker';

export interface BackendDirStatus {
  path: string;
  configured: boolean;
  valid: boolean;
  hasDemoCompose: boolean;
  defaultPath: string;
  reason: string | null;
}

export interface BackendProgressEvent {
  stage: Exclude<BackendStartupStage, 'idle' | 'ready' | 'failed'>;
  message: string;
}

export interface StartBackendResult {
  ok: boolean;
  errorKind: BackendErrorKind | null;
  stage: string;
  message: string;
  detail: string | null;
  projectDir: string | null;
  dockerStarted: boolean;
  usesDemoCompose: boolean;
}

export const STANDALONE_STARTUP_STEPS: Array<{
  key: 'locating' | 'checking_docker' | 'starting_stack' | 'waiting_health';
  label: string;
}> = [
  { key: 'locating', label: '检查自带组件' },
  { key: 'checking_docker', label: '准备数据目录' },
  { key: 'starting_stack', label: '启动本地服务' },
  { key: 'waiting_health', label: '等待服务就绪' },
];

export const STARTUP_STEPS: Array<{
  key: 'locating' | 'checking_docker' | 'starting_stack' | 'waiting_health';
  label: string;
}> = [
  { key: 'locating', label: '定位项目目录' },
  { key: 'checking_docker', label: '检查 Docker 服务' },
  { key: 'starting_stack', label: '启动本地服务' },
  { key: 'waiting_health', label: '等待后端就绪' },
];

export const STAGE_MESSAGES: Record<BackendStartupStage, string> = {
  idle: '',
  locating: '正在检查项目目录…',
  checking_docker: '正在检查 Docker 服务状态…',
  starting_docker: '正在打开 Docker Desktop，等待引擎就绪…',
  starting_stack: '正在启动本地后端服务…',
  waiting_health: '服务已启动，正在等待后端准备完成…',
  ready: '后端已就绪，正在进入工作台…',
  failed: '启动未完成',
};

export function getStageStepIndex(stage: BackendStartupStage): number {
  if (stage === 'locating') return 0;
  if (stage === 'checking_docker' || stage === 'starting_docker') return 1;
  if (stage === 'starting_stack') return 2;
  if (stage === 'waiting_health') return 3;
  if (stage === 'ready') return 4;
  return -1;
}

export function getStageProgressPercent(stage: BackendStartupStage): number | null {
  switch (stage) {
    case 'locating':
      return 15;
    case 'checking_docker':
      return 32;
    case 'starting_docker':
      return 48;
    case 'starting_stack':
      return 68;
    case 'waiting_health':
      return 86;
    case 'ready':
      return 100;
    default:
      return null;
  }
}

export function shouldShowOfflineOnStartup(
  savedMode: string | null | undefined,
  hasToken: boolean,
): boolean {
  if (savedMode === 'demo') return false;
  return savedMode === 'live' || hasToken;
}

export interface FailureGuidance {
  title: string;
  summary: string;
  hint: string;
  primaryAction: 'retry' | 'pick_dir' | 'open_settings' | 'recheck';
  primaryLabel: string;
}

export function buildFailureGuidance(
  kind: BackendErrorKind | null | undefined,
  message?: string | null,
  detail?: string | null,
): FailureGuidance {
  const safeMsg = (message ?? '').trim();
  const safeDetail = (detail ?? '').trim();
  if (kind === 'SIDECAR_MISSING') {
    return {
      title: '缺少内置运行组件',
      summary: safeMsg || '安装包里没有找到本地服务运行组件。',
      hint: safeDetail || '请重新下载完整安装包，或点击「修改连接地址」连接 Docker/云端服务器。',
      primaryAction: 'open_settings',
      primaryLabel: '修改连接地址',
    };
  }
  if (kind === 'PORT_EXHAUSTED') {
    return {
      title: '本地端口被占满',
      summary: safeMsg || '没能找到可用的本机空闲端口（18089~18109）。',
      hint: safeDetail || '请关闭占用这些端口的程序后点「重试启动」。',
      primaryAction: 'retry',
      primaryLabel: '重试启动',
    };
  }
  if (kind === 'JVM_EXITED') {
    return {
      title: '本地服务启动后意外退出',
      summary: safeMsg || '内置服务没能完成启动。',
      hint: safeDetail || '可点「重试启动」，或在「设置」中查看日志文件路径。',
      primaryAction: 'retry',
      primaryLabel: '重试启动',
    };
  }
  if (kind === 'DIR_MISSING') {
    return {
      title: '找不到 OpsPilot 项目目录',
      summary: safeMsg || '没在默认位置找到可启动的项目文件。',
      hint: '点下面「选择项目文件夹」指一次项目根目录，以后会自动记住。',
      primaryAction: 'pick_dir',
      primaryLabel: '选择项目文件夹',
    };
  }
  if (kind === 'DOCKER_NOT_READY') {
    return {
      title: 'Docker 还没准备好',
      summary: safeMsg || 'Docker Desktop 没有运行，或引擎还没完全启动。',
      hint: '请先打开 Docker Desktop，等它显示正在运行后再点「重试启动」。',
      primaryAction: 'retry',
      primaryLabel: '重试启动',
    };
  }
  if (kind === 'WEB_UNSUPPORTED') {
    return {
      title: '当前为网页版，无法自动拉起 Docker',
      summary: '浏览器没有权限直接启动你电脑上的本地服务。',
      hint: '请打开 OpsPilot 桌面客户端点击「一键启动后端」，或在本地启动后再点「重新检测」。',
      primaryAction: 'recheck',
      primaryLabel: '重新检测',
    };
  }
  if (kind === 'TIMEOUT') {
    return {
      title: '等待后端就绪超时',
      summary: safeMsg || '服务已经开始启动，但等了较久还没响应。',
      hint: '首次启动或电脑较忙时可能慢一些，可稍等片刻点「重新检测」或重试。',
      primaryAction: 'recheck',
      primaryLabel: '重新检测',
    };
  }
  if (kind === 'BUSY') {
    return {
      title: '正在启动中',
      summary: safeMsg || '上一次启动还在进行，请稍候片刻。',
      hint: '等待几秒后再点「重新检测」确认状态。',
      primaryAction: 'recheck',
      primaryLabel: '重新检测',
    };
  }
  return {
    title: '启动没有成功',
    summary: safeMsg || '本地服务启动时遇到问题。',
    hint: safeDetail || '请检查端口是否被占用或 Docker 是否正常，然后点「重试启动」。',
    primaryAction: 'retry',
    primaryLabel: '重试启动',
  };
}
