import {
  ArrowRight,
  Database,
  Flame,
  Layers,
  Link2,
  Radar,
  RotateCcw,
  Shield,
  Sparkles,
  Terminal,
  Zap,
} from 'lucide-react';
import { useCallback, useEffect, useRef, useState } from 'react';
import { checkBackendHealth, liveApi } from './api/opspilotApi';
import { AgentTimelineStage } from './components/AgentTimelineStage';
import { ChaosLabView } from './components/ChaosLabView';
import { ProjectAccessView } from './components/ProjectAccessView';
import { ResilienceView } from './components/ResilienceView';
import { TicketQueuePanel } from './components/TicketQueuePanel';
import { TopBar } from './components/TopBar';
import { createInitialDemoSnapshot } from './demo/demoEngine';
import type {
  CacheStats,
  DiscoverDraftResponse,
  FaultDomain,
  GovernanceStatus,
  OpsTicket,
  OpsTicketAction,
  OpsTicketEvent,
  ProjectDeepStatus,
  ProjectDiagnoseResult,
  ProjectProfile,
  ProjectStatusSnapshot,
  ProjectUpsertRequest,
  RcaVerdict,
  SimFaultDomain,
  SimulatorStatus,
  SourceSnippetEvidence,
} from './types/opspilot';

type NavView = 'command' | 'chaos' | 'resilience' | 'projects';

const DEMO_PROJECTS: ProjectProfile[] = [
  {
    id: 1,
    projectKey: 'ragent-local',
    displayName: 'Ragent AI（预置本地档案）',
    projectType: 'JAVA_SPRING',
    sourceMode: 'LOCAL_PATH',
    repoRoot: 'C:\\workspace\\ragent-main',
    gitRepoUrl: null,
    gitBranch: 'main',
    basePackage: 'com.nageoffer.ai.ragent',
    topology: [
      {
        id: 'ragent-backend',
        name: 'Ragent 主服务 (:9090)',
        domain: 'APP',
        protocol: 'HTTP',
        endpoint: 'http://127.0.0.1:9090/api/ragent/',
        containerName: null,
        accept4xxAsAlive: true,
        dependsOn: ['ragent-postgres', 'ragent-redis', 'lightrag'],
        dockerHint: '启动 Spring Boot :9090',
      },
      {
        id: 'ragent-postgres',
        name: 'PostgreSQL 向量库 (:5432)',
        domain: 'DB',
        protocol: 'TCP',
        endpoint: '127.0.0.1:5432',
        containerName: 'ragent-postgres',
        accept4xxAsAlive: true,
        dependsOn: [],
        dockerHint: 'docker start ragent-postgres',
      },
      {
        id: 'ragent-redis',
        name: 'Redis 缓存 (:6379)',
        domain: 'REDIS',
        protocol: 'TCP',
        endpoint: '127.0.0.1:6379',
        containerName: 'ragent-redis',
        accept4xxAsAlive: true,
        dependsOn: [],
        dockerHint: 'docker start ragent-redis',
      },
      {
        id: 'lightrag',
        name: 'LightRAG 知识图谱 (:9621)',
        domain: 'APP',
        protocol: 'HTTP',
        endpoint: 'http://127.0.0.1:9621/health',
        containerName: 'lightrag',
        accept4xxAsAlive: false,
        dependsOn: ['neo4j'],
        dockerHint: 'docker start lightrag',
      },
      {
        id: 'neo4j',
        name: 'Neo4j 图数据库 (:7474)',
        domain: 'DB',
        protocol: 'HTTP',
        endpoint: 'http://127.0.0.1:7474',
        containerName: 'neo4j',
        accept4xxAsAlive: true,
        dependsOn: [],
        dockerHint: 'docker start neo4j',
      },
    ],
    logSources: [
      { id: 'log-1', name: 'backend.log', type: 'LOCAL_FILE', pathOrTarget: 'backend.log', authHeaderEnv: null },
    ],
    probeConfig: null,
    patrolEnabled: false,
    patrolIntervalSec: 60,
    remediationWebhooks: [],
    enabled: true,
    createTime: null,
    updateTime: null,
  },
];

