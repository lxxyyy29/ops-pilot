import { BookOpen, Compass, LogIn, LogOut, RefreshCw, Search, Settings, Sparkles, UserCheck } from 'lucide-react';
import { useEffect, useState } from 'react';
import { getApiBaseUrl, type AuthUser } from '../api/opspilotApi';

interface TopBarProps {
  activeView: 'command' | 'chaos' | 'resilience' | 'projects';
  mode: 'live' | 'demo';
  backendOnline: boolean;
  refreshing?: boolean;
  motionOn: boolean;
  authUser?: AuthUser | null;
  onOpenLogin?: () => void;
  onLogout?: () => void;
  onOpenSettings?: () => void;
  onOpenGuide?: () => void;
  onOpenOnboarding?: () => void;
  onOpenPalette?: () => void;
  onToggleMotion: () => void;
  onChangeMode: (mode: 'live' | 'demo') => void;
  onRefresh: () => void;
}

const VIEW_BREADCRUMBS: Record<TopBarProps['activeView'], string> = {
  command: '智能排障台',
  chaos: '故障模拟实验室',
  resilience: '系统安全防护',
  projects: '项目接入与通知',
};

function formatClock(date: Date): string {
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`;
}

export function TopBar({
  activeView,
  mode,
  backendOnline,
  refreshing = false,
  motionOn,
  authUser = null,
  onOpenLogin,
  onLogout,
  onOpenSettings,
  onOpenGuide,
  onOpenOnboarding,
  onOpenPalette,
  onToggleMotion,
  onChangeMode,
  onRefresh,
}: TopBarProps) {
  const [clockText, setClockText] = useState(() => formatClock(new Date()));
  const backendLabel = getApiBaseUrl() || '同源后端';
  const isMac =
    typeof navigator !== 'undefined' && /Mac|iPhone|iPad/i.test(navigator.platform || '');

  useEffect(() => {
    const id = window.setInterval(() => {
      setClockText(formatClock(new Date()));
    }, 1000);
    return () => window.clearInterval(id);
  }, []);

  return (
    <header className="ops-topbar">
      {/* Desktop breadcrumb */}
      <nav className="ops-breadcrumb" aria-label="当前位置">
        <span className="text-ink-3">OpsPilot</span>
        <span className="text-ink-4" aria-hidden="true">/</span>
        <span className="text-ink-1 font-medium truncate">{VIEW_BREADCRUMBS[activeView]}</span>
      </nav>

      {/* Mobile/Tablet (<=1024px) compact wordmark */}
      <div className="ops-topbar-mobile-brand">
        <span className="ops-brand-mark !w-7 !h-7 !rounded-[8px]" aria-hidden="true">
          <svg width="14" height="14" viewBox="0 0 16 16" fill="none">
            <circle cx="8" cy="8" r="6" stroke="currentColor" strokeWidth="1.2" strokeOpacity="0.45" />
            <circle cx="8" cy="8" r="2.2" fill="currentColor" />
            <path d="M8 2V4.5M14 8H11.5" stroke="currentColor" strokeWidth="1.3" strokeLinecap="round" />
          </svg>
        </span>
        <span className="ops-display text-[15px] font-semibold tracking-[-0.01em] text-ink-1">
          OpsPilot
        </span>
      </div>

      {/* Right telemetry controls: command palette + mode status lamp + auth chip + square ghost refresh + local clock */}
      <div className="ops-topbar-actions flex items-center gap-2.5 shrink-0">
        {onOpenPalette && (
          <button
            type="button"
            className="ops-palette-trigger"
            onClick={onOpenPalette}
            aria-label="打开命令面板"
            title="命令面板：搜索页面、工单或操作"
          >
            <Search size={13} aria-hidden="true" />
            <span className="ops-palette-trigger-label">命令</span>
            <kbd className="ops-kbd ops-palette-trigger-kbd">{isMac ? '⌘ K' : 'Ctrl K'}</kbd>
          </button>
        )}

        <div className="ops-mode-capsule" role="group" aria-label="运行模式切换">
          <button
            type="button"
            className={`ops-mode-opt ${mode === 'demo' ? 'active-demo' : ''}`}
            aria-pressed={mode === 'demo'}
            onClick={() => onChangeMode('demo')}
            title="离线沙盒演示数据，无需启动后端与大模型即可体验全部功能"
          >
            <span className="ops-lamp-hollow" aria-hidden="true" />
            <span>演示模式</span>
          </button>
          <button
            type="button"
            className={`ops-mode-opt ${mode === 'live' ? 'active-live' : ''}`}
            aria-pressed={mode === 'live'}
            onClick={() => onChangeMode('live')}
            title={backendOnline ? `${backendLabel} 已连通` : `未连通 ${backendLabel}，点右侧设置切换端口或先启动后端`}
          >
            <span
              className={`ops-lamp-live ${
                mode === 'live' ? (backendOnline ? '' : 'offline') : backendOnline ? 'is-standby' : 'is-dim'
              }`}
              aria-hidden="true"
            />
            <span>直连后端</span>
          </button>
        </div>

        {/* Auth status pill */}
        {authUser ? (
          <div
            className="hidden sm:flex items-center gap-1.5 min-h-[30px] rounded-lg border border-white/10 bg-white/[0.03] px-2.5 text-[12.5px] text-ink-2"
            title={`已认证身份：${authUser.username}（${authUser.role}）`}
          >
            <UserCheck size={12} className="text-volt shrink-0" aria-hidden="true" />
            <span className="max-w-[96px] truncate">{authUser.username}</span>
            <span className="text-ink-4">·</span>
            <span className="text-ink-3 text-[11px]">{authUser.role}</span>
            {onLogout && (
              <button
                type="button"
                onClick={onLogout}
                className="ml-1 text-ink-3 hover:text-ink-1 transition-colors"
                aria-label="退出登录"
                title="退出登录"
              >
                <LogOut size={12} aria-hidden="true" />
              </button>
            )}
          </div>
        ) : (
          onOpenLogin && (
            <button
              type="button"
              onClick={onOpenLogin}
              className="hidden sm:flex items-center gap-1.5 min-h-[30px] rounded-lg px-2.5 text-[12.5px] text-ink-2 hover:text-ink-1 hover:bg-white/[0.06] transition-colors"
              title="登录直连后端"
            >
              <LogIn size={12} aria-hidden="true" />
              <span>登录</span>
            </button>
          )
        )}

        <button
          type="button"
          className={`ops-motion-toggle ${motionOn ? 'is-on' : ''}`}
          aria-pressed={motionOn}
          onClick={onToggleMotion}
          title={
            motionOn
              ? '界面动效已开启（点击关闭）· 系统「减少动态效果」开启时也可在此单独控制'
              : '界面动效已关闭（点击开启）'
          }
        >
          <Sparkles size={13} aria-hidden="true" />
          <span className="ops-motion-toggle-label">动效</span>
          <span className="ops-motion-dot" aria-hidden="true" />
        </button>

        {mode === 'live' && backendOnline && (
          <span
            className="ops-eq is-live"
            aria-hidden="true"
            title="直连遥测信号活跃"
          >
            <i />
            <i />
            <i />
            <i />
          </span>
        )}

        <span className="hidden sm:inline-block h-3.5 w-px bg-white/10" aria-hidden="true" />

        {onOpenGuide && (
          <button
            type="button"
            className="ops-btn-ghost !min-h-[30px] !px-2.5 !text-xs !text-ink-1"
            onClick={onOpenGuide}
            aria-label="打开使用说明"
            title="产品功效说明、新手 3 步指南与常见问题"
          >
            <BookOpen size={13} className="text-volt" aria-hidden="true" />
            <span>使用说明</span>
          </button>
        )}

        {onOpenOnboarding && (
          <button
            type="button"
            className="ops-icon-btn"
            onClick={onOpenOnboarding}
            aria-label="打开信号接入向导"
            title="5 分钟信号接入向导（生成 curl 示例）"
          >
            <Compass size={14} aria-hidden="true" />
          </button>
        )}

        {onOpenSettings && (
          <button
            type="button"
            className="ops-icon-btn"
            onClick={onOpenSettings}
            aria-label="后端连接设置"
            title="后端连接地址（演示栈 :18088 / 本机直跑 :8080 / 云端 https 域名）、通知开关与关于"
          >
            <Settings size={14} aria-hidden="true" />
          </button>
        )}

        <button
          type="button"
          className="ops-icon-btn"
          disabled={refreshing}
          onClick={onRefresh}
          aria-label="刷新页面数据"
          title="刷新数据"
        >
          <RefreshCw
            size={14}
            className={refreshing ? 'motion-safe:animate-spin text-volt' : ''}
            aria-hidden="true"
          />
        </button>

        <time className="ops-clock" aria-label="本地实时时间">
          {clockText}
        </time>
      </div>
    </header>
  );
}
