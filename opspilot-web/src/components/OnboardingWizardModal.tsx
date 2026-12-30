import { Alert, Button, Input, Modal, Steps } from 'antd';
import { Check, CheckCircle2, Compass, Copy, ExternalLink, Globe, Radar, RefreshCw, Terminal } from 'lucide-react';
import { useMemo, useState } from 'react';
import { getApiBaseUrl, liveApi, type AuthUser } from '../api/opspilotApi';

const STORAGE_KEY = 'opspilot.onboarding.done';

const FORMAT_OPTIONS = [
  {
    source: 'jsonlog',
    label: 'JSON 日志',
    desc: '任意语言结构化日志一行就能接，最推荐新手先试。',
    sample: (base: string) =>
      `curl -X POST "${base}/api/ingest/jsonlog" \\\n  -H "X-OpsPilot-Api-Key: 你的_ONCALL_SRE_Key" \\\n  -H "Content-Type: application/json" \\\n  -d '{"level":"ERROR","service":"my-app","msg":"db timeout order 123"}'`,
  },
  {
    source: 'health',
    label: '健康检查',
    desc: '兼容 Spring Actuator、K8s probe 与通用 status JSON。',
    sample: (base: string) =>
      `curl -X POST "${base}/api/ingest/health" \\\n  -H "X-OpsPilot-Api-Key: 你的_ONCALL_SRE_Key" \\\n  -H "Content-Type: application/json" \\\n  -d '{"status":"DOWN","service":"my-app"}'`,
  },
  {
    source: 'otlp',
    label: 'OTLP Logs/Traces',
    desc: '标准 OpenTelemetry JSON（支持日志与错误 Span）。',
    sample: (base: string) =>
      `curl -X POST "${base}/api/ingest/otlp" \\\n  -H "X-OpsPilot-Api-Key: 你的_ONCALL_SRE_Key" \\\n  -H "Content-Type: application/json" \\\n  -d '{"resourceSpans":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"my-app"}}]},"scopeSpans":[{"spans":[{"traceId":"t1","spanId":"s1","name":"GET /pay","status":{"code":2,"message":"timeout"}}]}]}]}'`,
  },
  {
    source: 'prometheus',
    label: 'Prometheus /metrics',
    desc: '直接推送 exposition 文本，自动解析 {service=...} 与 up==0。',
    sample: (base: string) =>
      `curl -X POST "${base}/api/ingest/prometheus" \\\n  -H "X-OpsPilot-Api-Key: 你的_ONCALL_SRE_Key" \\\n  -H "Content-Type: text/plain" \\\n  --data-binary $'up{service="my-app"} 0\\n'`,
  },
  {
    source: 'docker',
    label: 'Docker 事件',
    desc: '容器 oom/die(非零)/unhealthy 自动转为高危信号。',
    sample: (base: string) =>
      `curl -X POST "${base}/api/ingest/docker" \\\n  -H "X-OpsPilot-Api-Key: 你的_ONCALL_SRE_Key" \\\n  -H "Content-Type: application/json" \\\n  -d '{"container":"my-app-1","action":"die","exitCode":"137"}'`,
  },
];

export function shouldAutoOpenOnboarding(): boolean {
  try {
    return window.localStorage.getItem(STORAGE_KEY) !== '1';
  } catch {
    return false;
  }
}

export function markOnboardingDone(): void {
  try {
    window.localStorage.setItem(STORAGE_KEY, '1');
  } catch {
    // ignore
  }
}

interface OnboardingWizardModalProps {
  open: boolean;
  mode: 'live' | 'demo';
  isStandalone?: boolean;
  authUser: AuthUser | null;
  onClose: () => void;
  onOpenGuide?: () => void;
  onJumpToView: (view: 'command' | 'chaos' | 'resilience' | 'projects') => void;
  onSwitchMode: (mode: 'live' | 'demo') => void;
  onShowToast: (msg: string) => void;
  onRunDemo?: () => void;
  onOpenProjectOnboarding?: (opts?: { tab?: 'probe' | 'discover'; initialUrl?: string }) => void;
}

