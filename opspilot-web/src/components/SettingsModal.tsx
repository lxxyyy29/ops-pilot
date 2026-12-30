import { Alert, Button, Input, Modal, Popconfirm, Switch } from 'antd';
import {
  BellRing,
  CheckCircle2,
  Copy,
  ExternalLink,
  FolderOpen,
  Github,
  Globe,
  Info,
  Power,
  RefreshCw,
  Server,
} from 'lucide-react';
import { useEffect, useState } from 'react';
import {
  APP_VERSION,
  REPO_URL,
  checkForUpdates,
  getAutostartEnabled,
  getLocalBackendConfig,
  getStandaloneStatus,
  installUpdate,
  isDesktopApp,
  openExternalUrl,
  pickLocalBackendDir,
  quitDesktopApp,
  resetLocalBackendDir,
  setAutostartEnabled,
  type BackendDirStatus,
  type StandaloneStatus,
  type UpdateInfo,
} from '../api/desktopBridge';
import { getApiBaseUrl, probeBackendHealth, setApiBaseUrl } from '../api/opspilotApi';
import { StandaloneSettingsSection } from './StandaloneSettingsSection';

interface SettingsModalProps {
  open: boolean;
  onCancel: () => void;
  onSaved: (baseUrl: string, online: boolean) => void;
  notifyOn?: boolean;
  onToggleNotify?: (enabled: boolean) => void | Promise<void>;
  onShowToast?: (msg: string) => void;
  onOpenUpdateModal?: (info: UpdateInfo) => void;
  isAdmin?: boolean;
  onRestartStandalone?: () => Promise<void>;
  onSwitchToStandalone?: () => Promise<void>;
}

const QUICK_START_COMMAND = 'docker compose -f docker-compose.yml -f docker-compose.demo.yml up -d --build';

function isStandaloneLoopbackUrl(raw: string): boolean {
  const trimmed = raw.trim();
  if (!trimmed) return true;
  return /^http:\/\/(127\.0\.0\.1|localhost):(18089|1809\d|1810\d)(\/|$)/i.test(trimmed);
}

