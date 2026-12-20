import {
  Activity,
  ArrowRight,
  Bell,
  BookOpen,
  CheckCircle2,
  Compass,
  FolderGit2,
  Keyboard,
  ShieldCheck,
  Terminal,
  Wrench,
  X,
} from 'lucide-react';
import { useEffect, useId, useRef, useState, type KeyboardEvent } from 'react';
import { APP_VERSION, isDesktopApp } from '../api/desktopBridge';
import { getApiBaseUrl } from '../api/opspilotApi';

type GuideTabKey = 'effects' | 'quickstart' | 'pages' | 'faq';

interface UserGuideModalProps {
  open: boolean;
  mode: 'live' | 'demo';
  onClose: () => void;
  onJumpToView: (view: 'command' | 'chaos' | 'resilience' | 'projects') => void;
  onOpenOnboarding: () => void;
  onOpenSettings: () => void;
}

const GUIDE_TABS: ReadonlyArray<{ key: GuideTabKey; label: string }> = [
  { key: 'effects', label: '1. 产品功效' },
  { key: 'quickstart', label: '2. 新手 3 步上手' },
  { key: 'pages', label: '3. 四大页面说明书' },
  { key: 'faq', label: '4. 常见问题与快捷键' },
];

export function UserGuideModal({
  open,
  mode,
  onClose,
  onJumpToView,
  onOpenOnboarding,
  onOpenSettings,
}: UserGuideModalProps) {
  const [activeTab, setActiveTab] = useState<GuideTabKey>('effects');
  const dialogRef = useRef<HTMLDialogElement | null>(null);
  const tabRefs = useRef<Array<HTMLButtonElement | null>>([]);
  const titleId = useId();
  const tabIdPrefix = useId();

  const currentBase = getApiBaseUrl() || (isDesktopApp() ? 'http://127.0.0.1:8080' : '当前同源地址');

  useEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    if (open) {
      setActiveTab('effects');
      if (!dialog.open) {
        dialog.showModal();
      }
    } else if (dialog.open) {
      dialog.close();
    }
  }, [open]);

  // Fallback for browsers lacking `closedby="any"` (requires press AND release outside dialog rect)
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
      if (pressedOutside && isOutside(e)) {
        dialog.close();
      }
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
    if (dialogRef.current?.open) {
      dialogRef.current.close();
    } else {
      onClose();
    }
  };

  const handleTabKeyDown = (e: KeyboardEvent<HTMLButtonElement>, index: number) => {
    let nextIdx: number | null = null;
    if (e.key === 'ArrowRight') nextIdx = (index + 1) % GUIDE_TABS.length;
    else if (e.key === 'ArrowLeft') nextIdx = (index - 1 + GUIDE_TABS.length) % GUIDE_TABS.length;
    else if (e.key === 'Home') nextIdx = 0;
    else if (e.key === 'End') nextIdx = GUIDE_TABS.length - 1;

    if (nextIdx !== null) {
      e.preventDefault();
      const target = GUIDE_TABS[nextIdx];
      setActiveTab(target.key);
      tabRefs.current[nextIdx]?.focus();
    }
  };

  const tabId = (k: GuideTabKey) => `${tabIdPrefix}-tab-${k}`;
  const panelId = (k: GuideTabKey) => `${tabIdPrefix}-panel-${k}`;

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
                OpsPilot 使用说明 · 功能与操作指南
              </h1>
              <p className="m-0 text-[12px] text-ink-3 truncate">
                v{APP_VERSION} · 当前为「{mode === 'demo' ? '演示模式（免后端体验）' : '直连后端模式'}」 · 连接地址：
                <span className="ops-mono text-ink-2">{currentBase}</span>
              </p>
            </div>
          </div>

          <button
            type="button"
            className="ops-icon-btn"
            onClick={requestClose}
            aria-label="关闭使用说明"
            autoFocus
          >
            <X size={15} aria-hidden="true" />
          </button>
        </header>

        <div className="ops-guide-tabs-bar">
          <div className="ops-guide-tablist" role="tablist" aria-label="使用说明章节">
            {GUIDE_TABS.map((t, idx) => {
              const selected = activeTab === t.key;
              return (
                <button
                  key={t.key}
                  ref={(el) => {
                    tabRefs.current[idx] = el;
                  }}
                  type="button"
                  id={tabId(t.key)}
                  role="tab"
                  aria-selected={selected}
                  tabIndex={selected ? 0 : -1}
                  className="ops-guide-tab"
                  onClick={() => setActiveTab(t.key)}
                  onKeyDown={(e) => handleTabKeyDown(e, idx)}
                >
                  {t.label}
                </button>
              );
            })}
          </div>
        </div>

        <div className="ops-dialog-body scroller">
          {/* 1. 产品功效 */}
          <div
            role="tabpanel"
            id={panelId('effects')}
            aria-labelledby={tabId('effects')}
            hidden={activeTab !== 'effects'}
            tabIndex={0}
          >
            <div className="flex flex-col gap-4">
              <div className="ops-guide-hero">
                <div className="text-[13.5px] font-semibold text-ink-1">
                  一句话说清 OpsPilot 是干嘛的：
                </div>
                <p className="m-0 mt-1 text-[13px] text-ink-2 leading-relaxed">
                  它是<strong className="text-volt font-semibold">带安全护栏的 AI 故障排障副驾驶</strong>：把你的服务告警、报错日志、发布变更收进来，AI 自动去查现场证据并定位到具体原因或代码行，遇到重启容器、杀慢 SQL 这类危险操作时<strong className="text-ink-1 font-semibold">停下来等你点确认（也可直接在飞书/Slack 群里批）</strong>，修完后自动复查并生成复盘报告。
                </p>
              </div>

              <div>
                <h2 className="m-0 mb-2 text-[13px] font-semibold text-ink-2">核心 4 步工作闭环</h2>
                <ol className="m-0 p-0 list-none grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-2.5">
                  <li className="ops-guide-step-card">
                    <span className="ops-guide-step-num">01</span>
                    <div className="text-[13px] font-semibold text-ink-1">收信号 · 不刷屏</div>
                    <p className="m-0 text-[12px] text-ink-3 leading-relaxed">
                      同一故障反复告警只建 1 单；上游数据库挂了，下游服务告警自动折叠合并。
                    </p>
                  </li>
                  <li className="ops-guide-step-card">
                    <span className="ops-guide-step-num">02</span>
                    <div className="text-[13px] font-semibold text-ink-1">查证据 · 锁根因</div>
                    <p className="m-0 text-[12px] text-ink-3 leading-relaxed">
                      先用只读探针查指标/日志/最近变更，再出报告。没有现场依据的猜测和假编号会被系统打回。
                    </p>
                  </li>
                  <li className="ops-guide-step-card">
                    <span className="ops-guide-step-num">03</span>
                    <div className="text-[13px] font-semibold text-ink-1">你点头 · 才动手</div>
                    <p className="m-0 text-[12px] text-ink-3 leading-relaxed">
                      高危修复在后端锁定目标参数（HITL），人在控制台或飞书/Slack 卡片点击「同意」才按锁定参数执行。
                    </p>
                  </li>
                  <li className="ops-guide-step-card">
                    <span className="ops-guide-step-num">04</span>
                    <div className="text-[13px] font-semibold text-ink-1">自动查 · 一键复盘</div>
                    <p className="m-0 text-[12px] text-ink-3 leading-relaxed">
                      执行后自动二次探活确认恢复，一键生成带真实证据的复盘文档，也可直接作为 Cursor/Claude 的只读证据源 (MCP)。
                    </p>
                  </li>
                </ol>
              </div>

              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
                <div className="ops-guide-card">
                  <div className="flex items-center gap-2 text-[13px] font-semibold text-mint">
                    <ShieldCheck size={15} aria-hidden="true" />
                    <span>为什么不会越权或乱编？</span>
                  </div>
                  <ul className="m-0 mt-2 pl-4 text-[12px] text-ink-2 leading-relaxed flex flex-col gap-1">
                    <li>强绑定 <code className="ops-mono-chip">[EV-x]</code> 真实证据编号，防幻觉防线实测可自动打回伪造引用。</li>
                    <li>绝不自动修改磁盘源码或提交 PR，只做脱敏源码定位展示（自动拦截 <code className="ops-mono-chip">.env / *.key</code>）。</li>
                    <li>MCP 服务默认暴露 7 个严格只读工具，外部 AI 拿不到任何写权限。</li>
                  </ul>
                </div>

                <div className="ops-guide-card">
                  <div className="flex items-center gap-2 text-[13px] font-semibold text-volt">
                    <Activity size={15} aria-hidden="true" />
                    <span>两种模式有什么区别？</span>
                  </div>
                  <ul className="m-0 mt-2 pl-4 text-[12px] text-ink-2 leading-relaxed flex flex-col gap-1">
                    <li><strong>演示模式</strong>：点开就能玩，自带 2 张示例工单与完整按钮流程，不需要后端和大模型 Key。</li>
                    <li><strong>直连后端</strong>：连接你启动的真实 Docker/Java 服务，写入 MySQL/PG16/Redis/RocketMQ，跑真大模型与飞书/钉钉群通知。</li>
                  </ul>
                </div>
              </div>
            </div>
          </div>

          {/* 2. 新手 3 步上手 */}
          <div
            role="tabpanel"
            id={panelId('quickstart')}
            aria-labelledby={tabId('quickstart')}
            hidden={activeTab !== 'quickstart'}
            tabIndex={0}
          >
            <div className="flex flex-col gap-3.5">
              <div className="ops-guide-card">
                <div className="flex items-center justify-between gap-2 flex-wrap">
                  <div className="text-[13.5px] font-semibold text-volt">第 1 步 · 先用演示模式 10 秒看懂效果</div>
                  <button
                    type="button"
                    className="ops-btn-ghost !min-h-[30px] !text-xs"
                    onClick={() => {
                      onJumpToView('command');
                      requestClose();
                    }}
                  >
                    <span>去智能排障台看看</span>
                    <ArrowRight size={13} aria-hidden="true" />
                  </button>
                </div>
                <ol className="m-0 mt-2 pl-4 text-[12.5px] text-ink-2 leading-relaxed flex flex-col gap-1">
                  <li>确认右上角胶囊处于「演示模式」，进入左侧第一个页面 <strong>智能排障台</strong>。</li>
                  <li>点击右上角高亮按钮 <strong>「注入演示故障」</strong>，随便挑一个故障（例如数据库慢 SQL 或跨域连锁故障）。</li>
                  <li>在中间卡片里点蓝色小标签 <code className="ops-mono-chip">EV-1</code> 查看采集到的原始数据，再点黄色审批卡的 <strong>「同意执行并自动复查」</strong> 看全流程走完。</li>
                </ol>
              </div>

              <div className="ops-guide-card">
                <div className="flex items-center justify-between gap-2 flex-wrap">
                  <div className="text-[13.5px] font-semibold text-mint">第 2 步 · 启动并连接真实后端</div>
                  <button
                    type="button"
                    className="ops-btn-ghost !min-h-[30px] !text-xs"
                    onClick={() => {
                      requestClose();
                      onOpenSettings();
                    }}
                  >
                    <span>打开后端连接设置</span>
                    <ArrowRight size={13} aria-hidden="true" />
                  </button>
                </div>
                <div className="mt-2 flex flex-col gap-2 text-[12.5px] text-ink-2 leading-relaxed">
                  <div>在项目根目录执行以下任一命令启动 Docker 全栈（需先复制 <code className="ops-mono-chip">.env.example</code> 为 <code className="ops-mono-chip">.env</code>）：</div>
                  <div className="ops-guide-cmd">
                    <span className="text-[11px] text-volt">Windows 推荐演示栈（避开 80 端口，自带演示工单 OPS-DEMO-001/002）：</span>
                    <code className="ops-mono text-[11.5px] text-ink-1">
                      docker compose -f docker-compose.yml -f docker-compose.demo.yml up -d --build
                    </code>
                    <span className="text-[11px] text-ink-3">浏览器访问 http://127.0.0.1:18088 · 桌面端请在「设置」里点一下「演示栈 :18088」</span>
                  </div>
                  <div className="ops-guide-cmd">
                    <span className="text-[11px] text-ink-3">标准全栈（默认 80 端口）：</span>
                    <code className="ops-mono text-[11.5px] text-ink-1">docker compose up -d --build</code>
                  </div>
                </div>
              </div>

              <div className="ops-guide-card">
                <div className="text-[13.5px] font-semibold text-ink-1">第 3 步 · 三个内置账号分别能干什么？</div>
                <div className="mt-2 overflow-x-auto">
                  <table className="ops-guide-table">
                    <thead>
                      <tr>
                        <th scope="col">默认用户名</th>
                        <th scope="col">权限角色</th>
                        <th scope="col">适用人群与能做的事</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr>
                        <td className="ops-mono">viewer</td>
                        <td className="ops-mono text-ink-3">VIEWER（只读）</td>
                        <td>看工单、看证据与复盘报告、查接入状态（建议给 MCP 外部 AI 签此级别 Key）</td>
                      </tr>
                      <tr>
                        <td className="ops-mono">oncall-sre</td>
                        <td className="ops-mono text-mint">ONCALL_SRE（值班）</td>
                        <td>日常主力：触发诊断、审批/驳回高危动作、推送各语言信号、推送复盘到群</td>
                      </tr>
                      <tr>
                        <td className="ops-mono">admin</td>
                        <td className="ops-mono text-amber">ADMIN（管理员）</td>
                        <td>全部权限 + 签发 API Key、配飞书/钉钉/Slack 群、控制故障靶场、重置熔断器</td>
                      </tr>
                    </tbody>
                  </table>
                </div>
                <p className="m-0 mt-1.5 text-[11.5px] text-ink-3">
                  注：初始密码请查看仓库根目录 <code className="ops-mono-chip">.env</code>，上线前请务必修改。
                </p>
              </div>
            </div>
          </div>

          {/* 3. 四大页面说明书 */}
          <div
            role="tabpanel"
            id={panelId('pages')}
            aria-labelledby={tabId('pages')}
            hidden={activeTab !== 'pages'}
            tabIndex={0}
          >
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
              <div className="ops-guide-card">
                <div className="flex items-center justify-between gap-2">
                  <span className="inline-flex items-center gap-1.5 text-[13.5px] font-semibold text-ink-1">
                    <Terminal size={15} className="text-volt" aria-hidden="true" />
                    <span>① 智能排障台（主战场）</span>
                  </span>
                  <button
                    type="button"
                    className="ops-btn-text !min-h-[26px] !text-xs"
                    onClick={() => {
                      onJumpToView('command');
                      requestClose();
                    }}
                  >
                    跳转
                  </button>
                </div>
                <ul className="m-0 mt-2 pl-4 text-[12px] text-ink-2 leading-relaxed flex flex-col gap-1">
                  <li>左侧挑工单（支持按数据库/缓存/应用/MQ 与状态筛选）。</li>
                  <li>中间看完整时间线、<strong>诊断结论卡</strong>、<strong>疑似变更（故障前 30 分钟）</strong>与关联外部信号。</li>
                  <li>有待批操作时顶部会浮出黄色审批卡，确认后由系统按锁定参数执行并自动复查。</li>
                  <li>直连模式点右上角 <strong>「一键复盘」</strong> 可生成带证据校验的复盘文档并推送到群。</li>
                </ul>
              </div>

              <div className="ops-guide-card">
                <div className="flex items-center justify-between gap-2">
                  <span className="inline-flex items-center gap-1.5 text-[13.5px] font-semibold text-ink-1">
                    <Wrench size={15} className="text-flame" aria-hidden="true" />
                    <span>② 故障模拟实验室（练兵场）</span>
                  </span>
                  <button
                    type="button"
                    className="ops-btn-text !min-h-[26px] !text-xs"
                    onClick={() => {
                      onJumpToView('chaos');
                      requestClose();
                    }}
                  >
                    跳转
                  </button>
                </div>
                <ul className="m-0 mt-2 pl-4 text-[12px] text-ink-2 leading-relaxed flex flex-col gap-1">
                  <li>物理隔离靶场库，放心制造 4 类常见事故：DB 慢 SQL、APP NPE 堵车、Redis 大 Key、MQ 积压。</li>
                  <li>制造故障后可直接点卡片里的「让 AI 排查」，观察智能排障台真实定位过程。</li>
                  <li>演示或测试结束点右上角「一键全部恢复正常」即可清理靶场。</li>
                </ul>
              </div>

              <div className="ops-guide-card">
                <div className="flex items-center justify-between gap-2">
                  <span className="inline-flex items-center gap-1.5 text-[13.5px] font-semibold text-ink-1">
                    <ShieldCheck size={15} className="text-mint" aria-hidden="true" />
                    <span>③ 系统安全防护（高可用护栏）</span>
                  </span>
                  <button
                    type="button"
                    className="ops-btn-text !min-h-[26px] !text-xs"
                    onClick={() => {
                      onJumpToView('resilience');
                      requestClose();
                    }}
                  >
                    跳转
                  </button>
                </div>
                <ul className="m-0 mt-2 pl-4 text-[12px] text-ink-2 leading-relaxed flex flex-col gap-1">
                  <li><strong>防 AI 卡死（熔断器）</strong>：外网大模型连续超时时自动跳闸，切本地备用规则照常出结论。</li>
                  <li><strong>防消息堵死（老化限流）</strong>：优先保 P0 紧急故障，P2 普通任务等待久了自动提权不饿死。</li>
                  <li><strong>防刷库打垮（布隆过滤器）</strong>：不存在的工单编号在进入数据库前直接拦截。</li>
                </ul>
              </div>

              <div className="ops-guide-card">
                <div className="flex items-center justify-between gap-2">
                  <span className="inline-flex items-center gap-1.5 text-[13.5px] font-semibold text-ink-1">
                    <FolderGit2 size={15} className="text-amber" aria-hidden="true" />
                    <span>④ 项目接入与通知（含 4 个页签）</span>
                  </span>
                  <button
                    type="button"
                    className="ops-btn-text !min-h-[26px] !text-xs"
                    onClick={() => {
                      onJumpToView('projects');
                      requestClose();
                    }}
                  >
                    跳转
                  </button>
                </div>
                <ul className="m-0 mt-2 pl-4 text-[12px] text-ink-2 leading-relaxed flex flex-col gap-1">
                  <li><strong>项目监控与拓扑</strong>：接入你的代码仓库/服务地址，识别哪个基础组件最先挂。</li>
                  <li><strong>日志 / 变更信号接入</strong>：不改业务代码，一行命令推 JSON 日志、OTLP、Prometheus、Docker 事件、Git/CI 变更 (<code className="ops-mono-chip">change</code>)。</li>
                  <li><strong>AI 凭证与审计 (MCP)</strong>：签发只读 Key 接 Cursor / Claude Code，所有调用可查可撤销。</li>
                  <li><strong>IM 通知与群卡片审批</strong>：配飞书、钉钉、企微、Slack、Webhook，飞书/Slack 支持在群里直接审批。</li>
                </ul>
              </div>
            </div>
          </div>

          {/* 4. 常见问题与快捷键 */}
          <div
            role="tabpanel"
            id={panelId('faq')}
            aria-labelledby={tabId('faq')}
            hidden={activeTab !== 'faq'}
            tabIndex={0}
          >
            <div className="flex flex-col gap-3">
              <div className="ops-guide-card">
                <div className="flex items-center gap-2 text-[13px] font-semibold text-ink-1">
                  <Bell size={15} className="text-amber" aria-hidden="true" />
                  <span>常见问题速查</span>
                </div>
                <dl className="m-0 mt-2 flex flex-col gap-2.5 text-[12.5px] leading-relaxed">
                  <div>
                    <dt className="font-semibold text-ink-1">Q1：桌面软件打开后点「直连后端」连不上，或者没看到演示数据？</dt>
                    <dd className="m-0 mt-0.5 text-ink-3">
                      桌面端默认连 <code className="ops-mono-chip">:8080</code>；而本机 Windows 演示 Docker 栈运行在 <code className="ops-mono-chip">http://127.0.0.1:18088</code>。点击右上角「设置齿轮」→ 点一下 <strong>「演示栈 :18088」</strong> → 点「保存并检测」即可连通，然后点右上角「登录」。
                    </dd>
                  </div>
                  <div>
                    <dt className="font-semibold text-ink-1">Q2：为什么推了部署变更或报错日志，但没在工单「关联信号」里看到？</dt>
                    <dd className="m-0 mt-0.5 text-ink-3">
                      自动挂接仅针对同服务且恰有 1 张活跃工单时的 <code className="ops-mono-chip">ERROR/FATAL</code>；如果是故障之后补推、或者同一时间有多张工单，进入「项目接入与通知 → 日志 / 变更信号接入」点一次 <strong>「补挂历史信号」</strong> 即可幂等回填。而 Git/CI 变更信号（<code className="ops-mono-chip">source=change</code>）会自动按工单前 30 分钟时间窗在「疑似变更」卡片展示。
                    </dd>
                  </div>
                  <div>
                    <dt className="font-semibold text-ink-1">Q3：如何在 Cursor / Claude Code 里把 OpsPilot 当排障子 Agent 用？</dt>
                    <dd className="m-0 mt-0.5 text-ink-3">
                      先在「AI 凭证与审计」生成一把只读 <code className="ops-mono-chip">VIEWER</code> Key，再在客户端 MCP 配置指向仓库内的 <code className="ops-mono-chip">tools/opspilot-mcp/server.py</code>（支持 stdio 与 <code className="ops-mono-chip">--http</code> 模式），详见仓库 <code className="ops-mono-chip">docs/五分钟接入.md</code>。
                    </dd>
                  </div>
                </dl>
              </div>

              <div className="ops-guide-card">
                <div className="flex items-center gap-2 text-[13px] font-semibold text-ink-1">
                  <Keyboard size={15} className="text-volt" aria-hidden="true" />
                  <span>高效快捷键</span>
                </div>
                <div className="mt-2 grid grid-cols-1 sm:grid-cols-2 gap-2 text-[12px] text-ink-2">
                  <div className="flex items-center justify-between gap-2 rounded bg-surface px-2.5 py-1.5 border border-line-1">
                    <span>打开全局命令面板（搜页面/工单）</span>
                    <span className="ops-mono text-ink-1">Ctrl / ⌘ + K</span>
                  </div>
                  <div className="flex items-center justify-between gap-2 rounded bg-surface px-2.5 py-1.5 border border-line-1">
                    <span>快速切换 4 大主功能页面</span>
                    <span className="ops-mono text-ink-1">Alt + 1 ~ 4</span>
                  </div>
                  <div className="flex items-center justify-between gap-2 rounded bg-surface px-2.5 py-1.5 border border-line-1">
                    <span>桌面端全局呼出 / 隐藏主窗口</span>
                    <span className="ops-mono text-ink-1">Ctrl + Shift + O</span>
                  </div>
                  <div className="flex items-center justify-between gap-2 rounded bg-surface px-2.5 py-1.5 border border-line-1">
                    <span>关闭当前弹窗或返回</span>
                    <span className="ops-mono text-ink-1">Esc</span>
                  </div>
                </div>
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
              <span>打开 5 分钟信号接入向导</span>
            </button>
            <button
              type="button"
              className="ops-btn-ghost !min-h-[32px] !text-xs"
              onClick={() => {
                requestClose();
                onOpenSettings();
              }}
            >
              <span>配置后端地址 / 查看版本</span>
            </button>
          </div>

          <button type="button" className="ops-btn-volt !min-h-[32px] !text-xs" onClick={requestClose}>
            <CheckCircle2 size={13} aria-hidden="true" />
            <span>我知道了，开始使用</span>
          </button>
        </footer>
      </div>
    </dialog>
  );
}