export function OnboardingWizardModal({
  open,
  mode,
  isStandalone = false,
  authUser,
  onClose,
  onOpenGuide,
  onJumpToView,
  onSwitchMode,
  onShowToast,
  onRunDemo,
  onOpenProjectOnboarding,
}: OnboardingWizardModalProps) {
  const [step, setStep] = useState(0);
  const [selectedSource, setSelectedSource] = useState('jsonlog');
  const [quickUrl, setQuickUrl] = useState('');
  const [copied, setCopied] = useState(false);
  const [checking, setChecking] = useState(false);
  const [checkResult, setCheckResult] = useState<{ signals: number; tickets: number; err?: string } | null>(null);
  const directStandaloneStep0 = isStandalone && mode === 'live' && Boolean(onOpenProjectOnboarding) && step === 0;

  const baseUrl = useMemo(() => getApiBaseUrl() || (typeof window !== 'undefined' ? window.location.origin : 'http://127.0.0.1:18088'), [open]);
  const currentFmt = useMemo(
    () => FORMAT_OPTIONS.find((f) => f.source === selectedSource) ?? FORMAT_OPTIONS[0],
    [selectedSource],
  );
  const curlCmd = currentFmt.sample(baseUrl);

  const handleCopy = () => {
    navigator.clipboard?.writeText(curlCmd).then(
      () => {
        setCopied(true);
        onShowToast('已复制接入命令');
        window.setTimeout(() => setCopied(false), 1800);
      },
      () => onShowToast('复制失败，请手动选中复制'),
    );
  };

  const handleVerifyLive = async () => {
    setChecking(true);
    setCheckResult(null);
    try {
      const [sigs, tks] = await Promise.all([
        liveApi.listSignals({ limit: 5 }),
        liveApi.listTickets('real', 30),
      ]);
      setCheckResult({ signals: sigs.length, tickets: tks.length });
    } catch (e) {
      setCheckResult({
        signals: 0,
        tickets: 0,
        err: e instanceof Error ? e.message : '请先登录直连后端后再检测',
      });
    } finally {
      setChecking(false);
    }
  };

  const finish = () => {
    markOnboardingDone();
    onClose();
  };

  return (
    <Modal
      open={open}
      onCancel={onClose}
      width={680}
      title={
        <div className="flex items-center gap-2">
          <Compass size={16} className="text-volt" />
          <span>快速上手</span>
        </div>
      }
      footer={
        <div className="flex items-center justify-between gap-2 flex-wrap">
          <div className="flex items-center gap-2">
            <Button size="small" onClick={finish}>
              不再自动弹出
            </Button>
            {onOpenGuide && (
              <Button
                size="small"
                onClick={() => {
                  onClose();
                  onOpenGuide();
                }}
              >
                查看完整使用说明
              </Button>
            )}
          </div>
          <div className="flex items-center gap-2">
            {step > 0 && (
              <Button size="small" onClick={() => setStep((s) => s - 1)}>
                上一步
              </Button>
            )}
            {step === 0 ? null : step < 3 ? (
              <Button type="primary" size="small" onClick={() => setStep((s) => s + 1)}>
                下一步
              </Button>
            ) : (
              <Button type="primary" size="small" onClick={finish}>
                完成并进入控制台
              </Button>
            )}
          </div>
        </div>
      }
    >
      <div className="flex flex-col gap-4 pt-1">
        {!directStandaloneStep0 && (
          <Steps
            size="small"
            current={step}
            onChange={setStep}
            items={[
              { title: '选择方式' },
              { title: '开始接入' },
              { title: '复制发送命令' },
              { title: '确认第一条结果' },
            ]}
          />
        )}

        {step === 0 && directStandaloneStep0 && (
          <div className="flex flex-col gap-3" data-testid="standalone-direct-onboarding">
            <p className="text-xs text-slate-300 m-0 leading-relaxed">
              贴上你的服务网址，或从本机端口里选一个，一键开启自动盯梢；出问题会自动建单并弹系统通知。
            </p>
            <div className="rounded-[12px] border border-[var(--ops-volt)]/45 bg-white/[0.04] p-3.5 flex flex-col gap-2.5">
              <label className="text-xs font-semibold text-slate-100" htmlFor="onboarding-quick-url">
                方式 1：贴网址自动识别
              </label>
              <div className="flex items-center gap-2 flex-wrap sm:flex-nowrap">
                <Input
                  id="onboarding-quick-url"
                  data-testid="onboarding-quick-url"
                  className="ops-mono"
                  placeholder="例如：http://127.0.0.1:8080"
                  value={quickUrl}
                  onChange={(e) => setQuickUrl(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && !e.nativeEvent.isComposing) {
                      e.preventDefault();
                      markOnboardingDone();
                      onClose();
                      onOpenProjectOnboarding?.({ tab: 'probe', initialUrl: quickUrl.trim() || undefined });
                    }
                  }}
                />
                <Button
                  type="primary"
                  icon={<Globe size={13} />}
                  data-testid="onboarding-quick-start-btn"
                  onClick={() => {
                    markOnboardingDone();
                    onClose();
                    onOpenProjectOnboarding?.({ tab: 'probe', initialUrl: quickUrl.trim() || undefined });
                  }}
                >
                  开始盯
                </Button>
              </div>
              <div className="flex items-center gap-2 flex-wrap pt-0.5">
                <Button
                  size="small"
                  icon={<Radar size={13} />}
                  data-testid="onboarding-pick-local-btn"
                  onClick={() => {
                    markOnboardingDone();
                    onClose();
                    onOpenProjectOnboarding?.({ tab: 'discover' });
                  }}
                >
                  方式 2：选本机端口
                </Button>
                <Button
                  size="small"
                  onClick={() => {
                    onSwitchMode('demo');
                    onJumpToView('command');
                    finish();
                    onRunDemo?.();
                  }}
                >
                  先看演示（30 秒）
                </Button>
              </div>
            </div>
            <details className="ops-disclosure" data-testid="onboarding-advanced-protocols">
              <summary>高级：手动推送日志/指标信号（5 种格式，可选）</summary>
              <div className="ops-disclosure-body flex flex-col gap-2">
                <p className="text-[11px] text-slate-400 m-0">
                  不方便暴露健康接口时，也可让服务把下列格式主动推送给 OpsPilot。
                </p>
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                  {FORMAT_OPTIONS.map((opt) => (
                    <button
                      key={opt.source}
                      type="button"
                      onClick={() => {
                        setSelectedSource(opt.source);
                        setStep(2);
                      }}
                      className="text-left p-2.5 rounded border border-white/10 bg-white/[0.02] hover:border-white/25 transition-colors"
                    >
                      <div className="flex items-center justify-between">
                        <span className="text-xs font-semibold text-slate-100">{opt.label}</span>
                        <span className="text-[10px] font-mono text-slate-400">{opt.source}</span>
                      </div>
                      <p className="text-[11px] text-slate-400 m-0 mt-1">{opt.desc}</p>
                    </button>
                  ))}
                </div>
              </div>
            </details>
          </div>
        )}

        {step === 0 && !directStandaloneStep0 && (
          <div className="flex flex-col gap-3">
            <p className="text-xs text-slate-400 m-0">
              OpsPilot 帮你盯服务故障：出问题自动建单，AI 查现场证据定位原因，危险修复停下来等你确认。你想先怎么开始？
            </p>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
              <button
                type="button"
                onClick={() => {
                  if (mode !== 'demo') onSwitchMode('demo');
                  onJumpToView('command');
                  finish();
                  // 引导 toast 由 handleRunScenario 在演示工单建好后发出，避免被中间提示覆盖
                  onRunDemo?.();
                }}
                className="text-left p-4 rounded border border-[var(--ops-volt)] bg-white/[0.06] hover:bg-white/[0.09] transition-colors"
              >
                <div className="text-sm font-semibold text-slate-100">先看演示（30 秒）</div>
                <p className="text-[11px] text-slate-400 m-0 mt-1.5 leading-relaxed">
                  不用配置。直接模拟一次数据库故障，看 AI 怎么排查、怎么等你确认、修完怎么复查。
                </p>
              </button>
              <button
                type="button"
                onClick={() => setStep(1)}
                className="text-left p-4 rounded border border-white/10 bg-white/[0.02] hover:border-white/25 transition-colors"
              >
                <div className="text-sm font-semibold text-slate-100">
                  {mode === 'demo' ? '看看接入流程（演示走查）' : '接入我的项目'}
                </div>
                <p className="text-[11px] text-slate-400 m-0 mt-1.5 leading-relaxed">
                  {mode === 'demo'
                    ? '当前是演示模式，先走查一遍接入步骤；想接入真实项目需先切到直连后端模式。'
                    : '支持自动发现本机服务、粘贴地址智能探测，或推信号自动建单。'}
                </p>
              </button>
            </div>
          </div>
        )}

        {step === 1 && (
          <div className="flex flex-col gap-2.5">
            {mode === 'demo' && (
              <Alert
                type="warning"
                showIcon
                message="当前是演示模式：下面仅作流程走查，不会写入真实数据"
                description={
                  <div className="flex items-center justify-between gap-2 flex-wrap pt-0.5">
                    <span>演示数据与真实后端严格隔离。准备接自己项目时，先一键切到直连后端。</span>
                    <Button size="small" type="primary" onClick={() => onSwitchMode('live')}>
                      切到直连后端
                    </Button>
                  </div>
                }
              />
            )}
            {mode === 'live' && onOpenProjectOnboarding && (
              <Alert
                type="success"
                showIcon
                message="更省事：不用手动抄命令，直接贴网址或选本机端口即可一键开始盯"
                action={
                  <Button
                    size="small"
                    type="primary"
                    data-testid="wizard-go-auto-btn"
                    onClick={() => {
                      markOnboardingDone();
                      onClose();
                      onOpenProjectOnboarding({ tab: 'probe' });
                    }}
                  >
                    去自动接入
                  </Button>
                }
              />
            )}
            <details className="ops-disclosure" open={mode === 'demo'}>
              <summary>高级：手动推送日志/指标信号（5 种格式，可选）</summary>
              <div className="ops-disclosure-body flex flex-col gap-2">
                <p className="text-xs text-slate-400 m-0">
                  不用改你的程序：把下面任意一种信号推过来，故障就会自动建单，AI 拿着现场证据帮你排查。
                </p>
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-2">
                  {FORMAT_OPTIONS.map((opt) => {
                    const active = opt.source === selectedSource;
                    return (
                      <button
                        key={opt.source}
                        type="button"
                        onClick={() => setSelectedSource(opt.source)}
                        className={`text-left p-3 rounded border transition-colors ${
                          active
                            ? 'border-[var(--ops-volt)] bg-white/[0.06]'
                            : 'border-white/10 bg-white/[0.02] hover:border-white/25'
                        }`}
                      >
                        <div className="flex items-center justify-between">
                          <span className="text-xs font-semibold text-slate-100">{opt.label}</span>
                          <span className="text-[10px] font-mono text-slate-400">{opt.source}</span>
                        </div>
                        <p className="text-[11px] text-slate-400 m-0 mt-1">{opt.desc}</p>
                      </button>
                    );
                  })}
                </div>
              </div>
            </details>
          </div>
        )}

        {step === 2 && (
          <div className="flex flex-col gap-3">
            <Alert
              type={mode === 'demo' ? 'warning' : 'info'}
              showIcon
              message={
                mode === 'demo'
                  ? '演示模式走查示例（切到直连后端并建 Key 后再实际发送）'
                  : '发送前先准备一把 API Key（或使用演示档预置工单）'
              }
              description={
                <span>
                  用管理员登录「项目接入与通知中心 → AI 凭证与审计 (MCP)」生成 <code>ONCALL_SRE</code> Key 后替换命令中的占位符；
                  {mode === 'demo' ? '当前为演示模式，不会向真实后端发请求。' : '只想先逛界面可以直接切到「演示模式」。'}
                </span>
              }
            />
            <div className="relative rounded border border-white/10 bg-black/40 p-3">
              <div className="flex items-center justify-between mb-1.5">
                <span className="text-[11px] font-mono text-slate-400 flex items-center gap-1">
                  <Terminal size={12} /> {currentFmt.label} ({currentFmt.source})
                </span>
                <Button size="small" icon={copied ? <Check size={12} /> : <Copy size={12} />} onClick={handleCopy}>
                  {copied ? '已复制' : '复制命令'}
                </Button>
              </div>
              <pre className="m-0 text-[11px] font-mono text-emerald-300 whitespace-pre-wrap break-all leading-relaxed">
                {curlCmd}
              </pre>
            </div>
            <div className="flex items-center gap-2 flex-wrap">
              <Button
                size="small"
                icon={<ExternalLink size={12} />}
                onClick={() => {
                  onJumpToView('projects');
                  onClose();
                }}
              >
                去「项目接入与通知中心」建 Key / 配通知渠道
              </Button>
              {mode !== 'demo' && (
                <Button size="small" onClick={() => onSwitchMode('demo')}>
                  切到演示模式预览
                </Button>
              )}
            </div>
          </div>
        )}

        {step === 3 && (
          <div className="flex flex-col gap-3">
            <p className="text-xs text-slate-400 m-0">
              发送完成后，点击下方按钮检查是否已收到真实信号或工单。
            </p>
            {mode === 'live' && authUser ? (
              <div className="flex items-center gap-2">
                <Button
                  type="primary"
                  size="small"
                  icon={<RefreshCw size={12} />}
                  loading={checking}
                  onClick={() => void handleVerifyLive()}
                >
                  检测我的第一条信号与工单
                </Button>
                {checkResult && !checkResult.err && (
                  <span className="text-xs text-emerald-400 flex items-center gap-1">
                    <CheckCircle2 size={14} />
                    已检测到 <strong>{checkResult.signals}</strong> 条最近信号 / <strong>{checkResult.tickets}</strong> 张工单
                  </span>
                )}
              </div>
            ) : (
              <Alert
                type="warning"
                showIcon
                message="当前为演示模式或未登录直连后端"
                description="演示模式已预置完整工单与证据链，你可以直接点击下方「去智能排障台」查看；若要检测真实上报数据，请切到「直连后端」并登录。"
              />
            )}
            {checkResult?.err && <Alert type="error" showIcon message={checkResult.err} />}
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-2 pt-1">
              <Button
                onClick={() => {
                  onJumpToView('command');
                  finish();
                }}
              >
                查看智能排障台与诊断结论
              </Button>
              <Button
                onClick={() => {
                  onJumpToView('projects');
                  finish();
                }}
              >
                配置通知渠道 / AI 凭证
              </Button>
            </div>
          </div>
        )}
      </div>
    </Modal>
  );
}
