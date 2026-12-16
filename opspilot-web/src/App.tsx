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
  GovernanceStatus,
  OpsTicket,
  OpsTicketAction,
  OpsTicketEvent,
  SimFaultDomain,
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
  const [governanceStatus, setGovernanceStatus] = useState<GovernanceStatus>(initialDemo.governanceStatus);
  const [tickets, setTickets] = useState<OpsTicket[]>(initialDemo.tickets);
  const [eventsByTicket, setEventsByTicket] = useState<Record<number, OpsTicketEvent[]>>(
    initialDemo.eventsByTicket,
  );
  const [actionsByTicket, setActionsByTicket] = useState<Record<number, OpsTicketAction[]>>(
    initialDemo.actionsByTicket,
  );
  const [selectedTicketId, setSelectedTicketId] = useState<number | null>(initialDemo.tickets[0]?.id ?? null);

  const [busyAction, setBusyAction] = useState<string | null>(null);
  const [hitlBusy, setHitlBusy] = useState(false);
  const [govBusy, setGovBusy] = useState(false);
  const [replaying, setReplaying] = useState(false);
  const [scanning, setScanning] = useState(false);
  const [lastScanSummary, setLastScanSummary] = useState<string | null>(null);
  const [toast, setToast] = useState<string | null>(null);

  const eventSeqRef = useRef(3000);
  const ticketIdSeqRef = useRef(104);
  const timersRef = useRef<number[]>([]);

  const showToast = useCallback((msg: string) => {
    setToast(msg);
    const id = window.setTimeout(() => setToast(null), 3600);
    timersRef.current.push(id);
  }, []);

  const refreshLiveActions = useCallback(async (ticketId: number) => {
    try {
      const actions = await liveApi.listTicketActions(ticketId);
      setActionsByTicket((prev) => ({ ...prev, [ticketId]: actions }));
    } catch {
      // ignore if ticket not ready yet
    }
  }, []);

  const refreshLiveData = useCallback(async () => {
    const [sim, list, stats, gov] = await Promise.all([
      liveApi.getSimulatorStatus(),
      liveApi.listTickets(),
      liveApi.getCacheStats(),
      liveApi.getGovernanceStatus(),
    ]);
    setSimStatus(sim);
    setTickets(list);
    setCacheStats(stats);
    setGovernanceStatus(gov);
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

  // Live 模式下自动接入真实 EventSource SSE 与 HITL 审批单查询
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

    refreshLiveActions(selectedTicketId);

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
      if (
        evt.type === 'hitl_card' ||
        evt.type === 'verify_result' ||
        evt.type === 'state_change' ||
        evt.type === 'done'
      ) {
        refreshLiveData().catch(() => {});
        refreshLiveActions(selectedTicketId);
      }
    };

    eventTypes.forEach((t) => es.addEventListener(t, listener));
    return () => {
      cancelled = true;
      es.close();
    };
  }, [mode, selectedTicketId, refreshLiveData, refreshLiveActions]);

  // Live 模式下在治理视图每 6 秒轻量轮询治理遥测
  useEffect(() => {
    if (mode !== 'live' || activeView !== 'resilience') return;
    const id = window.setInterval(() => {
      Promise.all([liveApi.getGovernanceStatus(), liveApi.getCacheStats()])
        .then(([gov, stats]) => {
          setGovernanceStatus(gov);
          setCacheStats(stats);
        })
        .catch(() => {});
    }, 6000);
    return () => window.clearInterval(id);
  }, [mode, activeView]);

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

  const handleTriggerFault = async (domain: SimFaultDomain) => {
    setBusyAction(domain);
    try {
      if (mode === 'live') {
        await liveApi.triggerFault(domain);
        await refreshLiveData();
        showToast(`已通过真实靶场点燃 ${domain} 故障`);
        return;
      }

      setSimStatus((prev) => {
        if (domain === 'DB') {
          return {
            ...prev,
            simulator: { ...prev.simulator, dbFaultActive: true },
            dbPool: {
              ...prev.dbPool,
              activeConnections: 5,
              idleConnections: 0,
              threadsAwaitingConnection: 16,
            },
            activeSlowSqlCount: 5,
          };
        }
        if (domain === 'APP') {
          return {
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
          };
        }
        if (domain === 'REDIS') {
          return {
            ...prev,
            simulator: { ...prev.simulator, redisFaultActive: true },
            redisBigKeyCount: 3,
          };
        }
        const nextLag = (prev.mqLag?.consumerLag ?? prev.simulator.mqConsumerLag ?? 0) + 5000;
        const nextProduced = (prev.mqLag?.producedCount ?? 5000) + 5000;
        return {
          ...prev,
          simulator: {
            ...prev.simulator,
            mqConsumerPaused: true,
            mqConsumerLag: nextLag,
            mqDlqCount: 5,
          },
          mqLag: {
            topic: 'SIM_ORDER_EVENT_TOPIC',
            consumerGroup: 'SIM_ORDER_CONSUMER_GROUP',
            paused: true,
            consumerLag: nextLag,
            producedCount: nextProduced,
            consumedCount: prev.mqLag?.consumedCount ?? 5000,
            dlqCount: 5,
          },
        };
      });

      const toastMap: Record<SimFaultDomain, string> = {
        DB: 'DB 靶场池 5/5 已打满（控制面主库 RT 仍 < 20ms）',
        APP: 'APP NPE 开关已开启，sim-biz- 线程池队列 20/20 满载',
        REDIS: 'REDIS 靶场已写入 3 个 512KB sim:biz:bigkey:* 大 Key（30min TTL 隔离）',
        MQ: 'MQ 靶场已暂停 SIM_ORDER_CONSUMER_GROUP，模拟 5000 条消息积压与 5 条死信',
      };
      showToast(toastMap[domain]);
    } catch (err) {
      showToast(`点燃 ${domain} 故障失败：${err instanceof Error ? err.message : String(err)}`);
    } finally {
      setBusyAction(null);
    }
  };

  const handleRecoverFault = async (domain: SimFaultDomain | 'ALL') => {
    setBusyAction('RECOVER');
    try {
      if (mode === 'live') {
        await liveApi.recoverFault(domain);
        await refreshLiveData();
        showToast(`已一键恢复 ${domain} 靶场故障`);
        return;
      }

      setSimStatus((prev) => {
        const recoverAll = domain === 'ALL';
        const recoverDb = recoverAll || domain === 'DB';
        const recoverApp = recoverAll || domain === 'APP';
        const recoverRedis = recoverAll || domain === 'REDIS';
        const recoverMq = recoverAll || domain === 'MQ';
        const produced = prev.mqLag?.producedCount ?? 5000;
        return {
          ...prev,
          simulator: {
            ...prev.simulator,
            dbFaultActive: recoverDb ? false : prev.simulator.dbFaultActive,
            appNpeEnabled: recoverApp ? false : prev.simulator.appNpeEnabled,
            appPoolSaturated: recoverApp ? false : prev.simulator.appPoolSaturated,
            redisFaultActive: recoverRedis ? false : prev.simulator.redisFaultActive,
            mqConsumerPaused: recoverMq ? false : prev.simulator.mqConsumerPaused,
            mqConsumerLag: recoverMq ? 0 : prev.simulator.mqConsumerLag,
            mqDlqCount: recoverMq ? 0 : prev.simulator.mqDlqCount,
          },
          dbPool: recoverDb
            ? { ...prev.dbPool, activeConnections: 0, idleConnections: 2, threadsAwaitingConnection: 0 }
            : prev.dbPool,
          appThreadPool: recoverApp
            ? { ...prev.appThreadPool, activeCount: 0, queueSize: 0 }
            : prev.appThreadPool,
          activeSlowSqlCount: recoverDb ? 0 : prev.activeSlowSqlCount,
          redisBigKeyCount: recoverRedis ? 0 : prev.redisBigKeyCount,
          mqLag: recoverMq
            ? {
                topic: 'SIM_ORDER_EVENT_TOPIC',
                consumerGroup: 'SIM_ORDER_CONSUMER_GROUP',
                paused: false,
                consumerLag: 0,
                producedCount: produced,
                consumedCount: produced,
                dlqCount: 0,
              }
            : prev.mqLag,
        };
      });
      showToast(`已一键复原 ${domain} 靶场状态`);
    } catch (err) {
      showToast(`恢复 ${domain} 失败：${err instanceof Error ? err.message : String(err)}`);
    } finally {
      setBusyAction(null);
    }
  };

  const handleDispatchAlert = async (domain: FaultDomain, stormBurst = false) => {
    setBusyAction('ALERT');
    try {
      const rand = Math.random().toString(16).slice(2, 8).toUpperCase();
      const alertMeta: Record<FaultDomain, { service: string; alertName: string; summary: string }> = {
        DB: {
          service: 'order-service',
          alertName: 'HikariPoolExhausted',
          summary: 'order-service 数据库连接池持续 100% 占满且存在慢 SQL',
        },
        APP: {
          service: 'order-service',
          alertName: 'OrderEndpoint500Spike',
          summary: '订单接口 /api/simulator/order 抛出 NPE 且线程池队列拒绝任务',
        },
        REDIS: {
          service: 'trade-cache-gateway',
          alertName: 'RedisBigKeyLatencySpike',
          summary: 'Redis sim:biz:bigkey:* 出现 512KB 大 Key 引发慢查询抖动',
        },
        MQ: {
          service: 'order-event-consumer',
          alertName: 'RocketMqConsumerLagSpike',
          summary: 'RocketMQ SIM_ORDER_CONSUMER_GROUP 消费积压 5000 条并产生死信',
        },
        UNKNOWN: {
          service: 'order-platform',
          alertName: 'CompoundMultiDomainIncident',
          summary: 'Redis 大Key 慢查询伴随 HikariPoolExhausted 与 RocketMQ 消费积压复合故障',
        },
      };

      const meta = alertMeta[domain];

      if (mode === 'live') {
        const res = await liveApi.ingestAlert({
          serviceName: meta.service,
          alertFingerprint: stormBurst ? 'live-storm-db-pool' : `live-${domain.toLowerCase()}-${rand}`,
          faultDomain: domain,
          severity: 'P0',
          payload: {
            alertName: meta.alertName,
            summary: meta.summary,
          },
        });
        await refreshLiveData();
        setSelectedTicketId(res.ticketId);
        showToast(`工单 ${res.ticketNo} 已接入（收敛=${res.deduplicated ? '是' : '否'}，计数=${res.alertCount}）`);
        return;
      }

      // Demo 模式：根据所选域（含 REDIS/MQ/复合）真实逐步演播 SSE 瀑布流！
      const newId = ticketIdSeqRef.current++;
      const ticketNo = `OPS-20261216-${rand}`;
      const traceId = Math.random().toString(16).slice(2, 18);
      const alertCount = stormBurst ? 100 : 1;
      const isDegraded = governanceStatus.circuitBreaker.state === 'OPEN';

      const newTicket: OpsTicket = {
        id: newId,
        ticketNo,
        serviceName: meta.service,
        alertFingerprint: `fp:${domain.toLowerCase()}-${rand}`,
        activeFingerprint: `fp:${domain.toLowerCase()}-${rand}`,
        faultDomain: domain,
        severity: 'P0',
        status: 'PENDING',
        diagnosisMode: isDegraded ? 'RULE_DEGRADED' : 'AI',
        alertCount,
        lastFiredAt: new Date().toISOString(),
        alertPayload: JSON.stringify({
          alertName: meta.alertName,
          summary: stormBurst ? '100 并发告警风暴经 Redis Lua 收敛为 1 单' : meta.summary,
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

      schedule(500, () => {
        setTickets((prev) =>
          prev.map((t) => (t.id === newId ? { ...t, status: 'INVESTIGATING', version: 1 } : t)),
        );
        pushEv('state_change', 'TicketInvestigateConsumer', {
          from: 'PENDING',
          to: 'INVESTIGATING',
          reason: `ops_mq_idempotent 抢占 180s 崩溃租约 (traceId=${traceId})`,
        });
      });

      if (isDegraded) {
        schedule(1150, () => {
          const summary =
            '【熔断降级模式 · DEGRADED_DONE】LlmCircuitBreaker 当前处于 OPEN 状态，已零延迟短路 LLM 调用并切入 DeterministicRuleFallbackEngine。\n' +
            `【确定性直采证据】[EV-1] 已自动完成 ${domain} 域只读探针采集并命中规则应急处置建议，工单无雪崩安全闭环。`;
          pushEv('rca_report', 'DeterministicRuleFallbackEngine', { summary, mode: 'RULE_DEGRADED' });
          pushEv('done', 'System', { ticketId: newId, done: true, diagnosisMode: 'RULE_DEGRADED' });
          setTickets((prev) =>
            prev.map((t) =>
              t.id === newId
                ? { ...t, status: 'DEGRADED_DONE', activeFingerprint: null, rcaSummary: summary, version: 2 }
                : t,
            ),
          );
        });
        showToast(`熔断器处于 OPEN 态：工单 ${ticketNo} 自动走确定性规则降级 DEGRADED_DONE`);
        return;
      }

      const agentLabel =
        domain === 'REDIS'
          ? 'REDIS-Investigator'
          : domain === 'MQ'
            ? 'MQ-Investigator'
            : domain === 'APP'
              ? 'APP-Investigator'
              : domain === 'UNKNOWN'
                ? 'MultiDomain-DAG'
                : 'DB-Investigator';

      const tool1 =
        domain === 'REDIS'
          ? 'scanBigKeys'
          : domain === 'MQ'
            ? 'getMqConsumerLag'
            : domain === 'APP'
              ? 'tailAppErrorLogs'
              : 'getHikariPoolMetrics';

      const tool2 =
        domain === 'REDIS'
          ? 'queryRedisSlowLog'
          : domain === 'MQ'
            ? 'inspectMqDeadLetters'
            : domain === 'APP'
              ? 'getJvmThreadPoolMetrics'
              : 'queryActiveSlowSql';

      schedule(1000, () => {
        pushEv('rag_hit', 'HybridRagRetriever', {
          query: meta.summary,
          topHitTitle: `SOP-${domain}-标准应急处置手册 (PG16 pgvector HNSW + Jieba GIN RRF)`,
          rrfScore: 0.0324,
          latencyMs: 8.3,
        });
        pushEv('tool_call', agentLabel, { step: 1, toolName: tool1, arguments: '{}' });
      });

      schedule(1650, () => {
        const ev1Data =
          domain === 'REDIS'
            ? [{ key: 'sim:biz:bigkey:1', sizeBytes: 524288, ttlSec: 1780 }]
            : domain === 'MQ'
              ? { topic: 'SIM_ORDER_EVENT_TOPIC', group: 'SIM_ORDER_CONSUMER_GROUP', paused: true, consumerLag: 5000 }
              : domain === 'APP'
                ? [{ exceptionType: 'NullPointerException', endpoint: '/api/simulator/order' }]
                : { poolName: 'opspilot-sim-target-pool', activeConnections: 5, maxPoolSize: 5 };

        pushEv('tool_result', agentLabel, { step: 1, evidenceId: 'EV-1', toolName: tool1, result: ev1Data });
        pushEv('tool_call', agentLabel, { step: 1, toolName: tool2, arguments: '{}' });
      });

      schedule(2350, () => {
        const ev2Data =
          domain === 'REDIS'
            ? [{ id: 1, command: 'GET sim:biz:bigkey:1', durationMicros: 28400 }]
            : domain === 'MQ'
              ? [{ msgId: 'DLQ-9901', reconsumeTimes: 16, reason: 'downstream timeout' }]
              : domain === 'APP'
                ? { poolName: 'sim-biz-', activeCount: 4, queueSize: 20, rejectedCount: 9 }
                : [{ processId: 40991, db: 'opspilot_sim', durationSec: 22, sqlText: 'SELECT SLEEP(30) /* opspilot-sim-slow-sql */' }];

        pushEv('tool_result', agentLabel, { step: 1, evidenceId: 'EV-2', toolName: tool2, result: ev2Data });

        const summary =
          `【故障现象】${meta.summary}\n` +
          `【核心根因】依据 [EV-1] (${tool1}) 与 [EV-2] (${tool2}) 确定性探针证据，已通过洋葱证据防线校验且无伪造引用。\n` +
          '【闭环结果】已输出根因分析与处置建议，工单落终态 RESOLVED 并释放 active_fingerprint。';

        const snapshot = JSON.stringify([
          { evidenceId: 'EV-1', toolName: tool1, argumentsJson: '{}', result: {}, collectedAt: new Date().toISOString() },
          { evidenceId: 'EV-2', toolName: tool2, argumentsJson: '{}', result: ev2Data, collectedAt: new Date().toISOString() },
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
    } catch (err) {
      showToast(`告警接入失败：${err instanceof Error ? err.message : String(err)}`);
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

  const handleHitlDecision = async (
    ticketId: number,
    actionId: string,
    decision: 'APPROVE' | 'REJECT',
    reason: string,
    operator: string,
  ) => {
    setHitlBusy(true);
    try {
      if (mode === 'live') {
        const res = await liveApi.submitHitlDecision(ticketId, actionId, decision, reason, operator);
        await Promise.all([refreshLiveData(), refreshLiveActions(ticketId)]);
        const history = await liveApi.getTicketEvents(ticketId, 0);
        setEventsByTicket((prev) => ({ ...prev, [ticketId]: history }));
        showToast(
          decision === 'APPROVE'
            ? `零信任审批成功：工具 ${res.toolName} 已执行，工单状态 ➔ ${res.ticketStatus}`
            : `已驳回审批单 ${actionId}，工单状态 ➔ ${res.ticketStatus}`,
        );
        return;
      }

      const opName = operator.trim() || 'oncall-sre';
      const note = reason.trim() || (decision === 'APPROVE' ? '确认证据充分，批准修复' : '风险评估未通过，驳回操作');

      setActionsByTicket((prev) => ({
        ...prev,
        [ticketId]: (prev[ticketId] ?? []).map((a) =>
          a.id === actionId
            ? {
                ...a,
                approvalStatus: decision === 'APPROVE' ? 'EXECUTED' : 'REJECTED',
                approver: opName,
                rejectReason: decision === 'REJECT' ? note : null,
                executeResult:
                  decision === 'APPROVE'
                    ? JSON.stringify({ ok: true, tool: a.toolName, message: '服务端按固化参数过白名单执行成功' })
                    : null,
              }
            : a,
        ),
      }));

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
          operator: opName,
          reason: `人工驳回 (${note})，双表 CAS 关单并释放 active_fingerprint`,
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
        operator: opName,
        reason: `双表短事务 CAS 成功（${note}）；服务端按固化参数过纵深白名单执行`,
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
      }, 850);
      timersRef.current.push(tid);
    } catch (err) {
      showToast(`HITL 审批请求失败：${err instanceof Error ? err.message : String(err)}`);
    } finally {
      setHitlBusy(false);
    }
  };

  const handleRefreshGovernance = async () => {
    setGovBusy(true);
    try {
      if (mode === 'live') {
        const [gov, stats] = await Promise.all([liveApi.getGovernanceStatus(), liveApi.getCacheStats()]);
        setGovernanceStatus(gov);
        setCacheStats(stats);
        showToast('已拉取最新 /api/governance/status 实时治理遥测');
      } else {
        setGovernanceStatus((prev) => ({
          ...prev,
          rateLimiter: {
            ...prev.rateLimiter,
            p0Granted: prev.rateLimiter.p0Granted + 2,
            agedPromotedCount: prev.rateLimiter.agedPromotedCount + 1,
          },
        }));
        showToast('已刷新互动演示治理指标');
      }
    } catch (err) {
      showToast(`刷新治理遥测失败：${err instanceof Error ? err.message : String(err)}`);
    } finally {
      setGovBusy(false);
    }
  };

  const handleResetCircuit = async () => {
    setGovBusy(true);
    try {
      if (mode === 'live') {
        const nextCb = await liveApi.resetCircuitBreaker();
        setGovernanceStatus((prev) => ({ ...prev, circuitBreaker: nextCb }));
        showToast('已调用 POST /api/governance/circuit/reset，熔断器恢复 CLOSED');
      } else {
        setGovernanceStatus((prev) => ({
          ...prev,
          circuitBreaker: {
            ...prev.circuitBreaker,
            state: 'CLOSED',
            consecutiveFailures: 0,
            windowFailureRate: 0,
            lastTripReason: '',
          },
        }));
        showToast('熔断器已手动复位至 CLOSED，恢复正常 AI 排障');
      }
    } catch (err) {
      showToast(`重置熔断器失败：${err instanceof Error ? err.message : String(err)}`);
    } finally {
      setGovBusy(false);
    }
  };

  const handleSimulateCircuitTrip = () => {
    setGovernanceStatus((prev) => ({
      ...prev,
      circuitBreaker: {
        ...prev.circuitBreaker,
        state: 'OPEN',
        windowSamples: Math.max(4, prev.circuitBreaker.windowSamples + 3),
        windowFailureRate: 0.625,
        consecutiveFailures: 3,
        totalTrips: prev.circuitBreaker.totalTrips + 1,
        lastTripReason: '连续失败/TTFT超时达阈值(3次): TTFT 首包/响应超时: 6180ms > 5000ms',
      },
    }));
    showToast('已模拟连续 3 次 TTFT 超时：熔断器跳闸 OPEN！此时发起排障将自动降级 DEGRADED_DONE');
  };

  const handleRunBloomScan = async () => {
    setScanning(true);
    try {
      if (mode === 'live') {
        const before = await liveApi.getCacheStats();
        await Promise.all(
          Array.from({ length: 20 }, (_, i) => liveApi.probeFakeTicketNo(`OPS-FAKE-${Date.now()}-${i}`)),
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
  const selectedActions = selectedTicketId ? actionsByTicket[selectedTicketId] ?? [] : [];

  return (
    <div className="app-shell">
      <nav className="nav-rail" aria-label="主功能导航">
        <div className="brand-mark" title="OpsPilot AIOps">
          <Shield size={20} aria-hidden="true" />
        </div>

        <button
          type="button"
          className={`rail-btn ${activeView === 'command' ? 'active' : ''}`}
          aria-current={activeView === 'command' ? 'page' : undefined}
          onClick={() => setActiveView('command')}
          title="智能排障驾驶舱"
          aria-label="智能排障驾驶舱"
        >
          <Terminal size={19} aria-hidden="true" />
        </button>

        <button
          type="button"
          className={`rail-btn ${activeView === 'chaos' ? 'active' : ''}`}
          aria-current={activeView === 'chaos' ? 'page' : undefined}
          onClick={() => setActiveView('chaos')}
          title="四域隔离故障靶场"
          aria-label="四域隔离故障靶场"
        >
          <Flame size={19} aria-hidden="true" />
        </button>

        <button
          type="button"
          className={`rail-btn ${activeView === 'resilience' ? 'active' : ''}`}
          aria-current={activeView === 'resilience' ? 'page' : undefined}
          onClick={() => setActiveView('resilience')}
          title="高可用治理与缓存防穿透"
          aria-label="高可用治理与缓存防穿透"
        >
          <Radar size={19} aria-hidden="true" />
        </button>
      </nav>

      <TopBar
        activeView={activeView}
        mode={mode}
        backendOnline={backendOnline}
        onChangeMode={handleChangeMode}
        onRefresh={() => {
          if (mode === 'live') {
            refreshLiveData()
              .then(() => {
                if (selectedTicketId) refreshLiveActions(selectedTicketId);
                showToast('实时数据与治理遥测已刷新');
              })
              .catch(() => {});
          } else {
            showToast('当前为互动演示模式，点击左侧任意按钮可直接演练');
          }
        }}
      />

      <main className="workspace">
        <TelemetryStrip
          tickets={tickets}
          simStatus={simStatus}
          cacheStats={cacheStats}
          governanceStatus={governanceStatus}
        />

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
              actions={selectedActions}
              replaying={replaying}
              hitlBusy={hitlBusy}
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
            governanceStatus={governanceStatus}
            mode={mode}
            scanning={scanning}
            govBusy={govBusy}
            lastScanSummary={lastScanSummary}
            onRunBloomScan={handleRunBloomScan}
            onRefreshGovernance={handleRefreshGovernance}
            onResetCircuit={handleResetCircuit}
            onSimulateCircuitTrip={handleSimulateCircuitTrip}
          />
        )}
      </main>

      {toast && (
        <div className="toast-banner" role="status" aria-live="polite">
          <span className="dot dot-cyan" aria-hidden="true" />
          <span>{toast}</span>
        </div>
      )}
    </div>
  );
}