const DEMO_PROJECT_STATUS: ProjectStatusSnapshot = {
  projectId: 1,
  projectKey: 'ragent-local',
  displayName: 'Ragent AI（预置本地档案）',
  projectType: 'JAVA_SPRING',
  sourceMode: 'LOCAL_PATH',
  overallStatus: 'DEGRADED',
  upCount: 1,
  totalCount: 5,
  checkedAt: new Date().toISOString(),
  components: [
    {
      id: 'ragent-backend',
      name: 'Ragent 主服务 (:9090)',
      domain: 'APP',
      protocol: 'HTTP',
      endpoint: 'http://127.0.0.1:9090/api/ragent/',
      containerName: null,
      up: false,
      latencyMs: 3,
      detail: '连接失败（服务未启动或端口未监听）',
      dependsOn: ['ragent-postgres', 'ragent-redis', 'lightrag'],
      role: 'CASCADING_IMPACT',
      blockedBy: ['PostgreSQL 向量库 (:5432)', 'Neo4j 图数据库 (:7474)'],
      dockerHint: '启动 Spring Boot :9090',
    },
    {
      id: 'ragent-postgres',
      name: 'PostgreSQL 向量库 (:5432)',
      domain: 'DB',
      protocol: 'TCP',
      endpoint: '127.0.0.1:5432',
      containerName: 'ragent-postgres',
      up: false,
      latencyMs: 2,
      detail: '端口未监听（容器或服务未启动）',
      dependsOn: [],
      role: 'ROOT_CAUSE_CANDIDATE',
      blockedBy: [],
      dockerHint: 'docker start ragent-postgres',
    },
    {
      id: 'ragent-redis',
      name: 'Redis 缓存 (:6379)',
      domain: 'REDIS',
      protocol: 'TCP',
      endpoint: '127.0.0.1:6379',
      containerName: 'ragent-redis',
      up: true,
      latencyMs: 1,
      detail: '端口连通正常（1ms）',
      dependsOn: [],
      role: 'HEALTHY',
      blockedBy: [],
      dockerHint: 'docker start ragent-redis',
    },
    {
      id: 'lightrag',
      name: 'LightRAG 知识图谱 (:9621)',
      domain: 'APP',
      protocol: 'HTTP',
      endpoint: 'http://127.0.0.1:9621/health',
      containerName: 'lightrag',
      up: false,
      latencyMs: 2,
      detail: '连接失败（服务未启动或端口未监听）',
      dependsOn: ['neo4j'],
      role: 'CASCADING_IMPACT',
      blockedBy: ['Neo4j 图数据库 (:7474)'],
      dockerHint: 'docker start lightrag',
    },
    {
      id: 'neo4j',
      name: 'Neo4j 图数据库 (:7474)',
      domain: 'DB',
      protocol: 'HTTP',
      endpoint: 'http://127.0.0.1:7474',
      containerName: 'neo4j',
      up: false,
      latencyMs: 2,
      detail: '连接失败（服务未启动或端口未监听）',
      dependsOn: [],
      role: 'ROOT_CAUSE_CANDIDATE',
      blockedBy: [],
      dockerHint: 'docker start neo4j',
    },
  ],
  rootCauseCandidates: [
    {
      id: 'ragent-postgres',
      name: 'PostgreSQL 向量库 (:5432)',
      domain: 'DB',
      protocol: 'TCP',
      endpoint: '127.0.0.1:5432',
      containerName: 'ragent-postgres',
      up: false,
      latencyMs: 2,
      detail: '端口未监听',
      dependsOn: [],
      role: 'ROOT_CAUSE_CANDIDATE',
      blockedBy: [],
      dockerHint: 'docker start ragent-postgres',
    },
    {
      id: 'neo4j',
      name: 'Neo4j 图数据库 (:7474)',
      domain: 'DB',
      protocol: 'HTTP',
      endpoint: 'http://127.0.0.1:7474',
      containerName: 'neo4j',
      up: false,
      latencyMs: 2,
      detail: '连接失败',
      dependsOn: [],
      role: 'ROOT_CAUSE_CANDIDATE',
      blockedBy: [],
      dockerHint: 'docker start neo4j',
    },
  ],
  cascadingNodes: [
    {
      id: 'ragent-backend',
      name: 'Ragent 主服务 (:9090)',
      domain: 'APP',
      protocol: 'HTTP',
      endpoint: 'http://127.0.0.1:9090/api/ragent/',
      containerName: null,
      up: false,
      latencyMs: 3,
      detail: '连接失败',
      dependsOn: ['ragent-postgres', 'ragent-redis', 'lightrag'],
      role: 'CASCADING_IMPACT',
      blockedBy: ['PostgreSQL 向量库 (:5432)', 'Neo4j 图数据库 (:7474)'],
      dockerHint: '启动 Spring Boot :9090',
    },
    {
      id: 'lightrag',
      name: 'LightRAG 知识图谱 (:9621)',
      domain: 'APP',
      protocol: 'HTTP',
      endpoint: 'http://127.0.0.1:9621/health',
      containerName: 'lightrag',
      up: false,
      latencyMs: 2,
      detail: '连接失败',
      dependsOn: ['neo4j'],
      role: 'CASCADING_IMPACT',
      blockedBy: ['Neo4j 图数据库 (:7474)'],
      dockerHint: 'docker start lightrag',
    },
  ],
};

