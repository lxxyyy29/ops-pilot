import { ArrowRight, BookOpen, CheckCircle2, Compass, X } from 'lucide-react';
import { useEffect, useId, useRef, useState, type KeyboardEvent } from 'react';
import { APP_VERSION, isDesktopApp } from '../api/desktopBridge';
import { getApiBaseUrl } from '../api/opspilotApi';

type GuideTabKey = 'quickstart' | 'pages' | 'faq';

interface UserGuideModalProps {
  open: boolean;
  mode: 'live' | 'demo';
  onClose: () => void;
  onJumpToView: (view: 'command' | 'chaos' | 'resilience' | 'projects') => void;
  onOpenOnboarding: () => void;
  onOpenSettings: () => void;
}

const GUIDE_TABS: ReadonlyArray<{ key: GuideTabKey; label: string }> = [
  { key: 'quickstart', label: '1. 3 步上手' },
  { key: 'pages', label: '2. 四个页面是干嘛的' },
  { key: 'faq', label: '3. 常见问题' },
];

export function UserGuideModal({
  open,
  mode,
  onClose,
  onJumpToView,
  onOpenOnboarding,
  onOpenSettings,
}: UserGuideModalProps) {
  const [activeTab, setActiveTab] = useState<GuideTabKey>('quickstart');
  const dialogRef = useRef<HTMLDialogElement | null>(null);
  const tabRefs = useRef<Array<HTMLButtonElement | null>>([]);
  const titleId = useId();
  const tabIdPrefix = useId();

  const currentBase = getApiBaseUrl() || (isDesktopApp() ? 'http://127.0.0.1:8080' : '当前同源地址');

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open) {
      setActiveTab('quickstart');
      if (!dialog.open) dialog.showModal();
    } else if (dialog.open) {
      dialog.close();
    }
  }, [open]);

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog || 'closedBy' in HTMLDialogElement.prototype) return;
    const isOutside = (e: PointerEvent) => {
      const r = dialog.getBoundingClientRect();
      return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
    };
    let pressedOutside = false;
    const onDown = (e: PointerEvent) => {
      pressedOutside = isOutside(e);
    };
    const onUp = (e: PointerEvent) => {
      if (pressedOutside && isOutside(e)) dialog.close();
      pressedOutside = false;
    };
    dialog.addEventListener('pointerdown', onDown);
    dialog.addEventListener('pointerup', onUp);
    return () => {
      dialog.removeEventListener('pointerdown', onDown);
      dialog.removeEventListener('pointerup', onUp);
    };
  }, []);

  const requestClose = () => {
    if (dialogRef.current?.open) dialogRef.current.close();
    else onClose();
  };

  const handleTabKeyDown = (e: KeyboardEvent<HTMLButtonElement>, index: number) => {
    let nextIdx: number | null = null;
    if (e.key === 'ArrowRight') nextIdx = (index + 1) % GUIDE_TABS.length;
    else if (e.key === 'ArrowLeft') nextIdx = (index - 1 + GUIDE_TABS.length) % GUIDE_TABS.length;
    else if (e.key === 'Home') nextIdx = 0;
    else if (e.key === 'End') nextIdx = GUIDE_TABS.length - 1;
    if (nextIdx !== null) {
      e.preventDefault();
      setActiveTab(GUIDE_TABS[nextIdx].key);
      tabRefs.current[nextIdx]?.focus();
    }
  };

  const tabId = (k: GuideTabKey) => `${tabIdPrefix}-tab-${k}`;
  const panelId = (k: GuideTabKey) => `${tabIdPrefix}-panel-${k}`;
  const jump = (view: 'command' | 'chaos' | 'resilience' | 'projects') => () => {
    onJumpToView(view);
    requestClose();
  };

  return (
    <dialog
      ref={dialogRef}
      className="ops-dialog ops-guide-dialog"
      aria-labelledby={titleId}
      onClose={onClose}
      {...({ closedby: 'any' } as Record<string, string>)}
    >
      <div className="ops-dialog-shell">
        <header className="ops-dialog-header">
          <div className="flex items-center gap-2.5 min-w-0">
            <span className="w-8 h-8 rounded-[8px] border border-line-2 bg-surface-3 grid place-items-center text-volt shrink-0">
              <BookOpen size={16} aria-hidden="true" />
            </span>
            <div className="min-w-0">
              <h1 id={titleId} className="m-0 ops-display text-[16px] font-semibold text-ink-1 leading-snug">
                使用说明
              </h1>
              <p className="m-0 text-[12px] text-ink-3 truncate">
                v{APP_VERSION} · {mode === 'demo' ? '演示模式' : '直连后端'} ·{' '}
                <span className="ops-mono text-ink-2">{currentBase}</span>
              </p>
            </div>
          </div>
          <button type="button" className="ops-icon-btn" onClick={requestClose} aria-label="关闭使用说明" autoFocus>
            <X size={15} aria-hidden="true" />
          </button>
        </header>

        <div className="ops-guide-tabs-bar">
          <div className="ops-guide-tablist" role="tablist" aria-label="使用说明章节">
            {GUIDE_TABS.map((t, idx) => (
              <button
                key={t.key}
                ref={(el) => {
                  tabRefs.current[idx] = el;
                }}
                type="button"
                id={tabId(t.key)}
                role="tab"
                aria-selected={activeTab === t.key}
                tabIndex={activeTab === t.key ? 0 : -1}
                className="ops-guide-tab"
                onClick={() => setActiveTab(t.key)}
                onKeyDown={(e) => handleTabKeyDown(e, idx)}
              >
                {t.label}
              </button>
            ))}
          </div>
        </div>

        <div className="ops-dialog-body scroller">
          <div role="tabpanel" id={panelId('quickstart')} aria-labelledby={tabId('quickstart')} hidden={activeTab !== 'quickstart'} tabIndex={0}>
            <div className="flex flex-col gap-3.5">
              <p className="m-0 text-[13px] text-ink-2 leading-relaxed">
                OpsPilot 帮你盯服务故障：出问题自动建单，AI 查现场证据定位原因，危险修复（重启、杀慢查询等）停下来等你点确认，修完自动复查。
              </p>
              <div className="ops-guide-card">
                <div className="flex items-center justify-between gap-2 flex-wrap">
                  <div className="text-[13.5px] font-semibold text-volt">第 1 步 · 先看演示（30 秒）</div>
                  <button type="button" className="ops-btn-ghost !min-h-[30px] !text-xs" onClick={jump('command')}>
                    <span>去智能排障台</span>
                    <ArrowRight size={13} aria-hidden="true" />
                  </button>
                </div>
                <ol className="m-0 mt-2 pl-4 text-[12.5px] text-ink-2 leading-relaxed flex flex-col gap-1">
                  <li>在智能排障台点右上角<strong>「模拟一次故障」</strong>，挑一个故障。</li>
                  <li>看 AI 排查，点蓝色 <code className="ops-mono-chip">EV-1</code> 标签能看它查到的原始数据。</li>
                  <li>出现黄色审批卡时点<strong>「同意执行并自动复查」</strong>，看全流程走完。</li>
                </ol>
              </div>
              <div className="ops-guide-card">
                <div className="flex items-center justify-between gap-2 flex-wrap">
                  <div className="text-[13.5px] font-semibold text-mint">第 2 步 · 接入你的项目</div>
                  <button type="button" className="ops-btn-ghost !min-h-[30px] !text-xs" onClick={jump('projects')}>
                    <span>去接入</span>
                    <ArrowRight size={13} aria-hidden="true" />
                  </button>
                </div>
                <p className="m-0 mt-2 text-[12.5px] text-ink-2 leading-relaxed">
                  在「项目接入与通知」里添加项目、开启巡检；也可以按向导把日志或健康检查推过来，不用改业务代码。想在飞书/钉钉群里收通知和审批，也在这一页配。
                </p>
              </div>
              <div className="ops-guide-card">
                <div className="text-[13.5px] font-semibold text-ink-1">第 3 步 · 日常就看工单</div>
                <p className="m-0 mt-2 text-[12.5px] text-ink-2 leading-relaxed">
                  故障会自动出现在智能排障台左侧。状态「等你确认」时需要你点同意或驳回；其余时间 AI 自己排查。修好后可一键生成复盘报告。
                </p>
                <p className="m-0 mt-2 text-[12px] text-ink-3 leading-relaxed">
                  单机桌面版打开即用、无需登录（数据存本机 <code className="ops-mono-chip">%LOCALAPPDATA%\OpsPilot\data</code>）。Docker / 团队版账号：<code className="ops-mono-chip">viewer</code> 只看 ·{' '}
                  <code className="ops-mono-chip">oncall-sre</code> 日常排查审批 ·{' '}
                  <code className="ops-mono-chip">admin</code> 全部权限（默认密码见项目根目录 .env.example，上线前必须改掉）。
                </p>
              </div>
            </div>
          </div>

          <div role="tabpanel" id={panelId('pages')} aria-labelledby={tabId('pages')} hidden={activeTab !== 'pages'} tabIndex={0}>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              {(
                [
                  ['command', '① 智能排障台', '日常主战场：左侧挑工单，中间看排查过程和诊断结论，有待批操作时顶部出现黄色审批卡。'],
                  ['chaos', '② 故障模拟实验室', '练兵场：安全地制造慢查询、缓存大 Key 等常见故障，看 AI 怎么定位，练完一键恢复。'],
                  ['resilience', '③ 系统安全防护', '护栏状态：AI 超时自动切换本地规则、紧急故障优先处理、防刷库拦截。一般不用操作。'],
                  ['projects', '④ 项目接入与通知', '接项目、开巡检、推日志信号、配飞书/钉钉通知、给 AI 助手发只读凭证。'],
                ] as const
              ).map(([view, title, desc]) => (
                <div key={view} className="ops-guide-card">
                  <div className="flex items-center justify-between gap-2">
                    <span className="text-[13.5px] font-semibold text-ink-1">{title}</span>
                    <button type="button" className="ops-btn-text !min-h-[26px] !text-xs" onClick={jump(view)}>
                      跳转
                    </button>
                  </div>
                  <p className="m-0 mt-2 text-[12px] text-ink-2 leading-relaxed">{desc}</p>
                </div>
              ))}
            </div>
          </div>

          <div role="tabpanel" id={panelId('faq')} aria-labelledby={tabId('faq')} hidden={activeTab !== 'faq'} tabIndex={0}>
            <div className="flex flex-col gap-3">
              <div className="ops-guide-card">
                <dl className="m-0 flex flex-col gap-2.5 text-[12.5px] leading-relaxed">
                  <div>
                    <dt className="font-semibold text-ink-1">直连后端连不上？</dt>
                    <dd className="m-0 mt-0.5 text-ink-3">
                      免 Docker 单机版打开会自动启动本地服务并免登录进入；若要连 Docker 演示栈（http://127.0.0.1:18088），点右上角设置 →「演示栈 :18088」→ 保存并检测，再用 Docker 账号登录。
                    </dd>
                  </div>
                  <div>
                    <dt className="font-semibold text-ink-1">推了日志，工单里没看到？</dt>
                    <dd className="m-0 mt-0.5 text-ink-3">
                      自动关联只针对同服务的活跃工单。补推的信号去「项目接入与通知 → 日志信号」点一次「补挂历史信号」。
                    </dd>
                  </div>
                  <div>
                    <dt className="font-semibold text-ink-1">怎么让 Cursor / Claude 用 OpsPilot 的证据？</dt>
                    <dd className="m-0 mt-0.5 text-ink-3">
                      在「AI 凭证与审计」生成只读凭证，按页面上的 MCP 配置接入即可。MCP 是给 AI 助手的只读接口，只能查、不能改。
                    </dd>
                  </div>
                  <div>
                    <dt className="font-semibold text-ink-1">AI 会不会乱改我的代码？</dt>
                    <dd className="m-0 mt-0.5 text-ink-3">
                      不会。AI 只查只读证据，结论必须引用真实查到的数据；危险操作必须你确认才执行；源码只脱敏展示、绝不修改。
                    </dd>
                  </div>
                </dl>
              </div>
              <div className="ops-guide-card text-[12px] text-ink-2 flex flex-wrap gap-x-5 gap-y-1.5">
                <span>命令面板 <span className="ops-mono text-ink-1">Ctrl/⌘+K</span></span>
                <span>切换页面 <span className="ops-mono text-ink-1">Alt+1~4</span></span>
                <span>呼出/隐藏窗口 <span className="ops-mono text-ink-1">Ctrl+Shift+O</span></span>
                <span>关闭弹窗 <span className="ops-mono text-ink-1">Esc</span></span>
              </div>
            </div>
          </div>
        </div>

        <footer className="ops-dialog-footer justify-between flex-wrap">
          <div className="flex items-center gap-2 flex-wrap">
            <button
              type="button"
              className="ops-btn-ghost !min-h-[32px] !text-xs"
              onClick={() => {
                requestClose();
                onOpenOnboarding();
              }}
            >
              <Compass size={13} aria-hidden="true" />
              <span>打开快速上手向导</span>
            </button>
            <button
              type="button"
              className="ops-btn-ghost !min-h-[32px] !text-xs"
              onClick={() => {
                requestClose();
                onOpenSettings();
              }}
            >
              <span>配置后端地址</span>
            </button>
          </div>
          <button type="button" className="ops-btn-volt !min-h-[32px] !text-xs" onClick={requestClose}>
            <CheckCircle2 size={13} aria-hidden="true" />
            <span>知道了，开始使用</span>
          </button>
        </footer>
      </div>
    </dialog>
  );
}
