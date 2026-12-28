import { ArrowLeft, ArrowRight, CheckCircle2, Compass, Globe, Lock, Radar, Server, SlidersHorizontal, X } from 'lucide-react';
import { useEffect, useId, useRef, useState } from 'react';

interface DemoOnboardingWalkthroughProps {
  open: boolean;
  onClose: () => void;
  onSwitchToLive: () => void;
}

const WALKTHROUGH_STEPS = [
  {
    id: 'overview',
    title: '1. 三种接入方式',
    lead: '切到直连后端后，按你的项目情况挑最省事的一档就行，不用改业务代码。',
  },
  {
    id: 'discover',
    title: '2. 本地自动发现',
    lead: '自动扫描本机 Docker 容器与常用端口，点选候选服务即可零填写接入。',
  },
  {
    id: 'probe',
    title: '3. 粘贴地址智能探测',
    lead: '只填一个网址，系统自动试探健康、指标和日志路径，缺什么直接告诉你怎么补。',
  },
  {
    id: 'runtime',
    title: '4. 接入后怎么帮你排查',
    lead: '健康检查异常或收到告警时自动建单，AI 收集证据找原因，高危修复停下来等你同意。',
  },
] as const;

export function DemoOnboardingWalkthrough({
  open,
  onClose,
  onSwitchToLive,
}: DemoOnboardingWalkthroughProps) {
  const dialogRef = useRef<HTMLDialogElement | null>(null);
  const titleId = useId();
  const [step, setStep] = useState(0);

  useEffect(() => {
    const dlg = dialogRef.current;
    if (!dlg) return;
    if (open && !dlg.open) {
      setStep(0);
      dlg.showModal();
    } else if (!open && dlg.open) {
      dlg.close();
    }
  }, [open]);

  const isLast = step === WALKTHROUGH_STEPS.length - 1;

  return (
    <dialog
      ref={dialogRef}
      className="ops-dialog"
      aria-labelledby={titleId}
      onCancel={(e) => {
        e.preventDefault();
        onClose();
      }}
      onClick={(e) => {
        if (e.target === dialogRef.current) onClose();
      }}
    >
      <div className="ops-dialog-shell">
        <div className="ops-dialog-header">
          <div className="flex items-center gap-2 min-w-0">
            <Compass size={16} className="text-volt shrink-0" aria-hidden="true" />
            <h1 id={titleId} className="m-0 ops-display text-[15px] font-semibold text-ink-1 truncate">
              接入流程走查（演示预览）
            </h1>
          </div>
          <button
            type="button"
            className="ops-icon-btn !w-8 !h-8"
            onClick={onClose}
            aria-label="关闭走查弹窗"
          >
            <X size={15} aria-hidden="true" />
          </button>
        </div>

        <div className="ops-dialog-body scroller">
          <div className="rounded-[10px] border border-[rgba(245,165,36,0.34)] bg-[rgba(245,165,36,0.08)] px-3.5 py-2.5 flex items-center justify-between gap-3 flex-wrap">
            <div className="text-xs text-amber leading-relaxed">
              当前是演示模式，以下都是只读示意画面，不会连接或保存任何真实项目。
            </div>
            <button
              type="button"
              className="ops-btn-ghost !min-h-[30px] !text-xs shrink-0"
              onClick={() => {
                onClose();
                onSwitchToLive();
              }}
            >
              <span>切到直连后端</span>
              <ArrowRight size={12} aria-hidden="true" />
            </button>
          </div>

          <nav aria-label="接入走查步骤">
            <ol className="m-0 p-0 list-none grid grid-cols-2 sm:grid-cols-4 gap-2">
              {WALKTHROUGH_STEPS.map((item, idx) => {
                const active = idx === step;
                return (
                  <li key={item.id}>
                    <button
                      type="button"
                      aria-current={active ? 'step' : undefined}
                      onClick={() => setStep(idx)}
                      className={`w-full text-left px-2.5 py-2 rounded-[8px] border text-xs cursor-pointer transition-colors ${
                        active
                          ? 'border-[rgba(200,247,81,0.48)] bg-[rgba(200,247,81,0.08)] text-volt font-semibold'
                          : 'border-line-1 bg-code text-ink-3 hover:text-ink-1 hover:border-line-2'
                      }`}
                    >
                      {item.title}
                    </button>
                  </li>
                );
              })}
            </ol>
          </nav>

          <div className="flex flex-col gap-3">
            <p className="m-0 text-xs text-ink-2 leading-relaxed">
              {WALKTHROUGH_STEPS[step].lead}
            </p>

            {step === 0 && (
              <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
                <div className="rounded-[10px] border border-[rgba(200,247,81,0.32)] bg-surface-2 p-3 flex flex-col gap-1.5">
                  <div className="flex items-center gap-2 text-volt text-xs font-semibold">
                    <Radar size={14} aria-hidden="true" />
                    <span>本地自动发现</span>
                  </div>
                  <p className="m-0 text-xs text-ink-3 leading-relaxed">
                    扫本机 Docker 容器与常用端口，点选候选即可零填写完成接入。
                  </p>
                </div>
                <div className="rounded-[10px] border border-line-2 bg-surface-2 p-3 flex flex-col gap-1.5">
                  <div className="flex items-center gap-2 text-ink-1 text-xs font-semibold">
                    <Globe size={14} aria-hidden="true" />
                    <span>粘贴地址智能探测</span>
                  </div>
                  <p className="m-0 text-xs text-ink-3 leading-relaxed">
                    只填一个服务网址，自动试探常见健康/指标/日志路径，缺什么说清楚怎么补。
                  </p>
                </div>
                <div className="rounded-[10px] border border-line-2 bg-surface-2 p-3 flex flex-col gap-1.5">
                  <div className="flex items-center gap-2 text-ink-1 text-xs font-semibold">
                    <SlidersHorizontal size={14} aria-hidden="true" />
                    <span>手动高级模式</span>
                  </div>
                  <p className="m-0 text-xs text-ink-3 leading-relaxed">
                    保留全部拓扑、Git 仓库、鉴权头、日志源与一键恢复接口手工配置。
                  </p>
                </div>
              </div>
            )}

            {step === 1 && (
              <div className="rounded-[10px] border border-line-1 bg-code p-3.5 flex flex-col gap-2.5">
                <div className="text-[11px] ops-mono text-ink-3">示意：自动发现候选清单（演示样本）</div>
                <div className="rounded-[8px] border border-line-2 bg-surface-2 p-3 flex items-center justify-between gap-3 flex-wrap">
                  <div className="flex flex-col gap-1">
                    <div className="flex items-center gap-2 flex-wrap">
                      <Server size={13} className="text-mint" aria-hidden="true" />
                      <span className="text-xs font-semibold text-ink-1">orders-api (:8080)</span>
                      <span className="ops-badge ops-badge-ok">发现 /health</span>
                      <span className="ops-badge ops-badge-neutral">APP · HTTP</span>
                    </div>
                    <span className="ops-mono text-[11px] text-ink-3">http://127.0.0.1:8080 · 自动识别为可监控服务</span>
                  </div>
                  <span className="ops-badge ops-badge-volt">真实模式下点此一键接入</span>
                </div>
                <div className="rounded-[8px] border border-line-1 bg-surface p-3 flex items-center justify-between gap-3 flex-wrap opacity-70">
                  <div className="flex flex-col gap-1">
                    <div className="flex items-center gap-2 flex-wrap">
                      <span className="text-xs font-semibold text-ink-2">OpsPilot 自身 (:18088)</span>
                      <span className="ops-badge ops-badge-neutral">已自动排除</span>
                    </div>
                    <span className="ops-mono text-[11px] text-ink-4">平台控制台自身，无需重复接入</span>
                  </div>
                </div>
              </div>
            )}

            {step === 2 && (
              <div className="rounded-[10px] border border-line-1 bg-code p-3.5 flex flex-col gap-2.5">
                <div className="text-[11px] ops-mono text-ink-3">示意：输入 http://你的服务:18080 后的探测报告</div>
                <div className="flex flex-col gap-1.5 text-xs">
                  <div className="flex items-center gap-2 text-mint">
                    <CheckCircle2 size={13} aria-hidden="true" />
                    <span className="ops-mono">/health</span>
                    <span>已发现健康接口（HTTP 200 · status=UP）</span>
                  </div>
                  <div className="flex items-center gap-2 text-mint">
                    <CheckCircle2 size={13} aria-hidden="true" />
                    <span className="ops-mono">/metrics</span>
                    <span>已发现 Prometheus 指标接口</span>
                  </div>
                  <div className="flex items-center gap-2 text-amber">
                    <Lock size={13} aria-hidden="true" />
                    <span className="ops-mono">/logs/tail</span>
                    <span>接口存在但需令牌（401），保存后可在高级模式补鉴权环境变量</span>
                  </div>
                </div>
                <div className="text-[11.5px] text-ink-3 border-t border-line-1 pt-2">
                  缺少某类接口时，会直接列出已试探的路径和补齐建议（例如暴露 /health 或改用 PUSH 上报日志）。
                </div>
              </div>
            )}

            {step === 3 && (
              <div className="grid grid-cols-1 sm:grid-cols-3 gap-2.5 text-xs">
                <div className="rounded-[10px] border border-line-1 bg-code p-3">
                  <div className="font-semibold text-ink-1 mb-1">① 自动盯状态</div>
                  <div className="text-ink-3 leading-relaxed">
                    定期探活服务与依赖端口，分辨真正源头与被连累的下游服务。
                  </div>
                </div>
                <div className="rounded-[10px] border border-line-1 bg-code p-3">
                  <div className="font-semibold text-ink-1 mb-1">② AI 取证排查</div>
                  <div className="text-ink-3 leading-relaxed">
                    出故障自动建单，只拿真实指标和日志说话，帮你定位到具体组件或代码行。
                  </div>
                </div>
                <div className="rounded-[10px] border border-line-1 bg-code p-3">
                  <div className="font-semibold text-ink-1 mb-1">③ 你点头才修复</div>
                  <div className="text-ink-3 leading-relaxed">
                    危险操作一律暂停，展示清楚参数与风险，由你在控制台或群里点同意才执行。
                  </div>
                </div>
              </div>
            )}
          </div>
        </div>

        <div className="ops-dialog-footer justify-between">
          <button
            type="button"
            className="ops-btn-text"
            disabled={step === 0}
            onClick={() => setStep((s) => Math.max(0, s - 1))}
          >
            <ArrowLeft size={13} aria-hidden="true" />
            <span>上一步</span>
          </button>
          <div className="flex items-center gap-2">
            <button type="button" className="ops-btn-text" onClick={onClose}>
              关闭走查
            </button>
            {isLast ? (
              <button
                type="button"
                className="ops-btn-volt"
                onClick={() => {
                  onClose();
                  onSwitchToLive();
                }}
              >
                <span>切到直连后端接入</span>
                <ArrowRight size={13} aria-hidden="true" />
              </button>
            ) : (
              <button
                type="button"
                className="ops-btn-volt"
                onClick={() => setStep((s) => Math.min(WALKTHROUGH_STEPS.length - 1, s + 1))}
              >
                <span>下一步</span>
                <ArrowRight size={13} aria-hidden="true" />
              </button>
            )}
          </div>
        </div>
      </div>
    </dialog>
  );
}
