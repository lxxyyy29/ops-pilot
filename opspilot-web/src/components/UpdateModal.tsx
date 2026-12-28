import { AlertTriangle, Download, RefreshCw, Sparkles, X } from 'lucide-react';
import { useEffect, useId, useRef, type SyntheticEvent } from 'react';
import {
  openExternalUrl,
  type UpdateInfo,
  type UpdateProgress,
} from '../api/desktopBridge';

interface UpdateModalProps {
  open: boolean;
  updateInfo: UpdateInfo | null;
  installing: boolean;
  progress: UpdateProgress | null;
  error: string | null;
  onDismiss: () => void;
  onInstall: () => void;
}

function progressLabel(progress: UpdateProgress | null): string {
  if (!progress) return '正在连接更新服务器…';
  if (progress.phase === 'verifying') return '下载完成，正在校验签名并准备安装…';
  if (progress.phase === 'restarting') return '正在启动安装程序并重启 OpsPilot…';
  if (progress.percent !== null) return `正在下载更新… ${progress.percent}%`;
  const mb = (progress.downloadedBytes / (1024 * 1024)).toFixed(1);
  return `正在下载更新… ${mb} MB`;
}

export function UpdateModal({
  open,
  updateInfo,
  installing,
  progress,
  error,
  onDismiss,
  onInstall,
}: UpdateModalProps) {
  const dialogRef = useRef<HTMLDialogElement | null>(null);
  const laterBtnRef = useRef<HTMLButtonElement | null>(null);
  const titleId = useId();
  const descId = useId();

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open && updateInfo) {
      if (!dialog.open) {
        dialog.showModal();
        // React JSX autoFocus runs on mount while dialog is closed; focus safe button on open
        laterBtnRef.current?.focus();
      }
    } else if (dialog.open) {
      dialog.close();
    }
  }, [open, updateInfo]);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog || 'closedBy' in HTMLDialogElement.prototype) return;
    const isOutside = (e: PointerEvent) => {
      const r = dialog.getBoundingClientRect();
      return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
    };
    let pressedOutside = false;
    const onDown = (e: PointerEvent) => {
      pressedOutside = !installing && isOutside(e);
    };
    const onUp = (e: PointerEvent) => {
      if (!installing && pressedOutside && isOutside(e)) dialog.close('dismiss');
      pressedOutside = false;
    };
    dialog.addEventListener('pointerdown', onDown);
    dialog.addEventListener('pointerup', onUp);
    return () => {
      dialog.removeEventListener('pointerdown', onDown);
      dialog.removeEventListener('pointerup', onUp);
    };
  }, [installing]);

  const handleCancel = (e: SyntheticEvent<HTMLDialogElement>) => {
    if (installing) {
      e.preventDefault();
    }
  };

  const handleClose = () => {
    const dialog = dialogRef.current;
    if (dialog) dialog.returnValue = '';
    if (!installing) onDismiss();
  };

  const handleDismissClick = () => {
    if (installing) return;
    if (dialogRef.current?.open) dialogRef.current.close('later');
    else onDismiss();
  };

  const summary = updateInfo?.summaryLines ?? [];
  const canInAppInstall = updateInfo?.source === 'tauri-updater';

  return (
    <dialog
      ref={dialogRef}
      className="ops-dialog ops-dialog-update"
      aria-labelledby={titleId}
      aria-describedby={descId}
      onCancel={handleCancel}
      onClose={handleClose}
      {...({ closedby: installing ? 'none' : 'any' } as Record<string, string>)}
    >
      <div className="ops-update-head">
        <div className="flex items-center gap-3 min-w-0">
          <span className="ops-update-icon" aria-hidden="true">
            <Sparkles size={18} />
          </span>
          <div className="min-w-0">
            <h1 id={titleId} className="ops-update-title">
              发现新版本
            </h1>
            <p className="ops-update-sub">
              {canInAppInstall
                ? '已通过官方清单检查，支持软件内签名校验更新'
                : '检测到新版本发布，可前往下载页更新'}
            </p>
          </div>
        </div>
        <button
          type="button"
          className="ops-dialog-close"
          aria-label="关闭更新提示"
          disabled={installing}
          onClick={handleDismissClick}
        >
          <X size={16} aria-hidden="true" />
        </button>
      </div>

      <div id={descId} className="ops-update-body">
        {updateInfo && (
          <>
            <div className="ops-update-versions" aria-label="版本对比">
              <span className="ops-update-ver ops-update-ver-old ops-mono">
                v{updateInfo.current}
              </span>
              <span className="ops-update-arrow" aria-hidden="true">
                →
              </span>
              <span className="ops-update-ver ops-update-ver-new ops-mono">
                v{updateInfo.latest}
              </span>
            </div>

            <div className="ops-update-notes">
              <div className="ops-update-notes-label">本次更新内容</div>
              <ul className="ops-update-notes-list">
                {summary.slice(0, 3).map((line, idx) => (
                  <li key={`${idx}-${line}`} className="ops-update-notes-item">
                    <span className="ops-update-dot" aria-hidden="true" />
                    <span>{line}</span>
                  </li>
                ))}
              </ul>
            </div>

            {installing && (
              <div className="ops-update-progress" role="status" aria-live="polite">
                <div className="flex items-center justify-between gap-2 text-[12px] text-ink-2">
                  <span>{progressLabel(progress)}</span>
                  {progress?.percent !== null && progress?.percent !== undefined && (
                    <span className="ops-mono text-volt">{progress.percent}%</span>
                  )}
                </div>
                <progress
                  className="ops-update-meter"
                  max={100}
                  value={
                    progress?.phase === 'verifying' || progress?.phase === 'restarting'
                      ? 100
                      : progress?.percent ?? undefined
                  }
                />
              </div>
            )}

            {error && (
              <div className="ops-update-error" role="alert">
                <AlertTriangle size={14} className="shrink-0 mt-0.5" aria-hidden="true" />
                <div className="min-w-0">
                  <div>{error}</div>
                  <button
                    type="button"
                    className="ops-update-link"
                    onClick={() => {
                      void openExternalUrl(updateInfo.releaseUrl);
                    }}
                  >
                    前往 GitHub 下载页手动更新
                  </button>
                </div>
              </div>
            )}
          </>
        )}
      </div>

      <div className="ops-update-foot">
        <button
          ref={laterBtnRef}
          type="button"
          className="ops-btn-ghost ops-update-btn"
          disabled={installing}
          onClick={handleDismissClick}
        >
          稍后再说
        </button>
        {canInAppInstall ? (
          <button
            type="button"
            className="ops-btn-volt ops-update-btn"
            disabled={installing}
            onClick={onInstall}
          >
            {installing ? (
              <RefreshCw size={14} className="animate-spin" aria-hidden="true" />
            ) : (
              <Download size={14} aria-hidden="true" />
            )}
            <span>{installing ? '正在更新…' : '立即更新'}</span>
          </button>
        ) : (
          <button
            type="button"
            className="ops-btn-volt ops-update-btn"
            onClick={() => {
              if (updateInfo) void openExternalUrl(updateInfo.releaseUrl);
            }}
          >
            <Download size={14} aria-hidden="true" />
            <span>前往下载</span>
          </button>
        )}
      </div>
    </dialog>
  );
}
