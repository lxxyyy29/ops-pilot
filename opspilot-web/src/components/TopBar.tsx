import { Activity, Cpu, Radio, RefreshCw, ShieldCheck } from 'lucide-react';
import { useEffect, useState } from 'react';

interface TopBarProps {
  activeView: 'command' | 'chaos' | 'resilience';
  mode: 'live' | 'demo';
  backendOnline: boolean;
  onChangeMode: (mode: 'live' | 'demo') => void;
  onRefresh: () => void;
}

const VIEW_LABELS = {
  command: { title: 'OpsPilot · 智能排障驾驶舱', sub: 'INCIDENT COMMAND · LIVE SSE · ZERO-TRUST HITL' },
  chaos: { title: 'OpsPilot · 四域物理隔离故障靶场', sub: 'DB / APP / REDIS / MQ SANDBOX' },
  resilience: { title: 'OpsPilot · 治理仪表盘与缓存防穿透', sub: 'LUA RATE LIMIT · TTFT CIRCUIT BREAKER · BLOOM' },
};

export function TopBar({ activeView, mode, backendOnline, onChangeMode, onRefresh }: TopBarProps) {
  const [clock, setClock] = useState(() => new Date().toLocaleTimeString('zh-CN', { hour12: false }));

  useEffect(() => {
    const id = window.setInterval(() => {
      setClock(new Date().toLocaleTimeString('zh-CN', { hour12: false }));
    }, 1000);
    return () => window.clearInterval(id);
  }, []);

  const heading = VIEW_LABELS[activeView];

  return (
    <header className="topbar">
      <div className="topbar-title-group">
        <h1 className="topbar-title">
          <Cpu size={16} color="#22d3ee" aria-hidden="true" />
          <span>{heading.title}</span>
        </h1>
        <span className="topbar-sub">{heading.sub}</span>
      </div>

      <div className="topbar-right">
        <div className="infra-pills" aria-label="中间件健康状态">
          <span className="infra-pill">
            <span className="dot dot-green" aria-hidden="true" /> MySQL:13306
          </span>
          <span className="infra-pill">
            <span className="dot dot-green" aria-hidden="true" /> PG16:15432
          </span>
          <span className="infra-pill">
            <span className="dot dot-cyan" aria-hidden="true" /> Redis:16379
          </span>
          <span className="infra-pill">
            <span className="dot dot-green" aria-hidden="true" /> RocketMQ:9876
          </span>
        </div>

        <div className="mode-toggle" role="group" aria-label="运行模式切换">
          <button
            type="button"
            className={`mode-btn ${mode === 'demo' ? 'active-demo' : ''}`}
            aria-pressed={mode === 'demo'}
            onClick={() => onChangeMode('demo')}
          >
            <Activity size={13} aria-hidden="true" /> 互动演示
          </button>
          <button
            type="button"
            className={`mode-btn ${mode === 'live' ? 'active-live' : ''}`}
            aria-pressed={mode === 'live'}
            onClick={() => onChangeMode('live')}
            title={backendOnline ? '后端 8080 已连通' : '需启动 Spring Boot :8080 后实时直连'}
          >
            <Radio size={13} aria-hidden="true" /> 实时直连
            <span className={`dot ${backendOnline ? 'dot-green pulse' : 'dot-amber'}`} aria-hidden="true" />
          </button>
        </div>

        <button
          type="button"
          className="btn btn-sm"
          onClick={onRefresh}
          aria-label="刷新实时遥测状态"
          title="刷新状态"
        >
          <RefreshCw size={12} aria-hidden="true" />
        </button>

        <span className="infra-pill">
          <ShieldCheck size={12} color="#10b981" aria-hidden="true" />
          <span className="mono">{clock}</span>
        </span>
      </div>
    </header>
  );
}
