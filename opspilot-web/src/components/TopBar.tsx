import { Activity, Radio, RefreshCw } from 'lucide-react';

interface TopBarProps {
  activeView: 'command' | 'chaos' | 'resilience' | 'projects';
  mode: 'live' | 'demo';
  backendOnline: boolean;
  onChangeMode: (mode: 'live' | 'demo') => void;
  onRefresh: () => void;
}

const VIEW_LABELS = {
  command: {
    title: '智能排障台',
    sub: '出故障后，看 AI 一步步找出真正原因（RCA 根因定位），重要修复先经你同意再执行（HITL 人工审批）',
  },
  chaos: {
    title: '故障模拟实验室 (Chaos Lab)',
    sub: '独立隔离靶场（四域故障沙箱）：放心制造 DB / APP / Redis / MQ 故障，绝不影响平台自身',
  },
  resilience: {
    title: '系统安全防护 (高可用治理)',
    sub: '三大防崩保护：AI 超时切备用方案（三态熔断降级）、高并发排队防卡死（老化防饥饿限流）、拦恶意乱查（布隆防穿透）',
  },
  projects: {
    title: '我的项目监控 (通用项目接入)',
    sub: '零侵入接入本机或云服务器项目：自动区分真正源头与被连累服务（依赖拓扑归约）并锁定报错代码行',
  },
};

export function TopBar({ activeView, mode, backendOnline, onChangeMode, onRefresh }: TopBarProps) {
  const heading = VIEW_LABELS[activeView];

  return (
    <header className="topbar">
      <div className="topbar-left">
        <h1 className="topbar-title">{heading.title}</h1>
        <span className="topbar-subtitle">{heading.sub}</span>
      </div>

      <div className="topbar-right">
        <div className="mode-toggle" role="group" aria-label="运行模式切换">
          <button
            type="button"
            className={`mode-btn ${mode === 'demo' ? 'active-demo' : ''}`}
            aria-pressed={mode === 'demo'}
            onClick={() => onChangeMode('demo')}
          >
            <Activity size={13} aria-hidden="true" /> 演示模式
          </button>
          <button
            type="button"
            className={`mode-btn ${mode === 'live' ? 'active-live' : ''}`}
            aria-pressed={mode === 'live'}
            onClick={() => onChangeMode('live')}
            title={backendOnline ? '本地后端 :8080 已连通' : '启动 Spring Boot :8080 后可切到实时直连'}
          >
            <Radio size={13} aria-hidden="true" /> 直连后端
            <span className={`dot ${backendOnline ? 'dot-green' : 'dot-amber'}`} aria-hidden="true" />
          </button>
        </div>

        <button
          type="button"
          className="btn btn-sm"
          onClick={onRefresh}
          aria-label="刷新页面数据"
          title="刷新数据"
        >
          <RefreshCw size={13} aria-hidden="true" /> 刷新
        </button>
      </div>
    </header>
  );
}
