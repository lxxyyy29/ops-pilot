import {
  AlertTriangle,
  CheckCircle2,
  FolderOpen,
  Play,
  RefreshCw,
  ServerOff,
  Settings,
  Sparkles,
} from 'lucide-react';
import {
  STANDALONE_STARTUP_STEPS,
  STARTUP_STEPS,
  buildFailureGuidance,
  getStageProgressPercent,
  getStageStepIndex,
  type BackendErrorKind,
  type BackendStartupStage,
} from '../utils/localBackend';

export interface BackendOfflineScreenProps {
  stage: BackendStartupStage;
  statusMessage: string;
  errorKind: BackendErrorKind | null;
  errorMessage: string | null;
  errorDetail: string | null;
  rechecking: boolean;
  isDesktop: boolean;
  isStandalone?: boolean;
  projectDirPath: string | null;
  onStartBackend: () => void;
  onPickProjectDir: () => void;
  onRecheck: () => void;
  onEnterDemo: () => void;
  onOpenSettings: () => void;
}

export function BackendOfflineScreen({
  stage,
  statusMessage,
  errorKind,
  errorMessage,
  errorDetail,
  rechecking,
  isDesktop,
  isStandalone = false,
  projectDirPath,
  onStartBackend,
  onPickProjectDir,
  onRecheck,
  onEnterDemo,
  onOpenSettings,
}: BackendOfflineScreenProps) {
  const steps = isStandalone ? STANDALONE_STARTUP_STEPS : STARTUP_STEPS;
  const starting =
    stage === 'locating' ||
    stage === 'checking_docker' ||
    stage === 'starting_docker' ||
    stage === 'starting_stack' ||
    stage === 'waiting_health';
  const failed = stage === 'failed';
  const ready = stage === 'ready';
  const progressPct = getStageProgressPercent(stage);
  const stepIndex = getStageStepIndex(stage);
  const guidance = failed ? buildFailureGuidance(errorKind, errorMessage, errorDetail) : null;

  const handleGuidancePrimary = () => {
    if (!guidance) return;
    if (guidance.primaryAction === 'pick_dir') {
      onPickProjectDir();
      return;
    }
    if (guidance.primaryAction === 'recheck') {
      onRecheck();
      return;
    }
    if (guidance.primaryAction === 'open_settings') {
      onOpenSettings();
      return;
    }
    onStartBackend();
  };

  return (
    <section
      className="ops-offline-backdrop"
      aria-labelledby="ops-offline-title"
      aria-describedby="ops-offline-desc"
      data-testid="backend-offline-screen"
    >
      <div className="ops-offline-card">
        <div className="ops-offline-icon" aria-hidden="true">
          {ready ? (
            <CheckCircle2 size={24} className="text-mint" />
          ) : (
            <ServerOff size={24} className={failed ? 'text-flame' : 'text-volt'} />
          )}
        </div>

        <h1 id="ops-offline-title" className="ops-offline-title">
          {isStandalone
            ? starting
              ? '正在启动本地服务'
              : ready
                ? '本地服务已就绪'
                : '本地服务还没启动'
            : '后端还没启动'}
        </h1>
        <p id="ops-offline-desc" className="ops-offline-desc">
          {isStandalone ? (
            <>
              不用装 Docker、不用配环境，数据只存在你电脑上。
              <br />
              卸载软件不会删除你的项目与工单数据。
            </>
          ) : (
            <>
              本地服务没在运行，可能是 Docker 停了。
              <br />
              点下面按钮就能启动，不用自己开终端。
            </>
          )}
        </p>

        {(starting || ready) && (
          <div
            className="ops-offline-progress"
            role="status"
            aria-live="polite"
            data-testid="backend-offline-progress"
          >
            <div className="ops-offline-progress-head">
              <span className="inline-flex items-center gap-2 min-w-0">
                {starting && <progress className="ops-offline-spinner" aria-label="正在启动后端" />}
                <span className="truncate">{statusMessage || '正在启动本地后端服务…'}</span>
              </span>
              {progressPct !== null && (
                <span className="ops-mono text-volt shrink-0">{progressPct}%</span>
              )}
            </div>
            <progress
              className="ops-offline-meter"
              aria-label="后端启动进度"
              max={100}
              value={progressPct ?? undefined}
            />
            <ol className="ops-offline-steps" aria-label="启动阶段">
              {steps.map((step, idx) => {
                const done = stepIndex > idx || ready;
                const current = stepIndex === idx && starting;
                return (
                  <li
                    key={step.key}
                    className={`ops-offline-step ${done ? 'is-done' : current ? 'is-current' : ''}`}
                  >
                    <span className="ops-offline-step-dot" aria-hidden="true" />
                    <span>{step.label}</span>
                  </li>
                );
              })}
            </ol>
          </div>
        )}

        {failed && guidance && (
          <div
            className="ops-offline-error"
            role="alert"
            data-testid="backend-offline-error"
            data-error-kind={errorKind ?? 'START_FAILED'}
          >
            <AlertTriangle size={16} className="shrink-0 mt-0.5" aria-hidden="true" />
            <div className="min-w-0 flex flex-col gap-1">
              <div className="ops-offline-error-title">{guidance.title}</div>
              <div className="ops-offline-error-msg">{guidance.summary}</div>
              <div className="ops-offline-error-hint">{guidance.hint}</div>
              {projectDirPath && errorKind === 'DIR_MISSING' && (
                <div className="ops-offline-error-path ops-mono truncate" title={projectDirPath}>
                  当前检查路径：{projectDirPath}
                </div>
              )}
            </div>
          </div>
        )}

        {!starting && !failed && !ready && statusMessage && (
          <div
            className="ops-offline-note"
            role="status"
            aria-live="polite"
            data-testid="backend-offline-note"
          >
            {statusMessage}
          </div>
        )}

        <div className="ops-offline-actions">
          {failed && guidance ? (
            <button
              type="button"
              className="ops-btn-volt ops-offline-primary"
              data-testid="backend-offline-primary-btn"
              onClick={handleGuidancePrimary}
            >
              {guidance.primaryAction === 'pick_dir' ? (
                <FolderOpen size={15} aria-hidden="true" />
              ) : guidance.primaryAction === 'recheck' ? (
                <RefreshCw size={15} aria-hidden="true" />
              ) : (
                <Play size={15} aria-hidden="true" />
              )}
              <span>{guidance.primaryLabel}</span>
            </button>
          ) : (
            <button
              type="button"
              className="ops-btn-volt ops-offline-primary"
              data-testid="backend-offline-start-btn"
              disabled={starting || ready || rechecking}
              onClick={onStartBackend}
            >
              {starting ? (
                <RefreshCw size={15} className="motion-safe:animate-spin" aria-hidden="true" />
              ) : (
                <Play size={15} aria-hidden="true" />
              )}
              <span>
                {starting
                  ? isStandalone
                    ? '正在启动本地服务…'
                    : '正在启动后端…'
                  : ready
                    ? '已就绪'
                    : isStandalone
                      ? '启动本地服务'
                      : '一键启动后端'}
              </span>
            </button>
          )}

          <div className="ops-offline-secondary">
            <button
              type="button"
              className="ops-btn-ghost ops-offline-sec-btn"
              data-testid="backend-offline-demo-btn"
              disabled={starting}
              onClick={onEnterDemo}
            >
              <Sparkles size={14} aria-hidden="true" />
              <span>先看演示</span>
            </button>
            {failed && guidance?.primaryAction === 'recheck' ? (
              <button
                type="button"
                className="ops-btn-ghost ops-offline-sec-btn"
                data-testid="backend-offline-retry-btn"
                disabled={starting}
                onClick={onStartBackend}
              >
                <Play size={14} aria-hidden="true" />
                <span>重试启动</span>
              </button>
            ) : (
              <button
                type="button"
                className="ops-btn-ghost ops-offline-sec-btn"
                data-testid="backend-offline-recheck-btn"
                disabled={starting || rechecking}
                onClick={onRecheck}
              >
                <RefreshCw size={14} className={rechecking ? 'motion-safe:animate-spin' : ''} aria-hidden="true" />
                <span>{rechecking ? '正在检测…' : '重新检测'}</span>
              </button>
            )}
          </div>

          <div className="ops-offline-foot">
            {isDesktop && !isStandalone && (
              <button
                type="button"
                className="ops-offline-link"
                disabled={starting}
                onClick={onPickProjectDir}
              >
                <FolderOpen size={12} aria-hidden="true" />
                <span>选择项目文件夹</span>
              </button>
            )}
            <button
              type="button"
              className="ops-offline-link"
              disabled={starting}
              onClick={onOpenSettings}
            >
              <Settings size={12} aria-hidden="true" />
              <span>修改连接地址</span>
            </button>
          </div>
        </div>
      </div>
    </section>
  );
}