const TERMINAL_TICKET_STATUSES = new Set([
  'RESOLVED',
  'DEGRADED_DONE',
  'REJECTED',
  'FAILED',
  'TIMEOUT_CLOSED',
  'MANUAL_REQUIRED',
]);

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
  const [projectBusy, setProjectBusy] = useState(false);
  const [projects, setProjects] = useState<ProjectProfile[]>(DEMO_PROJECTS);
  const [selectedProjectId, setSelectedProjectId] = useState<number | null>(DEMO_PROJECTS[0].id);
  const [projectStatus, setProjectStatus] = useState<ProjectStatusSnapshot | null>(DEMO_PROJECT_STATUS);
  const [projectDeepStatus, setProjectDeepStatus] = useState<ProjectDeepStatus | null>(null);
  const [latestProjectDiagnosis, setLatestProjectDiagnosis] = useState<ProjectDiagnoseResult | null>(null);
  const [replaying, setReplaying] = useState(false);
  const [scanning, setScanning] = useState(false);
  const [lastScanSummary, setLastScanSummary] = useState<string | null>(null);
  const [toast, setToast] = useState<string | null>(null);

  const eventSeqRef = useRef(3000);
  const ticketIdSeqRef = useRef(104);
  const timersRef = useRef<number[]>([]);

  const showToast = useCallback((msg: string) => {
    setToast(msg);
    const id = window.setTimeout(() => setToast(null), 3800);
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

  const selectedTicketStatus =
    tickets.find((t) => t.id === selectedTicketId)?.status ?? null;
  const isSelectedTicketTerminal =
    selectedTicketStatus !== null && TERMINAL_TICKET_STATUSES.has(selectedTicketStatus);

  // Live 模式下自动接入真实 EventSource SSE 与 HITL 审批单查询
  useEffect(() => {
    if (mode !== 'live' || !selectedTicketId) return;
    let cancelled = false;
    let es: EventSource | null = null;
    let reconnectFailures = 0;

    liveApi
      .getTicketEvents(selectedTicketId, 0)
      .then((history) => {
        if (!cancelled) {
          setEventsByTicket((prev) => ({ ...prev, [selectedTicketId]: history }));
        }
      })
      .catch(() => {});

    refreshLiveActions(selectedTicketId);

    // 终态工单（如 RESOLVED / DEGRADED_DONE / REJECTED / FAILED）无需再建立 SSE 长连接，
    // 避免服务端 complete() 关闭流后浏览器 EventSource 每 3 秒自动重连并触发原生 error 事件刷屏
    if (isSelectedTicketTerminal) {
      return () => {
        cancelled = true;
      };
    }

    es = new EventSource(`/api/tickets/${selectedTicketId}/stream`);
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

    const listener = (rawEvt: Event) => {
      const evt = rawEvt as MessageEvent;
      // 浏览器原生连接断开/重连触发的 'error' 不是服务端推送的业务错误事件（evt.data 为 undefined），
      // 严禁将其伪造成「排障过程中遇到异常 {}」写入时间线
      if (evt.type === 'error' && (typeof evt.data !== 'string' || evt.data.trim() === '')) {
        reconnectFailures += 1;
        if (es && (es.readyState === EventSource.CLOSED || reconnectFailures >= 3)) {
          es.close();
          es = null;
        }
        return;
      }

      reconnectFailures = 0;
      const eventId = Number(evt.lastEventId) || Date.now();
      const newEvent: OpsTicketEvent = {
        id: eventId,
        ticketId: selectedTicketId,
        eventType: evt.type as OpsTicketEvent['eventType'],
        agentName: 'OpsPilot-Live',
        payloadJson: typeof evt.data === 'string' ? evt.data : '{}',
        createTime: new Date().toISOString(),
      };
      setEventsByTicket((prev) => {
        const list = prev[selectedTicketId] ?? [];
        if (list.some((item) => item.id === eventId)) return prev;
        return { ...prev, [selectedTicketId]: [...list, newEvent] };
      });
      if (evt.type === 'done') {
        if (es) {
          es.close();
          es = null;
        }
      }
      if (
        evt.type === 'hitl_card' ||
        evt.type === 'verify_result' ||
        evt.type === 'state_change' ||
        evt.type === 'rca_report' ||
        evt.type === 'done'
      ) {
        refreshLiveData().catch(() => {});
        refreshLiveActions(selectedTicketId);
      }
    };

    eventTypes.forEach((t) => es?.addEventListener(t, listener));
    return () => {
      cancelled = true;
      if (es) {
        es.close();
      }
    };
  }, [mode, selectedTicketId, isSelectedTicketTerminal, refreshLiveData, refreshLiveActions]);

  // Live 模式下在治理视图定时拉取遥测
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
        showToast('本地后端 :8080 尚未启动，当前保持「演示模式」可直接完整体验');
        return;
      }
      setMode('live');
      await refreshLiveData();
      showToast('已切换至直连后端模式（Spring Boot :8080）');
    } else {
      setMode('demo');
      showToast('已切换至演示模式（无需启动后端）');
    }
  };

  const handleTriggerFault = async (domain: SimFaultDomain) => {
    setBusyAction(domain);
    try {
      if (mode === 'live') {
        await liveApi.triggerFault(domain);
        await refreshLiveData();
        showToast(`已在真实靶场制造 ${domain} 故障`);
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
        DB: '已制造 DB 慢 SQL 故障：连接池 5/5 占满（平台主库不受影响）',
        APP: '已制造 APP 故障：接口报错且业务线程池队列已塞满',
        REDIS: '已制造 Redis 故障：写入 3 个 512KB 大 Key',
        MQ: '已制造 MQ 故障：消费组已暂停，积压 5000 条消息',
      };
      showToast(toastMap[domain]);
    } catch (err) {
      showToast(`制造 ${domain} 故障失败：${err instanceof Error ? err.message : String(err)}`);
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
        showToast(domain === 'ALL' ? '全部 4 个故障靶场已恢复正常' : `${domain} 靶场已恢复正常`);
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
      showToast(domain === 'ALL' ? '全部 4 个模拟故障靶场已一键恢复正常' : `${domain} 靶场已恢复正常`);
    } catch (err) {
      showToast(`恢复失败：${err instanceof Error ? err.message : String(err)}`);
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
          summary: '订单库连接池 100% 打满，存在长耗时慢 SQL 阻塞业务',
        },
        APP: {
          service: 'order-service',
          alertName: 'OrderEndpoint500Spike',
          summary: '订单接口批量报 500 空指针异常且业务线程池拒绝新请求',
        },
        REDIS: {
          service: 'trade-cache-gateway',
          alertName: 'RedisBigKeyLatencySpike',
          summary: 'Redis 出现多个 512KB 大 Key 导致缓存响应延迟飙升',
        },
        MQ: {
          service: 'order-event-consumer',
          alertName: 'RocketMqConsumerLagSpike',
          summary: 'RocketMQ 订单消费组停止消费，消息积压 5000 条并产生死信',
        },
        UNKNOWN: {
          service: 'order-platform',
          alertName: 'CompoundMultiDomainIncident',
          summary: 'Redis 大 Key 慢查询引发下游 RocketMQ 消息积压（跨域复合故障）',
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
        showToast(`工单 ${res.ticketNo} 已接入（合并告警数：${res.alertCount}）`);
        return;
      }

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
          summary: stormBurst ? '100 条并发告警风暴已自动合并为 1 张工单' : meta.summary,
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
          ? 'Redis Lua 拦截了 99 条重复并发告警，仅创建 1 张工单，避免告警刷屏'
          : '成功创建故障工单，准备分配给 AI 排查专家',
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
          reason: '已抢占幂等排障租约，开始自动取证',
        });
      });

      if (isDegraded) {
        schedule(1100, () => {
          const summary =
            '【熔断降级兜底结果】由于大模型熔断器当前处于「跳闸（OPEN）」状态，系统自动跳过慢速模型调用，改用本地确定性规则引擎采集探针指标并生成应急建议，确保排障不中断。';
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
        showToast('大模型处于熔断状态：已自动改用本地规则引擎兜底完成排障');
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
              : domain === 'UNKNOWN'
                ? 'scanBigKeys'
                : 'getHikariPoolMetrics';

      const tool2 =
        domain === 'REDIS'
          ? 'queryRedisSlowLog'
          : domain === 'MQ'
            ? 'inspectMqDeadLetters'
            : domain === 'APP'
              ? 'getJvmThreadPoolMetrics'
              : domain === 'UNKNOWN'
                ? 'getMqConsumerLag'
                : 'queryActiveSlowSql';

      schedule(950, () => {
        pushEv('rag_hit', 'HybridRagRetriever', {
          query: meta.summary,
          topHitTitle:
            domain === 'UNKNOWN'
              ? 'Redis 大 Key 阻塞引发下游 MQ 消费积压联合排查手册'
              : `${domain} 域典型故障应急排查手册`,
          rrfScore: 0.0324,
          latencyMs: 8.3,
        });
        pushEv('tool_call', agentLabel, { step: 1, toolName: tool1, arguments: '{}' });
      });

      schedule(1600, () => {
        const ev1Data =
          domain === 'REDIS' || domain === 'UNKNOWN'
            ? [{ key: 'sim:biz:bigkey:1', sizeBytes: 524288, ttlSec: 1780 }]
            : domain === 'MQ'
              ? { topic: 'SIM_ORDER_EVENT_TOPIC', group: 'SIM_ORDER_CONSUMER_GROUP', paused: true, consumerLag: 5000 }
              : domain === 'APP'
                ? [{ exceptionType: 'NullPointerException', endpoint: '/api/simulator/order' }]
                : { poolName: 'opspilot-sim-target-pool', activeConnections: 5, maxPoolSize: 5 };

        pushEv('tool_result', agentLabel, { step: 1, evidenceId: 'EV-1', toolName: tool1, result: ev1Data });
        pushEv('tool_call', agentLabel, { step: 1, toolName: tool2, arguments: '{}' });
      });

      schedule(2300, () => {
        const ev2Data =
          domain === 'REDIS'
            ? [{ id: 1, command: 'GET sim:biz:bigkey:1', durationMicros: 28400 }]
            : domain === 'MQ' || domain === 'UNKNOWN'
              ? { topic: 'SIM_ORDER_EVENT_TOPIC', group: 'SIM_ORDER_CONSUMER_GROUP', paused: true, consumerLag: 5000, dlqCount: 5 }
              : domain === 'APP'
                ? { poolName: 'sim-biz-', activeCount: 4, queueSize: 20, rejectedCount: 9 }
                : [{ processId: 40991, db: 'opspilot_sim', durationSec: 22, sqlText: 'SELECT SLEEP(30) /* opspilot-sim-slow-sql */' }];

        pushEv('tool_result', agentLabel, { step: 1, evidenceId: 'EV-2', toolName: tool2, result: ev2Data });

        const summary =
          `【故障现象】${meta.summary}\n` +
          `【根因定位】依据现场采集的证据 [EV-1] 与 [EV-2]，已确认故障原因并过滤掉无依据猜测。\n` +
          '【后续处理】已输出处置方案，工单闭环并释放去重指纹。';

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

      showToast(stormBurst ? '100 条并发告警已自动合并为 1 张工单，正在实时排障' : '已发起排障，右侧可观看 AI 逐步查证过程');
    } catch (err) {
      showToast(`告警接入失败：${err instanceof Error ? err.message : String(err)}`);
    } finally {
      setBusyAction(null);
    }
  };

  // 一键完整体验剧本
  const handleRunScenario = async (scenario: 'db-hitl' | 'compound' | 'storm') => {
    if (scenario === 'db-hitl') {
      // 在演示模式下直接聚焦待审批的 DB 工单（如果已审批完，再点燃并新建一个）
      const pendingDb = tickets.find((t) => t.status === 'PENDING_APPROVAL');
      if (mode === 'demo' && pendingDb) {
        setSelectedTicketId(pendingDb.id);
        showToast('已定位到待你确认的 DB 慢 SQL 工单，请直接点击右侧「批准执行并自动复查」体验闭环！');
        return;
      }
      await handleTriggerFault('DB');
      await handleDispatchAlert('DB', false);
      return;
    }

    if (scenario === 'compound') {
      await handleTriggerFault('REDIS');
      await handleTriggerFault('MQ');
      await handleDispatchAlert('UNKNOWN', false);
      return;
    }

    await handleTriggerFault('DB');
    await handleDispatchAlert('DB', true);
  };

  const handleJumpToInvestigate = async (domain: FaultDomain) => {
    setActiveView('command');
    await handleDispatchAlert(domain, false);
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
    showToast(`模拟断网：已截断后半段消息，1.2 秒后携带位点 #${lastId} 自动重连补发...`);

    const tid = window.setTimeout(() => {
      setEventsByTicket((prev) => ({ ...prev, [selectedTicketId]: [...kept, ...missed] }));
      setReplaying(false);
      showToast(`重连成功！自动补齐漏收的 ${missed.length} 条排障记录，零丢失`);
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
            ? `审批通过：已执行 ${res.toolName} 并完成复查，工单状态变为 ${res.ticketStatus}`
            : `已驳回高危操作，工单状态变为 ${res.ticketStatus}`,
        );
        return;
      }

      const opName = operator.trim() || 'oncall-sre';
      const note = reason.trim() || (decision === 'APPROVE' ? '核对证据无误，同意修复' : '风险未确认，驳回操作');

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
                    ? JSON.stringify({ ok: true, tool: a.toolName, message: '服务端按数据库锁定参数执行成功' })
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
          reason: `审批人 ${opName} 已驳回（${note}），工单关闭`,
        });
        addEvent('done', 'System', { ticketId, done: true });
        showToast('已驳回高危修复，工单关闭');
        return;
      }

      setTickets((prev) =>
        prev.map((t) => (t.id === ticketId ? { ...t, status: 'VERIFYING', version: t.version + 1 } : t)),
      );
      addEvent('state_change', 'HitlActionService', {
        from: 'PENDING_APPROVAL',
        to: 'VERIFYING',
        operator: opName,
        reason: `审批通过（${note}），已按白名单终止慢 SQL，正在自动复查系统是否恢复`,
      });

      const tid = window.setTimeout(() => {
        addEvent('verify_result', 'VerifierAgent', {
          hikariActiveConnections: 0,
          activeSlowSqlCount: 0,
          verdict: 'PASSED',
          detail: '复查通过：数据库连接池已恢复到 0/5，慢 SQL 全部清空！',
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
        showToast('修复执行成功并通过自动复查，工单已解决！');
      }, 850);
      timersRef.current.push(tid);
    } catch (err) {
      showToast(`审批提交失败：${err instanceof Error ? err.message : String(err)}`);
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
        showToast('已拉取后端最新限流与熔断状态');
      } else {
        setGovernanceStatus((prev) => ({
          ...prev,
          rateLimiter: {
            ...prev.rateLimiter,
            p0Granted: prev.rateLimiter.p0Granted + 2,
            agedPromotedCount: prev.rateLimiter.agedPromotedCount + 1,
          },
        }));
        showToast('已刷新演示数据');
      }
    } catch (err) {
      showToast(`刷新失败：${err instanceof Error ? err.message : String(err)}`);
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
        showToast('熔断器已手动恢复正常（CLOSED）');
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
        showToast('熔断器已恢复正常，后续排障将重新使用 AI 大模型');
      }
    } catch (err) {
      showToast(`恢复熔断器失败：${err instanceof Error ? err.message : String(err)}`);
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
        lastTripReason: '大模型连续 3 次首包响应超时 (> 5000ms)',
      },
    }));
    showToast('已触发熔断（OPEN）！现在回到「排障演练台」发起排障，会看到系统自动切到本地规则降级');
  };

  const refreshProjectStatus = useCallback(
    async (projectId: number) => {
      setProjectBusy(true);
      try {
        if (mode === 'live') {
          const deep = await liveApi.getProjectDeepStatus(projectId);
          setProjectDeepStatus(deep);
          setProjectStatus(deep.topology);
        } else {
          setProjectStatus(DEMO_PROJECT_STATUS);
          setProjectDeepStatus({
            topology: DEMO_PROJECT_STATUS,
            containers: [
              {
                containerName: 'ragent-postgres',
                found: true,
                status: 'exited',
                running: false,
                exitCode: 0,
                oomKilled: false,
                restartCount: 0,
                startedAt: '',
                finishedAt: '',
                diagnosisTag: 'STOPPED_NORMALLY (ExitCode 0)',
                tailLogs: ['LOG: database system is shut down'],
              },
              {
                containerName: 'neo4j',
                found: true,
                status: 'exited',
                running: false,
                exitCode: 137,
                oomKilled: true,
                restartCount: 1,
                startedAt: '',
                finishedAt: '',
                diagnosisTag: 'OOM_OR_SIGKILL (ExitCode 137)',
                tailLogs: ['Killed by signal 9 (OOM)'],
              },
            ],
            rootExceptions: [
              {
                sourceName: 'backend.log',
                sourceType: 'LOCAL_FILE',
                language: 'JAVA',
                exceptionType: 'org.postgresql.util.PSQLException',
                rootMessage: 'Connection to 127.0.0.1:5432 refused.',
                businessClassOrFunc: 'com.nageoffer.ai.ragent.RagentApplication.main',
                sourceFile: 'com/nageoffer/ai/ragent/RagentApplication.java',
                lineNumber: 24,
                keyFrames: ['com.nageoffer.ai.ragent.RagentApplication.main(RagentApplication.java:24)'],
                rawExcerpt: 'Caused by: org.postgresql.util.PSQLException: Connection to 127.0.0.1:5432 refused.',
              },
            ],
            recentCommits: [],
            runtimeMetrics: {
              configured: false,
              actuatorHealthUrl: null,
              actuatorReachable: false,
              actuatorStatus: 'NOT_CONFIGURED',
              actuatorSummary: '',
              metricsUrl: null,
              metricsReachable: false,
              keyMetrics: {},
            },
          });
        }
      } catch (err) {
        showToast(`探测项目失败：${err instanceof Error ? err.message : String(err)}`);
      } finally {
        setProjectBusy(false);
      }
    },
    [mode, showToast],
  );

  const loadProjects = useCallback(async () => {
    if (mode !== 'live') {
      setProjects(DEMO_PROJECTS);
      setSelectedProjectId((prev) => prev ?? DEMO_PROJECTS[0].id);
      await refreshProjectStatus(DEMO_PROJECTS[0].id);
      return;
    }
    setProjectBusy(true);
    try {
      const list = await liveApi.listProjects();
      setProjects(list);
      if (list.length > 0) {
        const nextId = selectedProjectId && list.some((p) => p.id === selectedProjectId) ? selectedProjectId : list[0].id;
        setSelectedProjectId(nextId);
        const deep = await liveApi.getProjectDeepStatus(nextId);
        setProjectDeepStatus(deep);
        setProjectStatus(deep.topology);
      } else {
        setSelectedProjectId(null);
        setProjectStatus(null);
        setProjectDeepStatus(null);
      }
    } catch (err) {
      showToast(`加载接入项目失败：${err instanceof Error ? err.message : String(err)}`);
    } finally {
      setProjectBusy(false);
    }
  }, [mode, selectedProjectId, showToast, refreshProjectStatus]);

  const handleReadProjectSource = async (
    projectId: number,
    relativePath: string,
    line?: number | null,
  ): Promise<SourceSnippetEvidence> => {
    if (mode === 'live') {
      return liveApi.readProjectSourceSnippet(projectId, relativePath, line);
    }
    return {
      projectKey: 'ragent-local',
      relativePath,
      startLine: 1,
      endLine: 30,
      focusLine: line ?? 24,
      totalLines: 30,
      redacted: true,
      content: '>>   24 | SpringApplication.run(RagentApplication.class, args);\n     25 | // demo redacted password=***REDACTED***',
    };
  };

  const handleDiscoverProject = async (repoRoot: string): Promise<DiscoverDraftResponse> => {
    if (mode === 'live') {
      return liveApi.discoverProject(repoRoot);
    }
    return {
      projectKey: 'demo-discovered',
      displayName: '演示自动发现项目',
      projectType: 'JAVA_SPRING',
      sourceMode: 'LOCAL_PATH',
      repoRoot,
      basePackage: 'com.demo.service',
      topology: DEMO_PROJECTS[0].topology,
      logSources: DEMO_PROJECTS[0].logSources,
      discoveredFiles: ['docker-compose.yml', 'application.yml', 'pom.xml'],
    };
  };

  const handleSaveProject = async (editingId: number | null, payload: ProjectUpsertRequest) => {
    if (mode === 'live') {
      const saved = editingId
        ? await liveApi.updateProject(editingId, payload)
        : await liveApi.createProject(payload);
      const list = await liveApi.listProjects();
      setProjects(list);
      setSelectedProjectId(saved.id);
      const deep = await liveApi.getProjectDeepStatus(saved.id);
      setProjectDeepStatus(deep);
      setProjectStatus(deep.topology);
      showToast(editingId ? `已更新项目档案：${saved.displayName}` : `已成功接入新项目：${saved.displayName}`);
      return;
    }
    const fakeId = editingId ?? Date.now();
    const created: ProjectProfile = {
      ...payload,
      id: fakeId,
      createTime: new Date().toISOString(),
      updateTime: new Date().toISOString(),
    };
    setProjects((prev) =>
      editingId ? prev.map((p) => (p.id === editingId ? created : p)) : [...prev, created],
    );
    setSelectedProjectId(fakeId);
    showToast(editingId ? '演示模式：已更新项目档案' : '演示模式：已新增接入项目');
  };

  const handleDeleteProject = async (id: number) => {
    if (mode === 'live') {
      await liveApi.deleteProject(id);
      const list = await liveApi.listProjects();
      setProjects(list);
      if (list.length > 0) {
        setSelectedProjectId(list[0].id);
        const snap = await liveApi.getProjectStatus(list[0].id);
        setProjectStatus(snap);
      } else {
        setSelectedProjectId(null);
        setProjectStatus(null);
      }
      showToast('已删除项目档案');
      return;
    }
    setProjects((prev) => prev.filter((p) => p.id !== id));
    showToast('演示模式：已删除项目档案');
  };

  const handleDiagnoseProject = async (projectId: number) => {
    setProjectBusy(true);
    try {
      if (mode === 'live') {
        const res = await liveApi.diagnoseProject(projectId);
        setLatestProjectDiagnosis(res);
        await refreshLiveData();
        setSelectedTicketId(res.ticketId);
        setActiveView('command');
        showToast(
          res.deduplicated
            ? `已收敛至活跃诊断工单 ${res.ticketNo}（累计告警 x${res.alertCount}）`
            : `已发起「${res.displayName}」深度故障锁定，工单 ${res.ticketNo} 正在实时排障`,
        );
        return;
      }

      // Demo 模式：模拟完整的多步深度取证 + 结构化 RcaVerdict 结论卡
      const proj = projects.find((p) => p.id === projectId) ?? projects[0];
      const newId = ++ticketIdSeqRef.current;
      const ticketNo = `OPS-DEMO-PRJ-${String(newId).slice(-3)}`;
      const demoVerdict: RcaVerdict = {
        lockLevel: 'INFRA_CONTAINER',
        confidence: 'HIGH',
        primaryRootCause: {
          target: 'ragent-postgres (:5432) / neo4j (:7474)',
          summary:
            '依据拓扑归约 [EV-1] 与容器运行态 [EV-2]，一级根因锁定为底层容器 ragent-postgres（ExitCode=0 人工停机）与 neo4j（ExitCode=137 OOM 被杀）；应用日志 [EV-3] 与源码窗口 [EV-4] 证实 Ragent 主服务启动连接被拒系下游依赖离线引发。',
          evidenceIds: ['EV-1', 'EV-2', 'EV-3', 'EV-4'],
        },
        cascadingImpacts: [
          'Ragent 主服务 (:9090) 因上游 PostgreSQL (:5432) 不可达导致启动期数据源初始化失败',
          'LightRAG 知识图谱 (:9621) 因依赖 Neo4j (:7474) 离线处于不可用状态',
        ],
        codeOrConfigLocation: {
          language: 'JAVA',
          file: 'com/nageoffer/ai/ragent/RagentApplication.java',
          line: 24,
          snippet:
            '     22 | public static void main(String[] args) {\n     23 |   // datasource password=***REDACTED***\n>>   24 |   SpringApplication.run(RagentApplication.class, args);\n     25 | }',
        },
        recommendedAction: {
          type: 'HITL_CONTAINER_START',
          summary: '建议调大 neo4j 内存限制后通过 HITL 审批启动 ragent-postgres 与 neo4j 容器，并由 VerifierAgent 复查翻绿。',
        },
      };
      const demoSummary =
        `【通用项目深度故障锁定报告】\n- 一级根因：ragent-postgres / neo4j（依据 [EV-1][EV-2]）\n- 连带受损：Ragent 主服务 (:9090)、LightRAG (:9621)\n- 最小修复建议：优先恢复一级根因容器并复查全链路翻绿。`;
      const demoEvidence = [
        { evidenceId: 'EV-1', toolName: 'probeProjectTopology', argumentsJson: JSON.stringify({ projectId }), result: DEMO_PROJECT_STATUS, collectedAt: new Date().toISOString() },
        { evidenceId: 'EV-2', toolName: 'inspectProjectContainers', argumentsJson: JSON.stringify({ projectId }), result: [{ containerName: 'neo4j', exitCode: 137, oomKilled: true, diagnosisTag: 'OOM_OR_SIGKILL (ExitCode 137)' }], collectedAt: new Date().toISOString() },
        { evidenceId: 'EV-3', toolName: 'extractProjectRootExceptions', argumentsJson: JSON.stringify({ projectId }), result: [{ language: 'JAVA', exceptionType: 'org.postgresql.util.PSQLException', rootMessage: 'Connection to 127.0.0.1:5432 refused.', sourceFile: 'com/nageoffer/ai/ragent/RagentApplication.java', lineNumber: 24 }], collectedAt: new Date().toISOString() },
        { evidenceId: 'EV-4', toolName: 'readProjectSourceOrConfig', argumentsJson: JSON.stringify({ projectId, focusLine: 24 }), result: { relativePath: 'com/nageoffer/ai/ragent/RagentApplication.java', focusLine: 24, redacted: true }, collectedAt: new Date().toISOString() },
      ];
      const newTicket: OpsTicket = {
        id: newId,
        ticketNo,
        serviceName: proj?.displayName ?? 'Ragent AI',
        alertFingerprint: `manual:${proj?.projectKey ?? 'ragent-local'}:demo`,
        activeFingerprint: null,
        faultDomain: 'DB',
        severity: 'P1',
        status: 'RESOLVED',
        diagnosisMode: 'AI',
        alertCount: 1,
        lastFiredAt: new Date().toISOString(),
        alertPayload: JSON.stringify({ summary: `${proj?.displayName ?? 'Ragent AI'} 深度故障锁定`, projectKey: proj?.projectKey }),
        targetProjectId: projectId,
        rcaSummary: demoSummary,
        rcaVerdictJson: JSON.stringify(demoVerdict),
        evidenceSnapshot: JSON.stringify(demoEvidence),
        ownerNode: 'opspilot-demo',
        version: 2,
        createTime: new Date().toISOString(),
      };
      setTickets((prev) => [newTicket, ...prev]);
      setEventsByTicket((prev) => ({
        ...prev,
        [newId]: [
          {
            id: ++eventSeqRef.current,
            ticketId: newId,
            eventType: 'thought',
            agentName: 'ProjectFaultLocalizer',
            payloadJson: JSON.stringify({ thought: '启动「拓扑归约 → 容器运行态 → 4 语言根异常 → 脱敏源码窗口」深度下钻锁定流程。' }),
            createTime: new Date().toISOString(),
          },
          {
            id: ++eventSeqRef.current,
            ticketId: newId,
            eventType: 'tool_result',
            agentName: 'ProjectFaultLocalizer',
            payloadJson: JSON.stringify({ toolName: 'probeProjectTopology', evidenceId: 'EV-1', result: DEMO_PROJECT_STATUS }),
            createTime: new Date().toISOString(),
          },
          {
            id: ++eventSeqRef.current,
            ticketId: newId,
            eventType: 'rca_report',
            agentName: 'ProjectFaultLocalizer',
            payloadJson: JSON.stringify({ summary: demoSummary, evidenceCount: 4, verdict: demoVerdict }),
            createTime: new Date().toISOString(),
          },
          {
            id: ++eventSeqRef.current,
            ticketId: newId,
            eventType: 'done',
            agentName: 'System',
            payloadJson: JSON.stringify({ ticketId: newId, done: true }),
            createTime: new Date().toISOString(),
          },
        ],
      }));
      setLatestProjectDiagnosis({
        ticketId: newId,
        ticketNo,
        status: 'RESOLVED',
        diagnosisMode: 'AI',
        deduplicated: false,
        alertCount: 1,
        targetProjectId: projectId,
        projectKey: proj?.projectKey ?? 'ragent-local',
        displayName: proj?.displayName ?? 'Ragent AI',
        streamUrl: `/api/tickets/${newId}/stream`,
        rcaSummary: demoSummary,
        rcaVerdict: demoVerdict,
      });
      setSelectedTicketId(newId);
      setActiveView('command');
      showToast(`演示模式：已生成「${proj?.displayName ?? '项目'}」结构化故障锁定结论卡（${ticketNo}）`);
    } catch (err) {
      showToast(`深度诊断触发失败：${err instanceof Error ? err.message : String(err)}`);
    } finally {
      setProjectBusy(false);
    }
  };

  useEffect(() => {
    if (activeView === 'projects') {
      loadProjects();
    }
  }, [activeView, mode]);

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
        setLastScanSummary(`20 次假单号攻击完毕：内存布隆直接拦截 ${blockedDelta} 次，打到数据库仅 ${dbDelta} 次`);
        return;
      }

      setCacheStats((prev) => ({
        ...prev,
        bloomBlockedCount: prev.bloomBlockedCount + 20,
      }));
      setLastScanSummary('20 次假单号攻击完毕：布隆过滤器在内存层直接拦掉 20 次，0 次打到 MySQL 数据库！');
    } finally {
      setScanning(false);
    }
  };

  const selectedTicket = tickets.find((t) => t.id === selectedTicketId) ?? null;
  const selectedEvents = selectedTicketId ? eventsByTicket[selectedTicketId] ?? [] : [];
  const selectedActions = selectedTicketId ? actionsByTicket[selectedTicketId] ?? [] : [];

  const pendingApprovalCount = tickets.filter((t) => t.status === 'PENDING_APPROVAL').length;
  const activeFaultCount = [
    simStatus.simulator.dbFaultActive,
    simStatus.simulator.appNpeEnabled || simStatus.simulator.appPoolSaturated,
    Boolean(simStatus.simulator.redisFaultActive) || (simStatus.redisBigKeyCount ?? 0) > 0,
    Boolean(simStatus.simulator.mqConsumerPaused) || (simStatus.mqLag?.consumerLag ?? 0) > 0,
  ].filter(Boolean).length;

  return (
    <div className="app-shell">
      <aside className="sidebar" aria-label="主功能导航">
        <div className="brand-header">
          <div className="brand-icon">
            <Shield size={18} aria-hidden="true" />
          </div>
          <div>
            <div className="brand-name">OpsPilot</div>
            <div className="brand-tagline">智能故障排障助手</div>
          </div>
        </div>

        <nav className="nav-list" aria-label="页面切换">
          <button
            type="button"
            className={`nav-item ${activeView === 'command' ? 'active' : ''}`}
            aria-current={activeView === 'command' ? 'page' : undefined}
            onClick={() => setActiveView('command')}
          >
            <div className="nav-item-top">
              <span className="nav-item-label">
                <Terminal size={16} aria-hidden="true" /> 智能排障台
              </span>
              {pendingApprovalCount > 0 && <span className="badge badge-warn">{pendingApprovalCount} 待确认</span>}
            </div>
            <span className="nav-item-desc">AI 查根因 (RCA) + 人工确认 (HITL)</span>
          </button>

          <button
            type="button"
            className={`nav-item ${activeView === 'chaos' ? 'active' : ''}`}
            aria-current={activeView === 'chaos' ? 'page' : undefined}
            onClick={() => setActiveView('chaos')}
          >
            <div className="nav-item-top">
              <span className="nav-item-label">
                <Flame size={16} aria-hidden="true" /> 故障模拟实验室
              </span>
              {activeFaultCount > 0 && <span className="badge badge-danger">{activeFaultCount} 模拟中</span>}
            </div>
            <span className="nav-item-desc">安全制造 DB/APP/Redis/MQ 故障</span>
          </button>

          <button
            type="button"
            className={`nav-item ${activeView === 'resilience' ? 'active' : ''}`}
            aria-current={activeView === 'resilience' ? 'page' : undefined}
            onClick={() => setActiveView('resilience')}
          >
            <div className="nav-item-top">
              <span className="nav-item-label">
                <Radar size={16} aria-hidden="true" /> 系统安全防护
              </span>
              {governanceStatus.circuitBreaker.state !== 'CLOSED' && (
                <span className="badge badge-danger">已切备用</span>
              )}
            </div>
            <span className="nav-item-desc">熔断降级、防饥饿限流、布隆防穿透</span>
          </button>

          <button
            type="button"
            className={`nav-item ${activeView === 'projects' ? 'active' : ''}`}
            aria-current={activeView === 'projects' ? 'page' : undefined}
            onClick={() => setActiveView('projects')}
          >
            <div className="nav-item-top">
              <span className="nav-item-label">
                <Link2 size={16} aria-hidden="true" /> 我的项目监控
              </span>
              {projectStatus && (
                <span className={`badge ${projectStatus.overallStatus === 'HEALTHY' ? 'badge-ok' : 'badge-warn'}`}>
                  {projectStatus.upCount}/{projectStatus.totalCount}
                </span>
              )}
            </div>
            <span className="nav-item-desc">本机/服务器接入与拓扑根因归约</span>
          </button>
        </nav>

        <div className="sidebar-footer">
          <details className="disclosure">
            <summary>后台运行组件 (底层中间件 4)</summary>
            <div className="disclosure-body mono" style={{ fontSize: 11.5, color: '#94a3b8', display: 'flex', flexDirection: 'column', gap: 5 }}>
              <div>● MySQL :13306</div>
              <div>● PG16 Vector :15432</div>
              <div>● Redis :16379</div>
              <div>● RocketMQ :9876</div>
            </div>
          </details>
        </div>
      </aside>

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
                showToast('已刷新实时数据');
              })
              .catch(() => {});
          } else {
            showToast('当前是演示模式，点任意场景卡即可直接体验');
          }
        }}
      />

      <main className="workspace">
        {activeView === 'command' && (
          <>
            <section className="card scenario-bar" aria-label="快速体验场景">
              <div className="scenario-bar-head">
                <h2 className="scenario-bar-title">
                  <Sparkles size={15} color="#22d3ee" aria-hidden="true" />
                  快速体验：选一个典型故障场景点一下，看 AI 怎么干活
                </h2>
                <button
                  type="button"
                  className="btn btn-sm btn-emerald"
                  disabled={busyAction !== null}
                  onClick={() => handleRecoverFault('ALL')}
                >
                  <RotateCcw size={13} aria-hidden="true" /> 恢复全部模拟故障
                </button>
              </div>

              <div className="scenario-grid">
                <button
                  type="button"
                  className="scenario-card"
                  disabled={busyAction !== null}
                  onClick={() => handleRunScenario('db-hitl')}
                >
                  <div className="scenario-card-title">
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                      <Database size={14} color="#f59e0b" aria-hidden="true" /> 1. 数据库卡死 + 人工确认 (慢 SQL / HITL)
                    </span>
                    <ArrowRight size={14} color="#94a3b8" aria-hidden="true" />
                  </div>
                  <span className="scenario-card-desc">
                    体验完整闭环：AI 查出慢查询（慢 SQL）→ 暂停等你点「同意」（HITL）→ 自动清理并复查恢复。
                  </span>
                </button>

                <button
                  type="button"
                  className="scenario-card"
                  disabled={busyAction !== null}
                  onClick={() => handleRunScenario('compound')}
                >
                  <div className="scenario-card-title">
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                      <Layers size={14} color="#a78bfa" aria-hidden="true" /> 2. 缓存 + 消息同时堵车 (Redis + MQ 复合 DAG)
                    </span>
                    <ArrowRight size={14} color="#94a3b8" aria-hidden="true" />
                  </div>
                  <span className="scenario-card-desc">
                    同时制造缓存塞满（大 Key）和消息积压（MQ Lag），看多智能体（Multi-Agent）并行分工排查。
                  </span>
                </button>

                <button
                  type="button"
                  className="scenario-card"
                  disabled={busyAction !== null}
                  onClick={() => handleRunScenario('storm')}
                >
                  <div className="scenario-card-title">
                    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
                      <Zap size={14} color="#22d3ee" aria-hidden="true" /> 3. 100 条重复报错合并 (告警风暴收敛)
                    </span>
                    <ArrowRight size={14} color="#94a3b8" aria-hidden="true" />
                  </div>
                  <span className="scenario-card-desc">
                    模拟 1 秒内涌入 100 条同样报错，验证 Redis Lua 自动去重收敛只建 1 张工单，绝不刷屏。
                  </span>
                </button>
              </div>
            </section>

            <div className="command-grid">
              <TicketQueuePanel
                tickets={tickets}
                selectedTicketId={selectedTicketId}
                onSelectTicket={setSelectedTicketId}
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
          </>
        )}

        {activeView === 'chaos' && (
          <ChaosLabView
            simStatus={simStatus}
            busyAction={busyAction}
            onTriggerFault={handleTriggerFault}
            onRecoverFault={handleRecoverFault}
            onJumpToInvestigate={handleJumpToInvestigate}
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

        {activeView === 'projects' && (
          <ProjectAccessView
            mode={mode}
            projects={projects}
            selectedProjectId={selectedProjectId}
            statusSnapshot={projectStatus}
            deepStatus={projectDeepStatus}
            busy={projectBusy}
            latestDiagnosis={latestProjectDiagnosis}
            onSelectProject={(id) => {
              setSelectedProjectId(id);
              refreshProjectStatus(id);
            }}
            onRefreshStatus={refreshProjectStatus}
            onDiscover={handleDiscoverProject}
            onSaveProject={handleSaveProject}
            onDeleteProject={handleDeleteProject}
            onReadSourceSnippet={handleReadProjectSource}
            onDiagnoseProject={handleDiagnoseProject}
            onOpenTicket={(tid) => {
              setSelectedTicketId(tid);
              setActiveView('command');
            }}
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
