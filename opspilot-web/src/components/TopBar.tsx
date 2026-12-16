import { Activity, Radio, RefreshCw } from 'lucide-react';

interface TopBarProps {
  activeView: 'command' | 'chaos' | 'resilience' | 'ragent';
  mode: 'live' | 'demo';
  backendOnline: boolean;
  onChangeMode: (mode: 'live' | 'demo') => void;
  onRefresh: () => void;
}

const VIEW_LABELS = {
  command: {
    title: '故障排障演练台',
    sub: '模拟告警进来后，看 AI 如何自动取证、定位根因，并在高危修复前请求人工确认',
  },
  chaos: {
    title: '四域故障模拟靶场',
    sub: '独立沙箱环境：放心制造 DB / APP / Redis / MQ 故障，不会影响排障平台自身',
  },
  resilience: {
    title: '高可用治理与防穿透',
    sub: '验证三大保护机制：大模型卡死自动熔断降级、分级防饥饿限流、布隆拦截恶意扫描',
  },
  ragent: {
    title: '接入项目：本地 Ragent 监控排查',
    sub: '零侵入探测本地 Ragent 9 大服务端口 + 扫描 backend.log + 联动 PG16 手册自动建单',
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