export function SettingsModal({
  open,
  onCancel,
  onSaved,
  notifyOn = false,
  onToggleNotify,
  onShowToast,
  onOpenUpdateModal,
  isAdmin = false,
  onRestartStandalone,
  onSwitchToStandalone,
}: SettingsModalProps) {
  const [baseUrl, setBaseUrl] = useState('');
  const [testing, setTesting] = useState(false);
  const [switchingStandalone, setSwitchingStandalone] = useState(false);
  const [status, setStatus] = useState<{ ok: boolean; msg: string } | null>(null);

  const [checkingUpdate, setCheckingUpdate] = useState(false);
  const [installingUpdate, setInstallingUpdate] = useState(false);
  const [updateInfo, setUpdateInfo] = useState<UpdateInfo | null>(null);
  const [updateError, setUpdateError] = useState<string | null>(null);
  const [copiedCommand, setCopiedCommand] = useState(false);
  const [projectDirStatus, setProjectDirStatus] = useState<BackendDirStatus | null>(null);
  const [standaloneStatus, setStandaloneStatus] = useState<StandaloneStatus | null>(null);
  const [pickingDir, setPickingDir] = useState(false);
  const [autostartOn, setAutostartOn] = useState(false);
  const [autostartBusy, setAutostartBusy] = useState(false);

  const hideDockerOnlySections = Boolean(
    isDesktopApp() && standaloneStatus?.available && isStandaloneLoopbackUrl(baseUrl || getApiBaseUrl()),
  );

  useEffect(() => {
    if (open) {
      setBaseUrl(getApiBaseUrl());
      setStatus(null);
      setUpdateInfo(null);
      setUpdateError(null);
      setCopiedCommand(false);
      if (isDesktopApp()) {
        getStandaloneStatus()
          .then((st) => setStandaloneStatus(st))
          .catch(() => setStandaloneStatus(null));
        getLocalBackendConfig()
          .then((cfg) => setProjectDirStatus(cfg))
          .catch(() => setProjectDirStatus(null));
        getAutostartEnabled()
          .then((enabled) => setAutostartOn(Boolean(enabled)))
          .catch(() => setAutostartOn(false));
      }
    }
  }, [open]);

  const handlePickProjectDir = async () => {
    setPickingDir(true);
    try {
      const next = await pickLocalBackendDir();
      if (!next) return;
      setProjectDirStatus(next);
      onShowToast?.(next.valid ? '已更新并记住 OpsPilot 项目目录' : next.reason || '该目录不是有效的 OpsPilot 项目');
    } catch (err) {
      onShowToast?.(err instanceof Error ? err.message : '选择文件夹失败');
    } finally {
      setPickingDir(false);
    }
  };

  const handleResetProjectDir = async () => {
    try {
      const next = await resetLocalBackendDir();
      setProjectDirStatus(next);
      onShowToast?.('已恢复默认项目目录');
    } catch (err) {
      onShowToast?.(err instanceof Error ? err.message : '恢复默认目录失败');
    }
  };

  const handleToggleAutostart = async (checked: boolean) => {
    setAutostartBusy(true);
    try {
      const next = await setAutostartEnabled(checked);
      setAutostartOn(Boolean(next));
      onShowToast?.(next ? '已开启开机自启' : '已关闭开机自启');
    } catch (err) {
      onShowToast?.(err instanceof Error ? err.message : '修改开机自启失败');
    } finally {
      setAutostartBusy(false);
    }
  };

  const handleTest = async () => {
    setTesting(true);
    setStatus(null);
    try {
      // 直接探测输入框地址，不先写存储：测试失败不会把坏地址留成默认
      const result = await probeBackendHealth(baseUrl);
      setStatus({
        ok: result.ok,
        msg: result.ok
          ? result.detail
          : `连不上 ${result.baseUrl || '同源反代'}：${result.detail}。演示栈填 http://127.0.0.1:18088；8080 仅本机直跑后端时可用；云端填 https://你的域名`,
      });
    } finally {
      setTesting(false);
    }
  };

  const handleSave = async () => {
    setTesting(true);
    setApiBaseUrl(baseUrl);
    try {
      const result = await probeBackendHealth(baseUrl);
      onSaved(getApiBaseUrl(), result.ok);
    } finally {
      setTesting(false);
    }
  };

  const handleSwitchStandalone = async () => {
    if (!onSwitchToStandalone) return;
    setSwitchingStandalone(true);
    try {
      await onSwitchToStandalone();
    } finally {
      setSwitchingStandalone(false);
    }
  };

  const handleCheckUpdate = async () => {
    setCheckingUpdate(true);
    setUpdateInfo(null);
    setUpdateError(null);
    try {
      const info = await checkForUpdates(APP_VERSION);
      setUpdateInfo(info);
      if (info.hasUpdate && onOpenUpdateModal) {
        onOpenUpdateModal(info);
      }
    } catch (err) {
      setUpdateError(err instanceof Error ? err.message : String(err));
    } finally {
      setCheckingUpdate(false);
    }
  };

  const handleInstallUpdate = async () => {
    if (!updateInfo) return;
    setInstallingUpdate(true);
    setUpdateError(null);
    try {
      onShowToast?.(`正在下载 v${updateInfo.latest} 并校验，完成后将自动安装重启…`);
      await installUpdate(updateInfo);
    } catch (err) {
      setUpdateError(err instanceof Error ? err.message : String(err));
      setInstallingUpdate(false);
    }
  };

  const handleCopyCommand = async () => {
    try {
      await navigator.clipboard.writeText(QUICK_START_COMMAND);
      setCopiedCommand(true);
      onShowToast?.('已复制本地后端启动命令');
      window.setTimeout(() => setCopiedCommand(false), 1800);
    } catch {
      onShowToast?.('复制失败，请手动选中命令复制');
    }
  };

  return (
    <Modal
      open={open}
      onCancel={onCancel}
      footer={null}
      width={520}
      destroyOnClose
      title={
        <div className="flex items-center gap-2 text-ink-1">
          <Server size={16} className="text-volt" aria-hidden="true" />
          <span className="ops-display tracking-[0.02em]">设置 · 后端连接与关于</span>
        </div>
      }
    >
      <div className="ops-settings-body scroller">
        <p className="text-[13px] leading-relaxed text-ink-3 m-0">
          {hideDockerOnlySections
            ? '当前运行于免 Docker 单机版，无需安装 Docker 或填写项目目录。如需连接团队 Docker/云端服务器，在下方填入地址保存即可。'
            : (
                <>
                  {onSwitchToStandalone ? '本机已内置单机服务，点下方「本机单机服务」即可免 Docker 一键切换。' : ''}
                  端口口径：演示栈填 <code>http://127.0.0.1:18088</code>（桌面端未配置时自动探测 18088 → 8080 → 80）；
                  <code>8080</code> 仅本机直跑后端（mvn spring-boot:run）时可用，Docker 部署不映射该端口；
                  标准栈为 <code>http://127.0.0.1:80</code>；云端填 <code>https://你的域名</code>。留空=同源反代（浏览器打开 Web 版时用）。
                </>
              )}
        </p>

        <div className="flex flex-col gap-3">
          <div>
            <label className="block text-[12px] text-ink-3 mb-1" htmlFor="opspilot-api-base">
              API Base URL
            </label>
            <Input
              id="opspilot-api-base"
              aria-label="API Base URL 后端地址"
              prefix={<Globe size={14} className="text-ink-3" aria-hidden="true" />}
              value={baseUrl}
              onChange={(e) => setBaseUrl(e.target.value)}
              placeholder="例如：http://127.0.0.1:18088 或 https://ops.example.com"
            />
          </div>

          <div className="flex flex-wrap gap-2">
            {onSwitchToStandalone && (
              <Button
                size="small"
                type="primary"
                loading={switchingStandalone}
                data-testid="switch-to-standalone-btn"
                onClick={() => void handleSwitchStandalone()}
              >
                本机单机服务
              </Button>
            )}
            <Button size="small" onClick={() => setBaseUrl('http://127.0.0.1:18088')}>
              {onSwitchToStandalone ? '演示栈 :18088' : '演示栈 :18088（推荐）'}
            </Button>
            <Button size="small" onClick={() => setBaseUrl('http://127.0.0.1:8080')}>本机直跑 :8080</Button>
            <Button size="small" onClick={() => setBaseUrl('http://127.0.0.1:80')}>标准栈 :80</Button>
            <Button size="small" onClick={() => setBaseUrl('')}>同源反代（留空）</Button>
          </div>

          {status && (
            <Alert
              type={status.ok ? 'success' : 'warning'}
              showIcon
              icon={status.ok ? <CheckCircle2 size={14} /> : undefined}
              message={status.msg}
            />
          )}

          <div className="flex items-center justify-end gap-2">
            <Button onClick={handleTest} loading={testing}>测试连通性</Button>
            <Button type="primary" onClick={handleSave} loading={testing}>保存并检测</Button>
          </div>
        </div>

        <div className="ops-settings-divider" aria-hidden="true" />

        <div className="ops-settings-block">
          <div className="flex items-start justify-between gap-3">
            <div className="min-w-0">
              <div className="ops-settings-title">
                <BellRing size={14} className="text-volt shrink-0" aria-hidden="true" />
                <span>系统通知</span>
              </div>
              <p className="ops-settings-desc">
                直连模式下收到等你确认的审批、根因报告或新工单时，通过系统通知提醒你；桌面端使用 Windows 原生通知，演示模式不发送。
              </p>
            </div>
            <Switch
              size="small"
              checked={notifyOn}
              aria-label="系统通知开关"
              onChange={(checked) => {
                void onToggleNotify?.(checked);
              }}
            />
          </div>
          {isDesktopApp() && (
            <div className="flex items-start justify-between gap-3 pt-3 mt-3 border-t border-line-1" data-testid="autostart-row">
              <div className="min-w-0">
                <div className="ops-settings-title">
                  <Power size={14} className="text-volt shrink-0" aria-hidden="true" />
                  <span>开机自动启动</span>
                </div>
                <p className="ops-settings-desc">
                  默认关闭。开启后登录系统会自动打开 OpsPilot 并继续在后台盯梢服务。
                </p>
              </div>
              <Switch
                size="small"
                checked={autostartOn}
                loading={autostartBusy}
                aria-label="开机自动启动开关"
                data-testid="autostart-switch"
                onChange={(checked) => {
                  void handleToggleAutostart(checked);
                }}
              />
            </div>
          )}
        </div>

        <div className="ops-settings-divider" aria-hidden="true" />

        <StandaloneSettingsSection
          apiBaseUrl={baseUrl || getApiBaseUrl()}
          isAdmin={isAdmin}
          onShowToast={onShowToast}
          onRestartStandalone={onRestartStandalone}
        />

        <div className="ops-settings-divider" aria-hidden="true" />

        <div className="ops-settings-block">
          <div className="flex items-center justify-between gap-3 flex-wrap">
            <div className="min-w-0">
              <div className="ops-settings-title">
                <Info size={14} className="text-volt shrink-0" aria-hidden="true" />
                <span>关于与更新</span>
              </div>
              <p className="ops-settings-desc">
                OpsPilot <span className="ops-mono text-ink-2">v{APP_VERSION}</span> ·{' '}
                {isDesktopApp() ? '桌面客户端 (Tauri)' : 'Web / PWA 版本'}
              </p>
            </div>
            <div className="flex items-center gap-2 shrink-0">
              <Button
                size="small"
                icon={<Github size={13} aria-hidden="true" />}
                onClick={() => {
                  void openExternalUrl(REPO_URL);
                }}
              >
                GitHub
              </Button>
              <Button
                size="small"
                type="primary"
                icon={<RefreshCw size={13} aria-hidden="true" />}
                loading={checkingUpdate}
                onClick={() => {
                  void handleCheckUpdate();
                }}
              >
                检查更新
              </Button>
              {isDesktopApp() && (
                <Popconfirm
                  title="彻底退出 OpsPilot？"
                  description="彻底退出后将停止监控你的服务，期间故障不会再收到提醒。若只是想收起窗口，请关闭设置直接点窗口 ×。"
                  okText="彻底退出"
                  cancelText="留在后台"
                  okButtonProps={{ danger: true }}
                  onConfirm={() => void quitDesktopApp()}
                >
                  <Button size="small" danger data-testid="settings-quit-app-btn">
                    彻底退出
                  </Button>
                </Popconfirm>
              )}
            </div>
          </div>

          {updateInfo && (
            <Alert
              type={updateInfo.hasUpdate ? 'success' : 'info'}
              showIcon
              message={
                updateInfo.hasUpdate
                  ? `发现新版本 v${updateInfo.latest}（当前 v${updateInfo.current}）`
                  : `当前已是最新版本（v${updateInfo.current}）`
              }
              description={
                updateInfo.hasUpdate ? (
                  <div className="flex items-center justify-between gap-2 flex-wrap">
                    <span>
                      {isDesktopApp() && updateInfo.source === 'tauri-updater'
                        ? '点「立即更新」在软件内下载、校验签名并安装重启。'
                        : 'GitHub Releases 已提供新版安装包（当前版本需前往下载页更新）。'}
                    </span>
                    <span className="flex items-center gap-2">
                      {isDesktopApp() && updateInfo.source === 'tauri-updater' && (
                        <Button
                          size="small"
                          type="primary"
                          icon={<RefreshCw size={12} aria-hidden="true" />}
                          loading={installingUpdate}
                          onClick={() => {
                            void handleInstallUpdate();
                          }}
                        >
                          立即更新
                        </Button>
                      )}
                      <Button
                        size="small"
                        icon={<ExternalLink size={12} aria-hidden="true" />}
                        onClick={() => {
                          void openExternalUrl(updateInfo.releaseUrl);
                        }}
                      >
                        前往下载
                      </Button>
                    </span>
                  </div>
                ) : undefined
              }
            />
          )}
          {updateError && (
            <Alert type="warning" showIcon message={`检查更新失败：${updateError}`} />
          )}

          {!hideDockerOnlySections && (
            <>
              <div className="ops-settings-snippet">
                <code className="ops-mono">{QUICK_START_COMMAND}</code>
                <Button
                  size="small"
                  icon={copiedCommand ? <CheckCircle2 size={13} /> : <Copy size={13} />}
                  onClick={() => {
                    void handleCopyCommand();
                  }}
                >
                  {copiedCommand ? '已复制' : '复制本地后端启动命令'}
                </Button>
              </div>
              <p className="ops-settings-desc m-0">
                在仓库根目录执行上面演示栈命令可避开 80 端口冲突并预置演示数据（地址填 <code>http://127.0.0.1:18088</code>）；标准生产部署用 <code>docker compose up -d --build</code>。
              </p>
            </>
          )}

          {isDesktopApp() && !hideDockerOnlySections && (
            <div className="ops-settings-snippet" data-testid="docker-project-dir-section">
              <div className="min-w-0 flex-1">
                <div className="text-[12px] text-ink-2 font-medium">一键启动项目目录</div>
                <div className="ops-mono text-[11px] text-ink-3 truncate" title={projectDirStatus?.path || ''}>
                  {projectDirStatus?.path ? projectDirStatus.path : '未选择项目目录'}
                </div>
                {projectDirStatus && !projectDirStatus.valid && (
                  <div className="text-[11px] text-flame mt-0.5">{projectDirStatus.reason || '未找到 docker-compose.yml'}</div>
                )}
              </div>
              <div className="flex items-center gap-1.5 shrink-0">
                <Button
                  size="small"
                  icon={<FolderOpen size={13} aria-hidden="true" />}
                  loading={pickingDir}
                  onClick={() => {
                    void handlePickProjectDir();
                  }}
                >
                  选择文件夹
                </Button>
                {projectDirStatus?.configured && (
                  <Button
                    size="small"
                    onClick={() => {
                      void handleResetProjectDir();
                    }}
                  >
                    恢复默认
                  </Button>
                )}
              </div>
            </div>
          )}
        </div>

        <div className="ops-settings-divider" aria-hidden="true" />

        <div className="ops-settings-block">
          <div className="ops-settings-title">快捷键</div>
          <ul className="ops-settings-shortcuts">
            <li>
              <span className="ops-settings-keys">
                <kbd className="ops-kbd">Ctrl / ⌘</kbd>
                <kbd className="ops-kbd">K</kbd>
              </span>
              <span>打开命令面板（搜索页面、工单或操作）</span>
            </li>
            <li>
              <span className="ops-settings-keys">
                <kbd className="ops-kbd">Alt</kbd>
                <kbd className="ops-kbd">1–4</kbd>
              </span>
              <span>快速切换四个主导航页面</span>
            </li>
            <li>
              <span className="ops-settings-keys">
                <kbd className="ops-kbd">Ctrl</kbd>
                <kbd className="ops-kbd">Shift</kbd>
                <kbd className="ops-kbd">O</kbd>
              </span>
              <span>桌面端全局呼出或隐藏主窗口</span>
            </li>
          </ul>
        </div>
      </div>
    </Modal>
  );
}