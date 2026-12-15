import { Flame, Radar, Shield, Terminal } from 'lucide-react';
import { useCallback, useEffect, useRef, useState } from 'react';
import { checkBackendHealth, liveApi } from './api/opspilotApi';
import { AgentTimelineStage } from './components/AgentTimelineStage';
import { ChaosLabView } from './components/ChaosLabView';
import { ResilienceView } from './components/ResilienceView';
import { TelemetryStrip } from './components/TelemetryStrip';
import { TicketQueuePanel } from './components/TicketQueuePanel';
import { TopBar } from './components/TopBar';
import { createInitialDemoSnapshot } from './demo/demoEngine';
import type {
  CacheStats,
  FaultDomain,
  HitlPendingAction,
  OpsTicket,
  OpsTicketEvent,
  SimulatorStatus,
} from './types/opspilot';

type NavView = 'command' | 'chaos' | 'resilience';

export default function App() {
  const initialDemo = useRef(createInitialDemoSnapshot()).current;

  const [activeView, setActiveView] = useState<NavView>('command');
  const [mode, setMode] = useState<'live' | 'demo'>('demo');
  const [backendOnline, setBackendOnline] = useState(false);

  const [simStatus, setSimStatus] = useState<SimulatorStatus>(initialDemo.simulatorStatus);
  const [cacheStats, setCacheStats] = useState<CacheStats>(initialDemo.cacheStats);
  const [tickets, setTickets] = useState<OpsTicket[]>(initialDemo.tickets);
  const [eventsByTicket, setEventsByTicket] = useState<Record<number, OpsTicketEvent[]>>(
    initialDemo.eventsByTicket,
  );
  const [hitlActions, setHitlActions] = useState<Record<number, HitlPendingAction>>(initialDemo.hitlActions);
  const [selectedTicketId, setSelectedTicketId] = useState<number | null>(initialDemo.tickets[0]?.id ?? null);

  const [busyAction, setBusyAction] = useState<string | null>(null);
  const [replaying, setReplaying] = useState(false);
  const [scanning, setScanning] = useState(false);
  const [lastScanSummary, setLastScanSummary] = useState<string | null>(null);
  const [toast, setToast] = useState<string | null>(null);

  const eventSeqRef = useRef(3000);
  const ticketIdSeqRef = useRef(103);
  const timersRef = useRef<number[]>([]);

  const showToast = useCallback((msg: string) => {
    setToast(msg);
    const id = window.setTimeout(() => setToast(null), 3200);
    timersRef.current.push(id);
  }, []);

  const refreshLiveData = useCallback(async () => {
    const [sim, list, stats] = await Promise.all([
      liveApi.getSimulatorStatus(),
      liveApi.listTickets(),
      liveApi.getCacheStats(),
    ]);
    setSimStatus(sim);
    setTickets(list);
    setCacheStats(stats);
    if (list.length > 0) {
      setSelectedTicketId((prev) => (prev && list.some((t) => t.id === prev) ? prev : list[0].id));
    }
  }, []);

  useEffect(() => {
    let active = true;
    checkBackendHealth().then((ok) => {
      if (!active) return;
      setBackendOnline(ok);
      if (ok) {
        setMode('live');
        refreshLiveData().catch(() => {});
      }
    });
    return () => {
      active = false;
      timersRef.current.forEach((t) => window.clearTimeout(t));
    };
  }, [refreshLiveData]);

  // Live 模式下自动接入真实 EventSource SSE
  useEffect(() => {
    if (mode !== 'live' || !selectedTicketId) return;
    let cancelled = false;

    liveApi
      .getTicketEvents(selectedTicketId, 0)
      .then((history) => {
        if (!cancelled) {
          setEventsByTicket((prev) => ({ ...prev, [selectedTicketId]: history }));
        }
      })
      .catch(() => {});

    const es = new EventSource(`/api/tickets/${selectedTicketId}/stream`);
    const eventTypes: OpsTicketEvent['eventType'][] = [
      'state_change',
      'rag_hit',
      'tool_call',
      'tool_result',
      'thought',
      'rca_report',
      'hitl_card',
      'verify_result',
      'error',
      'done',
    ];

    const listener = (evt: MessageEvent) => {
      const eventId = Number(evt.lastEventId) || Date.now();
      const newEvent: OpsTicketEvent = {
        id: eventId,
        ticketId: selectedTicketId,
        eventType: evt.type as OpsTicketEvent['eventType'],
        agentName: 'OpsPilot-Live',
        payloadJson: evt.data,
        createTime: new Date().toISOString(),
      };
      setEventsByTicket((prev) => {
        const list = prev[selectedTicketId] ?? [];
        if (list.some((item) => item.id === eventId)) return prev;
        return { ...prev, [selectedTicketId]: [...list, newEvent] };
      });
      if (evt.type === 'done' || evt.type === 'state_change') {
        refreshLiveData().catch(() => {});
      }
    };

    eventTypes.forEach((t) => es.addEventListener(t, listener));
    return () => {
      cancelled = true;
      es.close();
    };
  }, [mode, selectedTicketId, refreshLiveData]);

  const handleChangeMode = async (nextMode: 'live' | 'demo') => {
    if (nextMode === 'live') {
      const ok = await checkBackendHealth();
      setBackendOnline(ok);
      if (!ok) {
        showToast('后端 :8080 未启动，保持「互动演示模式」以便免启动预览');
        return;
      }
      setMode('live');
      await refreshLiveData();
      showToast('已切换至实时直连模式（Spring Boot :8080）');
    } else {
      setMode('demo');
      showToast('已切换至互动演示模式（无需启动后端）');
    }
  };

  const handleTriggerFault = async (domain: 'DB' | 'APP') => {
    setBusyAction(domain);
    try {
      if (mode === 'live') {
        await liveApi.triggerFault(domain);
        await refreshLiveData();
        showToast(`已通过真实靶场点燃 ${domain} 故障`);
        return;
      }

      setSimStatus((prev) =>
        domain === 'DB'
          ? {
              ...prev,
              simulator: { ...prev.simulator, dbFaultActive: true },
              dbPool: {
                ...prev.dbPool,
                activeConnections: 5,
                idleConnections: 0,
                threadsAwaitingConnection: 16,
              },
              activeSlowSqlCount: 5,
            }
          : {
              ...prev,
              simulator: {
                ...prev.simulator,
                appNpeEnabled: true,
                appPoolSaturated: true,
                appRejectedCount: prev.simulator.appRejectedCount + 6,
                bufferedErrorLogs: prev.simulator.bufferedErrorLogs + 7,
              },
              appThreadPool: {
                ...prev.appThreadPool,
                activeCount: 4,
                poolSize: 4,
                queueSize: 20,
                rejectedCount: prev.appThreadPool.rejectedCount + 6,
              },
            },
      );
      showToast(
        domain === 'DB'
          ? 'DB 靶场池 5/5 已打满（控制面主库 RT 仍 < 20ms）'
          : 'APP NPE 开关已开启，sim-biz- 线程池队列 20/20 满载',
      );
    } finally {
      setBusyAction(null);
    }
  };

  const handleRecoverFault = async (domain: 'DB' | 'APP' | 'ALL') => {
    setBusyAction('RECOVER');
    try {
      if (mode === 'live') {
        await liveApi.recoverFault(domain);
        await refreshLiveData();
        showToast(`已一键恢复 ${domain} 靶场故障`);
        return;
      }

      setSimStatus((prev) => ({
        ...prev,
        simulator: {
          ...prev.simulator,
          dbFaultActive: domain === 'APP' ? prev.simulator.dbFaultActive : false,
          appNpeEnabled: domain === 'DB' ? prev.simulator.appNpeEnabled : false,
          appPoolSaturated: domain === 'DB' ? prev.simulator.appPoolSaturated : false,
        },
        dbPool:
          domain === 'APP'
            ? prev.dbPool
            : { ...prev.dbPool, activeConnections: 0, idleConnections: 2, threadsAwaitingConnection: 0 },
        appThreadPool:
          domain === 'DB'
            ? prev.appThreadPool
            : { ...prev.appThreadPool, activeCount: 0, queueSize: 0 },
        activeSlowSqlCount: domain === 'APP' ? prev.activeSlowSqlCount : 0,
      }));
      showToast('靶场已一键复原：白名单 KILL QUERY 清理慢 SQL，线程池队列已清空');
    } finally {
      setBusyAction(null);
    }
  };

  const handleDispatchAlert = async (domain: FaultDomain, stormBurst = false) => {
    setBusyAction('ALERT');
    try {
      const rand = Math.random().toString(16).slice(2, 8).toUpperCase();
      if (mode === 'live') {
        const res = await liveApi.ingestAlert({
          serviceName: 'order-service',
          alertFingerprint: stormBurst ? 'live-storm-db-pool' : `live-${domain.toLowerCase()}-${rand}`,
          faultDomain: domain,
          severity: 'P0',
          payload: {
            alertName: domain === 'DB' ? 'HikariPoolExhausted' : 'OrderEndpoint500Spike',
            summary:
              domain === 'DB'
                ? 'order-service 数据库连接池持续 100% 占满'
                : '订单接口 NPE 报错激增且线程池拒绝任务',
          },
        });
        await refreshLiveData();
        setSelectedTicketId(res.ticketId);
        showToast(`工单 ${res.ticketNo} 已接入（收敛=${res.deduplicated ? '是' : '否'}，计数=${res.alertCount}）`);
        return;
      }

      // Demo 模式：真实逐步演播 SSE 瀑布流！
      const newId = ticketIdSeqRef.current++;
      const ticketNo = `OPS-20261216-${rand}`;
      const traceId = Math.random().toString(16).slice(2, 18);
      const isDb = domain !== 'APP';
      const alertCount = stormBurst ? 100 : 1;

      const newTicket: OpsTicket = {
        id: newId,
        ticketNo,
        serviceName: 'order-service',
        alertFingerprint: isDb ? `fp:db-pool-${rand}` : `fp:app-npe-${rand}`,
        activeFingerprint: isDb ? `fp:db-pool-${rand}` : `fp:app-npe-${rand}`,
        faultDomain: isDb ? 'DB' : 'APP',
        severity: 'P0',
        status: 'PENDING',
        diagnosisMode: 'AI',
        alertCount,
        lastFiredAt: new Date().toISOString(),
        alertPayload: JSON.stringify({
          alertName: isDb ? 'HikariPoolExhausted' : 'OrderEndpoint500Spike',
          summary: stormBurst
            ? '100 并发告警风暴经 Redis Lua 收敛为 1 单'
            : isDb
              ? 'order-service 数据库连接池持续 100% 占满'
              : '订单接口 /api/simulator/order 抛出 NPE 且线程池队列打满',
        }),
        rcaSummary: null,
        evidenceSnapshot: null,
        ownerNode: 'opspilot-node-01',
        version: 0,
        createTime: new Date().toISOString(),
        traceId,
      };

      const pushEv = (
        eventType: OpsTicketEvent['eventType'],
        agentName: string,
        payload: Record<string, unknown>,
      ) => {
        const ev: OpsTicketEvent = {
          id: ++eventSeqRef.current,
          ticketId: newId,
          eventType,
          agentName,
          payloadJson: JSON.stringify(payload),
          createTime: new Date().toISOString(),
        };
        setEventsByTicket((prev) => ({ ...prev, [newId]: [...(prev[newId] ?? []), ev] }));
      };

      setTickets((prev) => [newTicket, ...prev]);
      setSelectedTicketId(newId);
      setEventsByTicket((prev) => ({ ...prev, [newId]: [] }));
      pushEv('state_change', 'StateMachine', {
        from: null,
        to: 'PENDING',
        reason: stormBurst
          ? 'Redis Lua 拦截 99 次并发重复，RocketMQ Half Message COMMIT 仅建 1 单'
          : 'RocketMQ Half Message COMMIT 建单成功，已写入 Redisson 布隆过滤器',
      });

      const schedule = (ms: number, fn: () => void) => {
        const tid = window.setTimeout(fn, ms);
        timersRef.current.push(tid);
      };

      schedule(550, () => {
        setTickets((prev) =>
          prev.map((t) => (t.id === newId ? { ...t, status: 'INVESTIGATING', version: 1 } : t)),
        );
        pushEv('state_change', 'TicketInvestigateConsumer', {
          from: 'PENDING',
          to: 'INVESTIGATING',
          reason: `ops_mq_idempotent 抢占 180s 崩溃租约 (traceId=${traceId})`,
        });
      });

      schedule(1100, () => {
        pushEv('thought', isDb ? 'DB-Investigator' : 'APP-Investigator', {
          step: 1,
          thought: isDb
            ? '已通过技能动态遮蔽锁定 DB 只读探针工具，开始采集 HikariCP 水位与 SHOW FULL PROCESSLIST。'
            : '规则预分诊锁定 APP 域，开始拉取环形缓冲错误日志与 sim-biz- 线程池水位。',
        });
        pushEv('tool_call', isDb ? 'DB-Investigator' : 'APP-Investigator', {
          step: 1,
          toolName: isDb ? 'getHikariPoolMetrics' : 'tailAppErrorLogs',
          arguments: isDb ? '{}' : '{"limit":10}',
        });
      });

      schedule(1750, () => {
        const ev1Data = isDb
          ? { poolName: 'opspilot-sim-target-pool', activeConnections: 5, maxPoolSize: 5, threadsAwaitingConnection: 14 }
          : [{ exceptionType: 'NullPointerException', endpoint: '/api/simulator/order', message: 'discountContext is null' }];
        pushEv('tool_result', isDb ? 'DB-Investigator' : 'APP-Investigator', {
          step: 1,
          evidenceId: 'EV-1',
          toolName: isDb ? 'getHikariPoolMetrics' : 'tailAppErrorLogs',
          result: ev1Data,
        });
        pushEv('tool_call', isDb ? 'DB-Investigator' : 'APP-Investigator', {
          step: 1,
          toolName: isDb ? 'queryActiveSlowSql' : 'getJvmThreadPoolMetrics',
          arguments: isDb ? '{"minDurationSec":1}' : '{}',
        });
      });

      schedule(2450, () => {
        const ev2Data = isDb
          ? [{ processId: 40991, db: 'opspilot_sim', durationSec: 22, sqlText: 'SELECT SLEEP(30) /* opspilot-sim-slow-sql */' }]
          : { poolName: 'sim-biz-', activeCount: 4, maxPoolSize: 4, queueSize: 20, queueCapacity: 20, rejectedCount: 9 };
        pushEv('tool_result', isDb ? 'DB-Investigator' : 'APP-Investigator', {
          step: 1,
          evidenceId: 'EV-2',
          toolName: isDb ? 'queryActiveSlowSql' : 'getJvmThreadPoolMetrics',
          result: ev2Data,
        });

        const summary = isDb
          ? '【故障现象】order-service 数据库连接池 5/5 打满导致业务请求超时。\n【核心根因】依据 [EV-1] 靶场连接池满载且 14 线程等待；依据 [EV-2] 捕获到 opspilot-sim-slow-sql 长耗时慢 SQL (processId=40991)。\n【闭环结果】已完成取证并输出处置方案，工单落终态 RESOLVED 并释放 active_fingerprint。'
          : '【故障现象】/api/simulator/order 接口报错 500 且线程池拒绝新任务。\n【核心根因】依据 [EV-1] 订单定价上下文为空触发 NullPointerException；依据 [EV-2] sim-biz- 线程池队列 20/20 满载并拒绝 9 次。\n【闭环结果】建议开启端点降级开关，工单已闭环释放活跃指纹。';

        const snapshot = JSON.stringify([
          { evidenceId: 'EV-1', toolName: isDb ? 'getHikariPoolMetrics' : 'tailAppErrorLogs', argumentsJson: '{}', result: {}, collectedAt: new Date().toISOString() },
          { evidenceId: 'EV-2', toolName: isDb ? 'queryActiveSlowSql' : 'getJvmThreadPoolMetrics', argumentsJson: '{}', result: ev2Data, collectedAt: new Date().toISOString() },
        ]);

        pushEv('rca_report', 'RcaSynthesizer', { summary, evidenceCount: 2, stepsExecuted: 2 });
        pushEv('done', 'System', { ticketId: newId, done: true, activeFingerprintReleased: true });

        setTickets((prev) =>
          prev.map((t) =>
            t.id === newId
              ? {
                  ...t,
                  status: 'RESOLVED',
                  activeFingerprint: null,
                  rcaSummary: summary,
                  evidenceSnapshot: snapshot,
                  version: 2,
                }
              : t,
          ),
        );
      });

      showToast(stormBurst ? '已模拟 100 并发风暴：收敛为 1 单并实时推流' : `工单 ${ticketNo} 已拉起实时排障流`);
    } finally {
      setBusyAction(null);
    }
  };

  const handleSimulateDisconnectReplay = () => {
    if (!selectedTicketId) return;
    const full = eventsByTicket[selectedTicketId] ?? [];
    if (full.length < 2) return;

    const cutIndex = Math.max(1, Math.floor(full.length / 2));
    const kept = full.slice(0, cutIndex);
    const missed = full.slice(cutIndex);
    const lastId = kept[kept.length - 1].id;

    setReplaying(true);
    setEventsByTicket((prev) => ({ ...prev, [selectedTicketId]: kept }));
    showToast(`模拟断网：仅保留至 Last-Event-ID=${lastId}，1.2s 后自动重连补发 ${missed.length} 条漏收事件...`);

    const tid = window.setTimeout(() => {
      setEventsByTicket((prev) => ({ ...prev, [selectedTicketId]: [...kept, ...missed] }));
      setReplaying(false);
      showToast(`重连成功！已按 idx_ticket_seq 精准补发 id > ${lastId} 的 ${missed.length} 条事件，零丢失`);
    }, 1200);
    timersRef.current.push(tid);
  };

  const handleHitlDecision = (ticketId: number, decision: 'APPROVE' | 'REJECT') => {
    setHitlActions((prev) => {
      const current = prev[ticketId];
      if (!current) return prev;
      return {
        ...prev,
        [ticketId]: { ...current, status: decision === 'APPROVE' ? 'EXECUTED' : 'REJECTED' },
      };
    });

    const addEvent = (type: OpsTicketEvent['eventType'], agent: string, payload: Record<string, unknown>) => {
      const ev: OpsTicketEvent = {
        id: ++eventSeqRef.current,
        ticketId,
        eventType: type,
        agentName: agent,
        payloadJson: JSON.stringify(payload),
        createTime: new Date().toISOString(),
      };
      setEventsByTicket((prev) => ({ ...prev, [ticketId]: [...(prev[ticketId] ?? []), ev] }));
    };

    if (decision === 'REJECT') {
      setTickets((prev) =>
        prev.map((t) =>
          t.id === ticketId ? { ...t, status: 'REJECTED', activeFingerprint: null, version: t.version + 1 } : t,
        ),
      );
      addEvent('state_change', 'HitlActionService', {
        from: 'PENDING_APPROVAL',
        to: 'REJECTED',
        reason: '人工驳回高危操作，双表 CAS 关单并释放 active_fingerprint',
      });
      addEvent('done', 'System', { ticketId, done: true });
      showToast('已驳回高危动作，工单进入 REJECTED 终态并释放指纹');
      return;
    }

    setTickets((prev) =>
      prev.map((t) => (t.id === ticketId ? { ...t, status: 'VERIFYING', version: t.version + 1 } : t)),
    );
    addEvent('state_change', 'HitlActionService', {
      from: 'PENDING_APPROVAL',
      to: 'EXECUTING -> VERIFYING',
      reason: '双表短事务 CAS 成功；服务端按固化参数执行 KILL QUERY 40812（过白名单校验）',
    });

    const tid = window.setTimeout(() => {
      addEvent('verify_result', 'VerifierAgent', {
        hikariActiveConnections: 0,
        activeSlowSqlCount: 0,
        verdict: 'PASSED',
        detail: '稳态复查通过，靶场 DB 连接池已恢复正常',
      });
      addEvent('done', 'System', { ticketId, done: true, activeFingerprintReleased: true });
      setTickets((prev) =>
        prev.map((t) =>
          t.id === ticketId ? { ...t, status: 'RESOLVED', activeFingerprint: null, version: t.version + 1 } : t,
        ),
      );
      setSimStatus((prev) => ({
        ...prev,
        simulator: { ...prev.simulator, dbFaultActive: false },
        dbPool: { ...prev.dbPool, activeConnections: 0, idleConnections: 2, threadsAwaitingConnection: 0 },
        activeSlowSqlCount: 0,
      }));
      showToast('零信任修复已执行并通过 VerifierAgent 复查，工单 RESOLVED 闭环！');
    }, 900);
    timersRef.current.push(tid);
  };

  const handleRunBloomScan = async () => {
    setScanning(true);
    try {
      if (mode === 'live') {
        const before = await liveApi.getCacheStats();
        await Promise.all(
          Array.from({ length: 20 }, (_, i) =>
            liveApi.probeFakeTicketNo(`OPS-FAKE-${Date.now()}-${i}`),
          ),
        );
        const after = await liveApi.getCacheStats();
        setCacheStats(after);
        const blockedDelta = after.bloomBlockedCount - before.bloomBlockedCount;
        const dbDelta = after.dbFallbackCount - before.dbFallbackCount;
        setLastScanSummary(`20 次随机假单号扫描完成：Redisson 布隆直接拦截 ${blockedDelta} 次，DB 回源 ${dbDelta} 次`);
        return;
      }

      setCacheStats((prev) => ({
        ...prev,
        bloomBlockedCount: prev.bloomBlockedCount + 20,
      }));
      setLastScanSummary('20 次随机假单号扫描完成：Redisson 布隆直接拦截 20 次，DB 回源 0 次（100% 防穿透）');
    } finally {
      setScanning(false);
    }
  };

  const selectedTicket = tickets.find((t) => t.id === selectedTicketId) ?? null;
  const selectedEvents = selectedTicketId ? eventsByTicket[selectedTicketId] ?? [] : [];
  const selectedHitl = selectedTicketId ? hitlActions[selectedTicketId] ?? null : null;

  return (
    <div className="app-shell">
      <nav className="nav-rail" aria-label="主功能导航">
        <div className="brand-mark" title="OpsPilot AIOps">
          <Shield size={20} />
        </div>

        <button
          type="button"
          className={`rail-btn ${activeView === 'command' ? 'active' : ''}`}
          onClick={() => setActiveView('command')}
          title="智能排障驾驶舱"
          aria-label="智能排障驾驶舱"
        >
          <Terminal size={19} />
        </button>

        <button
          type="button"
          className={`rail-btn ${activeView === 'chaos' ? 'active' : ''}`}
          onClick={() => setActiveView('chaos')}
          title="三面隔离故障靶场"
          aria-label="三面隔离故障靶场"
        >
          <Flame size={19} />
        </button>

        <button
          type="button"
          className={`rail-btn ${activeView === 'resilience' ? 'active' : ''}`}
          onClick={() => setActiveView('resilience')}
          title="缓存与高可用治理"
          aria-label="缓存与高可用治理"
        >
          <Radar size={19} />
        </button>
      </nav>

      <TopBar
        activeView={activeView}
        mode={mode}
        backendOnline={backendOnline}
        onChangeMode={handleChangeMode}
        onRefresh={() => {
          if (mode === 'live') {
            refreshLiveData().then(() => showToast('实时数据已刷新')).catch(() => {});
          } else {
            showToast('当前为互动演示模式，点击左侧任意按钮可直接演练');
          }
        }}
      />

      <main className="workspace">
        <TelemetryStrip tickets={tickets} simStatus={simStatus} cacheStats={cacheStats} />

        {activeView === 'command' && (
          <div className="command-grid">
            <TicketQueuePanel
              tickets={tickets}
              selectedTicketId={selectedTicketId}
              simStatus={simStatus}
              busyAction={busyAction}
              onSelectTicket={setSelectedTicketId}
              onTriggerFault={handleTriggerFault}
              onRecoverAll={() => handleRecoverFault('ALL')}
              onDispatchAlert={handleDispatchAlert}
            />

            <AgentTimelineStage
              ticket={selectedTicket}
              events={selectedEvents}
              hitlAction={selectedHitl}
              replaying={replaying}
              onSimulateDisconnectReplay={handleSimulateDisconnectReplay}
              onHitlDecision={handleHitlDecision}
            />
          </div>
        )}

        {activeView === 'chaos' && (
          <ChaosLabView
            simStatus={simStatus}
            busyAction={busyAction}
            onTriggerFault={handleTriggerFault}
            onRecoverFault={handleRecoverFault}
          />
        )}

        {activeView === 'resilience' && (
          <ResilienceView
            cacheStats={cacheStats}
            scanning={scanning}
            lastScanSummary={lastScanSummary}
            onRunBloomScan={handleRunBloomScan}
          />
        )}
      </main>

      {toast && (
        <div className="toast-banner" role="status" aria-live="polite">
          <span className="dot dot-cyan" />
          <span>{toast}</span>
        </div>
      )}
    </div>
  );
}
