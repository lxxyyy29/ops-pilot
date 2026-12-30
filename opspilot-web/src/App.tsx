import { Input, Select } from 'antd';
import {
  ArrowRight,
  Bell,
  BookOpen,
  ChevronDown,
  Download,
  Flame,
  Github,
  Link2,
  LogIn,
  LogOut,
  Radar,
  RefreshCw,
  RotateCcw,
  Search,
  Settings,
  Sparkles,
  Terminal,
  Wifi,
  Zap,
} from 'lucide-react';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  APP_VERSION,
  REPO_URL,
  checkForUpdates,
  clearPendingUpdate,
  getLocalBackendConfig,
  getStandaloneSession,
  getStandaloneStatus,
  installUpdate,
  isDesktopApp,
  listenLocalBackendProgress,
  listenStandaloneTicketsChanged,
  openExternalUrl,
  pickLocalBackendDir,
  requestNotificationPermission,
  restartStandaloneBackend,
  sendSystemNotification,
  setDesktopNotifyEnabled,
  startLocalBackend,
  startStandaloneBackend,
  type UpdateInfo,
  type UpdateProgress,
} from './api/desktopBridge';
import {
  checkBackendHealth,
  clearAuthToken,
  getApiBaseUrl,
  getAuthToken,
  getSavedApiBaseUrl,
  setApiBaseUrl,
  setAdoptedApiBaseUrl,
  setAuthToken,
  setStoredAuthUser,
  getStoredAuthUser,
  liveApi,
  setUnauthorizedHandler,
  type AuthUser,
} from './api/opspilotApi';
import { subscribeTicketSse } from './api/sseClient';
import { BackendOfflineScreen } from './components/BackendOfflineScreen';
import { CommandPalette, type CommandPaletteItem } from './components/CommandPalette';
import { LoginModal } from './components/LoginModal';
import { OnboardingWizardModal, shouldAutoOpenOnboarding } from './components/OnboardingWizardModal';
import { SettingsModal } from './components/SettingsModal';
import { UpdateModal } from './components/UpdateModal';
import { UserGuideModal } from './components/UserGuideModal';
import { AgentTimelineStage } from './components/AgentTimelineStage';
import { ChaosLabView } from './components/ChaosLabView';
import { PageHeader } from './components/PageHeader';
import { ProjectAccessView } from './components/ProjectAccessView';
import { ResilienceView } from './components/ResilienceView';
import { TicketQueuePanel } from './components/TicketQueuePanel';
import { TopBar } from './components/TopBar';
import { createInitialDemoSnapshot } from './demo/demoEngine';
import { exportTicketReport } from './utils/report';
import {
  STAGE_MESSAGES,
  shouldShowOfflineOnStartup,
  type BackendErrorKind,
  type BackendStartupStage,
} from './utils/localBackend';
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
  TicketDataScope,
} from './types/opspilot';

function isDemoTicketRecord(ticket: OpsTicket): boolean {
  if (ticket.isDemo) return true;
  if (ticket.ticketNo && ticket.ticketNo.toUpperCase().startsWith('OPS-DEMO-')) return true;
  return Boolean(ticket.alertFingerprint && ticket.alertFingerprint.toLowerCase().startsWith('demo-fp-'));
}

const EMPTY_SIMULATOR_STATUS: SimulatorStatus = {
  simulator: {
    dbFaultActive: false,
    appNpeEnabled: false,
    appPoolSaturated: false,
    redisFaultActive: false,
    mqConsumerPaused: false,
    mqConsumerLag: 0,
    mqDlqCount: 0,
    degradeSwitches: {},
    appRejectedCount: 0,
    bufferedErrorLogs: 0,
  },
  dbPool: {
    poolName: '-',
    activeConnections: 0,
    idleConnections: 0,
    totalConnections: 0,
    threadsAwaitingConnection: 0,
    maxPoolSize: 5,
  },
  appThreadPool: {
    poolName: '-',
    activeCount: 0,
    poolSize: 0,
    maxPoolSize: 4,
    queueSize: 0,
    queueCapacity: 20,
    rejectedCount: 0,
  },
  activeSlowSqlCount: 0,
  redisBigKeyCount: 0,
  mqLag: {
    topic: '-',
    consumerGroup: '-',
    paused: false,
    consumerLag: 0,
    producedCount: 0,
    consumedCount: 0,
    dlqCount: 0,
  },
};

const EMPTY_CACHE_STATS: CacheStats = {
  bloomBlockedCount: 0,
  nullCacheHitCount: 0,
  cacheHitCount: 0,
  dbFallbackCount: 0,
};

const EMPTY_GOVERNANCE_STATUS: GovernanceStatus = {
  rateLimiter: {
    maxCapacity: 10,
    activePermits: 0,
    queuedRequests: 0,
    p0Granted: 0,
    p1Granted: 0,
    p2Granted: 0,
    agedPromotedCount: 0,
    rejectedCount: 0,
    p1AgingMs: 15000,
    p2AgingMs: 30000,
  },
  circuitBreaker: {
    state: 'CLOSED',
    windowSamples: 0,
    windowFailureRate: 0,
    consecutiveFailures: 0,
    totalTrips: 0,
    lastTripReason: '',
    ttftTimeoutMs: 5000,
    openCooldownMs: 30000,
  },
};

type NavView = 'command' | 'chaos' | 'resilience' | 'projects';

const DEMO_PROJECTS: ProjectProfile[] = [
  {
    id: -101,
    projectKey: 'demo-sandbox-shop',
    displayName: '演示商城样本（离线模拟）',
    projectType: 'JAVA_SPRING',
    sourceMode: 'LOCAL_PATH',
    repoRoot: '/demo-sandbox/shop-service',
    gitRepoUrl: null,
    gitBranch: 'main',
    basePackage: 'com.demo.shop',
    topology: [
      {
        id: 'demo-orders-api',
        name: '订单主服务 (:9090)',
        domain: 'APP',
        protocol: 'HTTP',
        endpoint: 'http://demo-orders.local:9090/health',
        containerName: null,
        accept4xxAsAlive: true,
        dependsOn: ['demo-postgres', 'demo-redis', 'demo-search'],
        dockerHint: '启动演示订单服务 :9090',
      },
      {
        id: 'demo-postgres',
        name: '示例 PostgreSQL (:5432)',
        domain: 'DB',
        protocol: 'TCP',
        endpoint: 'demo-postgres.local:5432',
        containerName: 'demo-postgres',
        accept4xxAsAlive: true,
        dependsOn: [],
        dockerHint: 'docker start demo-postgres',
      },
      {
        id: 'demo-redis',
        name: '示例 Redis 缓存 (:6379)',
        domain: 'REDIS',
        protocol: 'TCP',
        endpoint: 'demo-redis.local:6379',
        containerName: 'demo-redis',
        accept4xxAsAlive: true,
        dependsOn: [],
        dockerHint: 'docker start demo-redis',
      },
      {
        id: 'demo-search',
        name: '示例搜索服务 (:9621)',
        domain: 'APP',
        protocol: 'HTTP',
        endpoint: 'http://demo-search.local:9621/health',
        containerName: 'demo-search',
        accept4xxAsAlive: false,
        dependsOn: ['demo-index-db'],
        dockerHint: 'docker start demo-search',
      },
      {
        id: 'demo-index-db',
        name: '示例索引库 (:7474)',
        domain: 'DB',
        protocol: 'HTTP',
        endpoint: 'http://demo-index-db.local:7474',
        containerName: 'demo-index-db',
        accept4xxAsAlive: true,
        dependsOn: [],
        dockerHint: 'docker start demo-index-db',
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
  projectId: -101,
  projectKey: 'demo-sandbox-shop',
  displayName: '演示商城样本（离线模拟）',
  projectType: 'JAVA_SPRING',
  sourceMode: 'LOCAL_PATH',
  overallStatus: 'DEGRADED',
  upCount: 1,
  totalCount: 5,
  checkedAt: new Date().toISOString(),
  components: [
    {
      id: 'demo-orders-api',
      name: '订单主服务 (:9090)',
      domain: 'APP',
      protocol: 'HTTP',
      endpoint: 'http://demo-orders.local:9090/health',
      containerName: null,
      up: false,
      latencyMs: 3,
      detail: '连接失败（示例服务未启动）',
      dependsOn: ['demo-postgres', 'demo-redis', 'demo-search'],
      role: 'CASCADING_IMPACT',
      blockedBy: ['示例 PostgreSQL (:5432)', '示例索引库 (:7474)'],
      dockerHint: '启动演示订单服务 :9090',
    },
    {
      id: 'demo-postgres',
      name: '示例 PostgreSQL (:5432)',
      domain: 'DB',
      protocol: 'TCP',
      endpoint: 'demo-postgres.local:5432',
      containerName: 'demo-postgres',
      up: false,
      latencyMs: 2,
      detail: '端口未监听（示例容器未启动）',
      dependsOn: [],
      role: 'ROOT_CAUSE_CANDIDATE',
      blockedBy: [],
      dockerHint: 'docker start demo-postgres',
    },
    {
      id: 'demo-redis',
      name: '示例 Redis 缓存 (:6379)',
      domain: 'REDIS',
      protocol: 'TCP',
      endpoint: 'demo-redis.local:6379',
      containerName: 'demo-redis',
      up: true,
      latencyMs: 1,
      detail: '端口连通正常（1ms）',
      dependsOn: [],
      role: 'HEALTHY',
      blockedBy: [],
      dockerHint: 'docker start demo-redis',
    },
    {
      id: 'demo-search',
      name: '示例搜索服务 (:9621)',
      domain: 'APP',
      protocol: 'HTTP',
      endpoint: 'http://demo-search.local:9621/health',
      containerName: 'demo-search',
      up: false,
      latencyMs: 2,
      detail: '连接失败（示例服务未启动）',
      dependsOn: ['demo-index-db'],
      role: 'CASCADING_IMPACT',
      blockedBy: ['示例索引库 (:7474)'],
      dockerHint: 'docker start demo-search',
    },
    {
      id: 'demo-index-db',
      name: '示例索引库 (:7474)',
      domain: 'DB',
      protocol: 'HTTP',
      endpoint: 'http://demo-index-db.local:7474',
      containerName: 'demo-index-db',
      up: false,
      latencyMs: 2,
      detail: '连接失败（示例服务未启动）',
      dependsOn: [],
      role: 'ROOT_CAUSE_CANDIDATE',
      blockedBy: [],
      dockerHint: 'docker start demo-index-db',
    },
  ],
  rootCauseCandidates: [
    {
      id: 'demo-postgres',
      name: '示例 PostgreSQL (:5432)',
      domain: 'DB',
      protocol: 'TCP',
      endpoint: 'demo-postgres.local:5432',
      containerName: 'demo-postgres',
      up: false,
      latencyMs: 2,
      detail: '端口未监听',
      dependsOn: [],
      role: 'ROOT_CAUSE_CANDIDATE',
      blockedBy: [],
      dockerHint: 'docker start demo-postgres',
    },
    {
      id: 'demo-index-db',
      name: '示例索引库 (:7474)',
      domain: 'DB',
      protocol: 'HTTP',
      endpoint: 'http://demo-index-db.local:7474',
      containerName: 'demo-index-db',
      up: false,
      latencyMs: 2,
      detail: '连接失败',
      dependsOn: [],
      role: 'ROOT_CAUSE_CANDIDATE',
      blockedBy: [],
      dockerHint: 'docker start demo-index-db',
    },
  ],
  cascadingNodes: [
    {
      id: 'demo-orders-api',
      name: '订单主服务 (:9090)',
      domain: 'APP',
      protocol: 'HTTP',
      endpoint: 'http://demo-orders.local:9090/health',
      containerName: null,
      up: false,
      latencyMs: 3,
      detail: '连接失败',
      dependsOn: ['demo-postgres', 'demo-redis', 'demo-search'],
      role: 'CASCADING_IMPACT',
      blockedBy: ['示例 PostgreSQL (:5432)', '示例索引库 (:7474)'],
      dockerHint: '启动演示订单服务 :9090',
    },
    {
      id: 'demo-search',
      name: '示例搜索服务 (:9621)',
      domain: 'APP',
      protocol: 'HTTP',
      endpoint: 'http://demo-search.local:9621/health',
      containerName: 'demo-search',
      up: false,
      latencyMs: 2,
      detail: '连接失败',
      dependsOn: ['demo-index-db'],
      role: 'CASCADING_IMPACT',
      blockedBy: ['示例索引库 (:7474)'],
      dockerHint: 'docker start demo-search',
    },
  ],
};

const TERMINAL_TICKET_STATUSES = new Set([
  'RESOLVED',
  'DEGRADED_DONE',
  'REJECTED',
  'FAILED',
  'EXEC_FAILED',
  'TIMEOUT_CLOSED',
  'MANUAL_REQUIRED',
]);

const LAST_MODE_STORAGE_KEY = 'opspilot.lastMode';

function getSavedLastMode(): string | null {
  try {
    return window.localStorage.getItem(LAST_MODE_STORAGE_KEY);
  } catch {
    return null;
  }
}

function saveLastMode(next: 'live' | 'demo'): void {
  try {
    window.localStorage.setItem(LAST_MODE_STORAGE_KEY, next);
  } catch {
    // ignore storage errors
  }
}

export default function App() {
  const initialDemo = useRef(createInitialDemoSnapshot()).current;

  const [activeView, setActiveView] = useState<NavView>(() => {
    // 支持 #/projects 等深链直达（含接入页），自动化工具无需先点导航
    const h = typeof window !== 'undefined' ? window.location.hash.replace('#/', '') : '';
    return h === 'chaos' || h === 'resilience' || h === 'projects' ? h : 'command';
  });
  const [mode, setMode] = useState<'live' | 'demo'>('demo');
  const [backendOnline, setBackendOnline] = useState(false);
  const [authUser, setAuthUser] = useState<AuthUser | null>(() => getStoredAuthUser());
  const [loginModalOpen, setLoginModalOpen] = useState(false);
  const [loginHint, setLoginHint] = useState<string | null>(null);
  const [settingsOpen, setSettingsOpen] = useState(false);
  const [guideOpen, setGuideOpen] = useState(false);
  const [onboardingOpen, setOnboardingOpen] = useState<boolean>(() => shouldAutoOpenOnboarding());
  const [paletteOpen, setPaletteOpen] = useState(false);
  const [updateModalOpen, setUpdateModalOpen] = useState(false);
  const [pendingUpdate, setPendingUpdate] = useState<UpdateInfo | null>(null);
  const [updateInstalling, setUpdateInstalling] = useState(false);
  const [updateProgress, setUpdateProgress] = useState<UpdateProgress | null>(null);
  const [updateError, setUpdateError] = useState<string | null>(null);
  // 仅记在内存：点「稍后再说」本次运行不再弹窗，下次启动重新提醒
  const dismissedUpdateVersionRef = useRef<string | null>(null);

  // 后端没起一键启动屏状态（仅直连启动/切换时探测失败触发；演示模式永不显示）
  const [backendOfflineOpen, setBackendOfflineOpen] = useState(false);
  const [startupStage, setStartupStage] = useState<BackendStartupStage>('idle');
  const [startupStatusMsg, setStartupStatusMsg] = useState('');
  const [startupErrorKind, setStartupErrorKind] = useState<BackendErrorKind | null>(null);
  const [startupErrorMsg, setStartupErrorMsg] = useState<string | null>(null);
  const [startupErrorDetail, setStartupErrorDetail] = useState<string | null>(null);
  const [offlineRechecking, setOfflineRechecking] = useState(false);
  const [localBackendDir, setLocalBackendDir] = useState<string | null>(null);
  const [standaloneAvailable, setStandaloneAvailable] = useState(false);
  const standaloneAvailableRef = useRef(false);
  const autoReloginInFlightRef = useRef<Promise<boolean> | null>(null);
  const lastAutoReloginAtRef = useRef(0);
  const lastSavedBaseRef = useRef(getSavedApiBaseUrl());
  standaloneAvailableRef.current = standaloneAvailable;
  const [startupChecked, setStartupChecked] = useState<boolean>(
    () => !isDesktopApp() || Boolean(getSavedApiBaseUrl()) || getSavedLastMode() === 'demo',
  );
  const healthPollSeqRef = useRef(0);

  // 系统通知开关（默认开启，持久化到 localStorage）
  const [notifyOn, setNotifyOn] = useState<boolean>(() => {
    try {
      const saved = window.localStorage.getItem('opspilot.notify');
      return saved === null ? true : saved === '1';
    } catch {
      return true;
    }
  });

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
  const [autoOpenProjectCreateSeq, setAutoOpenProjectCreateSeq] = useState(0);
  const [autoOpenProjectRequest, setAutoOpenProjectRequest] = useState<{
    seq: number;
    tab?: 'probe' | 'discover';
    initialUrl?: string;
  } | null>(null);
  const [replaying, setReplaying] = useState(false);
  const [scanning, setScanning] = useState(false);
  const [lastScanSummary, setLastScanSummary] = useState<string | null>(null);
  const [toast, setToast] = useState<string | null>(null);

  // 纯界面层加载状态与工单 4 列筛选状态（不改动任何接口与业务逻辑）
  const [refreshing, setRefreshing] = useState(false);
  const [eventsLoading, setEventsLoading] = useState(false);
  const [ticketDomainFilter, setTicketDomainFilter] = useState<string>('ALL');
  const [ticketStatusFilter, setTicketStatusFilter] = useState<string>('ALL');
  const [ticketSearch, setTicketSearch] = useState<string>('');
  const [liveTicketScope, setLiveTicketScope] = useState<TicketDataScope>('projects');

  // 动效开关：系统开启「减少动态效果」时仍默认强开（可一键关闭），偏好持久化到 localStorage
  const [motionOn, setMotionOn] = useState<boolean>(() => {
    try {
      const saved = window.localStorage.getItem('opspilot.motion');
      return saved === null ? true : saved === '1';
    } catch {
      return true;
    }
  });

  useEffect(() => {
    document.documentElement.classList.toggle('ops-motion-force', motionOn);
    try {
      window.localStorage.setItem('opspilot.motion', motionOn ? '1' : '0');
    } catch {
      // ignore storage errors
    }
  }, [motionOn]);

  const notifyOnRef = useRef(notifyOn);
  useEffect(() => {
    notifyOnRef.current = notifyOn;
    void setDesktopNotifyEnabled(notifyOn);
    try {
      window.localStorage.setItem('opspilot.notify', notifyOn ? '1' : '0');
    } catch {
      // ignore storage errors
    }
  }, [notifyOn]);

  const pushNotification = useCallback((title: string, body: string) => {
    if (!notifyOnRef.current) return;
    void sendSystemNotification(title, body);
  }, []);

  // 光标聚光：指针经过面板 / 卡片时写入 --mx / --my，由 CSS 绘制极淡的跟随辉光（纯装饰，不拦截事件）
  useEffect(() => {
    if (typeof window.matchMedia === 'function' && window.matchMedia('(hover: none)').matches) return;
    let raf = 0;
    let px = 0;
    let py = 0;
    let spotEl: HTMLElement | null = null;
    const applySpot = () => {
      raf = 0;
      if (!spotEl) return;
      const rect = spotEl.getBoundingClientRect();
      spotEl.style.setProperty('--mx', `${Math.round(px - rect.left)}px`);
      spotEl.style.setProperty('--my', `${Math.round(py - rect.top)}px`);
    };
    const onPointerMove = (ev: PointerEvent) => {
      if (ev.pointerType === 'touch') return;
      const target =
        ev.target instanceof Element
          ? ev.target.closest(
              '.ops-panel, .ops-chaos-card, .ops-guard-card, .ops-guard-banner, .ops-hitl-card, .ops-evidence-card, .ops-query-bar, .ops-topo-frame',
            )
          : null;
      if (!(target instanceof HTMLElement)) return;
      spotEl = target;
      px = ev.clientX;
      py = ev.clientY;
      if (!raf) raf = window.requestAnimationFrame(applySpot);
    };
    window.addEventListener('pointermove', onPointerMove, { passive: true });
    return () => {
      window.removeEventListener('pointermove', onPointerMove);
      if (raf) window.cancelAnimationFrame(raf);
    };
  }, []);

  const eventSeqRef = useRef(3000);
  const ticketIdSeqRef = useRef(104);
  // 当前真实后端返回的工单 ID 集合：用于防止切到直连模式瞬间，演示工单 id 被拿去订阅真实 SSE 导致误判 401
  const liveTicketIdsRef = useRef<Set<number>>(new Set());
  const timersRef = useRef<number[]>([]);
  const knownTicketIdsRef = useRef<Set<number>>(new Set());
  const backendOnlineNotifiedRef = useRef(false);
  const modeRef = useRef<'live' | 'demo'>(mode);
  const liveRequestSeqRef = useRef(0);
  const livePollInFlightRef = useRef(false);
  modeRef.current = mode;

  const clearScheduledTimers = useCallback(() => {
    timersRef.current.forEach((t) => window.clearTimeout(t));
    timersRef.current = [];
  }, []);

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

  const clearStateForLiveSwitch = useCallback(() => {
    clearScheduledTimers();
    liveRequestSeqRef.current += 1;
    liveTicketIdsRef.current = new Set();
    knownTicketIdsRef.current = new Set();
    modeRef.current = 'live';
    setMode('live');
    setTickets([]);
    setEventsByTicket({});
    setActionsByTicket({});
    setSelectedTicketId(null);
    setProjects([]);
    setSelectedProjectId(null);
    setProjectStatus(null);
    setProjectDeepStatus(null);
    setLatestProjectDiagnosis(null);
    setLastScanSummary(null);
    setSimStatus(EMPTY_SIMULATOR_STATUS);
    setCacheStats(EMPTY_CACHE_STATS);
    setGovernanceStatus(EMPTY_GOVERNANCE_STATUS);
    setTicketDomainFilter('ALL');
    setTicketStatusFilter('ALL');
    setTicketSearch('');
  }, [clearScheduledTimers]);

  const refreshLiveData = useCallback(async (
    scopeOverride?: TicketDataScope,
    options?: { silent?: boolean },
  ) => {
    const reqId = ++liveRequestSeqRef.current;
    const effectiveScope = scopeOverride ?? liveTicketScope;
    const silent = Boolean(options?.silent);
    if (!silent) {
      setRefreshing(true);
    }
    try {
      const [sim, rawList, stats, gov, projList] = await Promise.all([
        liveApi.getSimulatorStatus(),
        liveApi.listTickets(effectiveScope, 30),
        liveApi.getCacheStats(),
        liveApi.getGovernanceStatus(),
        liveApi.listProjects().catch(() => null),
      ]);
      if (modeRef.current !== 'live' || reqId !== liveRequestSeqRef.current) {
        return;
      }
      const list = rawList.filter((t) => !isDemoTicketRecord(t));
      setSimStatus(sim);
      const known = knownTicketIdsRef.current;
      const handledByRustWatcher = isDesktopApp() && standaloneAvailableRef.current && !getSavedApiBaseUrl();
      if (known.size > 0 && !handledByRustWatcher) {
        const fresh = list.filter((t) => !known.has(t.id));
        if (fresh.length > 0) {
          const first = fresh[0];
          pushNotification(
            'OpsPilot · 发现新故障工单',
            `${first.ticketNo} · ${first.serviceName}（${first.severity} / ${first.faultDomain}）已进入排障队列`,
          );
        }
      }
      list.forEach((t) => known.add(t.id));
      liveTicketIdsRef.current = new Set(list.map((t) => t.id));
      setTickets(list);
      setCacheStats(stats);
      setGovernanceStatus(gov);
      if (Array.isArray(projList)) {
        setProjects(projList);
        setSelectedProjectId((prev) =>
          prev && projList.some((p) => p.id === prev) ? prev : (projList[0]?.id ?? null),
        );
      }
      setSelectedTicketId((prev) =>
        list.length === 0 ? null : prev && list.some((t) => t.id === prev) ? prev : list[0].id,
      );
    } finally {
      if (!silent && reqId === liveRequestSeqRef.current) {
        setRefreshing(false);
      }
    }
  }, [liveTicketScope, pushNotification]);

  const isStandaloneTarget = useCallback(
    () => standaloneAvailableRef.current && !getSavedApiBaseUrl(),
    [],
  );

  const applyStandaloneSession = useCallback(
    (session: { token: string; username: string; role: string }) => {
      const normalizedRole: AuthUser['role'] =
        session.role === 'VIEWER' || session.role === 'ONCALL_SRE' || session.role === 'ADMIN'
          ? session.role
          : 'ADMIN';
      const user: AuthUser = { username: session.username || 'admin', role: normalizedRole };
      setAuthToken(session.token);
      setStoredAuthUser(user);
      setAuthUser(user);
    },
    [],
  );

  const tryAutoLoginStandalone = useCallback(async (): Promise<boolean> => {
    if (!isStandaloneTarget()) return false;
    if (autoReloginInFlightRef.current) return autoReloginInFlightRef.current;
    const task = (async () => {
      try {
        const sess = await getStandaloneSession();
        if (sess?.ok && sess.token) {
          applyStandaloneSession(sess);
          return true;
        }
        return false;
      } catch {
        return false;
      } finally {
        autoReloginInFlightRef.current = null;
      }
    })();
    autoReloginInFlightRef.current = task;
    return task;
  }, [applyStandaloneSession, isStandaloneTarget]);

  const handleAuthExpired = useCallback(
    async (hintMsg: string) => {
      if (isStandaloneTarget() && Date.now() - lastAutoReloginAtRef.current > 5000) {
        lastAutoReloginAtRef.current = Date.now();
        const ok = await tryAutoLoginStandalone();
        if (ok) {
          refreshLiveData().catch(() => {});
          return;
        }
      }
      setAuthUser(null);
      setLoginHint(hintMsg);
      setLoginModalOpen(true);
      showToast('登录已过期，请重新登录');
    },
    [isStandaloneTarget, refreshLiveData, showToast, tryAutoLoginStandalone],
  );

  useEffect(() => {
    setUnauthorizedHandler(() => {
      void handleAuthExpired('登录态已过期或无权限，请重新登录');
    });
    return () => setUnauthorizedHandler(null);
  }, [handleAuthExpired]);

  const openBackendOfflineScreen = useCallback(() => {
    healthPollSeqRef.current += 1;
    setStartupStage('idle');
    setStartupStatusMsg('');
    setStartupErrorKind(null);
    setStartupErrorMsg(null);
    setStartupErrorDetail(null);
    setBackendOfflineOpen(true);
    if (isDesktopApp()) {
      getLocalBackendConfig()
        .then((cfg) => {
          if (cfg?.path) setLocalBackendDir(cfg.path);
        })
        .catch(() => {});
    }
  }, []);

  const enterLiveAfterHealthUp = useCallback(
    async (
      successToast?: string,
      prefetchedSession?: { token: string; username: string; role: string } | null,
    ) => {
      if (prefetchedSession?.token) {
        applyStandaloneSession(prefetchedSession);
      }
      if (!getAuthToken()) {
        const autoOk = await tryAutoLoginStandalone();
        if (!autoOk) {
          saveLastMode('live');
          setLoginHint('后端已连通，请先登录后切换至直连模式');
          setLoginModalOpen(true);
          return;
        }
      }
      try {
        const user = await liveApi.fetchMe();
        setAuthUser(user);
        saveLastMode('live');
        clearStateForLiveSwitch();
        await refreshLiveData('projects');
        if (successToast) showToast(successToast);
      } catch {
        clearAuthToken();
        if (isStandaloneTarget() && !prefetchedSession && (await tryAutoLoginStandalone())) {
          try {
            const user = await liveApi.fetchMe();
            setAuthUser(user);
            saveLastMode('live');
            clearStateForLiveSwitch();
            await refreshLiveData('projects');
            if (successToast) showToast(successToast);
            return;
          } catch {
            clearAuthToken();
          }
        }
        setAuthUser(null);
        saveLastMode('live');
        setLoginHint('后端已连通，请登录后进入真实项目');
        setLoginModalOpen(true);
      }
    },
    [applyStandaloneSession, clearStateForLiveSwitch, isStandaloneTarget, refreshLiveData, showToast, tryAutoLoginStandalone],
  );

  const handleStartStandaloneFlow = useCallback(async () => {
    const pollSeq = ++healthPollSeqRef.current;
    setStartupErrorKind(null);
    setStartupErrorMsg(null);
    setStartupErrorDetail(null);
    setStartupStage('locating');
    setStartupStatusMsg('正在检查自带运行组件…');
    setBackendOfflineOpen(true);

    let unlisten: (() => void) | null = null;
    try {
      unlisten = await listenLocalBackendProgress((evt) => {
        if (healthPollSeqRef.current !== pollSeq) return;
        setStartupStage(evt.stage);
        setStartupStatusMsg(evt.message || STAGE_MESSAGES[evt.stage]);
      });
      const res = await startStandaloneBackend();
      if (healthPollSeqRef.current !== pollSeq) return;
      if (!res.ok || !res.baseUrl) {
        setStartupStage('failed');
        setStartupErrorKind(res.errorKind ?? 'START_FAILED');
        setStartupErrorMsg(res.message);
        setStartupErrorDetail(res.detail);
        return;
      }
      setAdoptedApiBaseUrl(res.baseUrl);
      setBackendOnline(true);
      setStartupStage('ready');
      setStartupStatusMsg('本地服务已就绪，正在进入工作台…');
      await new Promise((resolve) => window.setTimeout(resolve, 350));
      if (healthPollSeqRef.current !== pollSeq) return;
      setBackendOfflineOpen(false);
      setStartupStage('idle');
      const prefetchedSession = res.authToken
        ? {
            token: res.authToken,
            username: res.authUsername || 'admin',
            role: res.authRole || 'ADMIN',
          }
        : null;
      await enterLiveAfterHealthUp(
        res.llmConfigured
          ? '本地服务已就绪，已自动进入工作台'
          : '本地服务已就绪（免登录已进入；未填 AI Key，排查自动用规则兜底）',
        prefetchedSession,
      );
    } catch (err) {
      if (healthPollSeqRef.current !== pollSeq) return;
      setStartupStage('failed');
      setStartupErrorKind('START_FAILED');
      setStartupErrorMsg(err instanceof Error ? err.message : '启动本地服务失败');
      setStartupErrorDetail('请重试启动，或在「设置」中查看日志文件路径。');
    } finally {
      unlisten?.();
    }
  }, [enterLiveAfterHealthUp]);

  const handleRestartStandalone = useCallback(async () => {
    const res = await restartStandaloneBackend();
    if (!res.ok || !res.baseUrl) {
      showToast(res.message || '重启本地服务失败');
      return;
    }
    setAdoptedApiBaseUrl(res.baseUrl);
    if (res.authToken) {
      applyStandaloneSession({
        token: res.authToken,
        username: res.authUsername || 'admin',
        role: res.authRole || 'ADMIN',
      });
    }
    setBackendOnline(true);
    showToast('本地服务已重启，新配置已生效');
  }, [applyStandaloneSession, showToast]);

  const handleSwitchToStandalone = useCallback(async () => {
    try {
      window.localStorage.setItem('opspilot.standalone.switch_hint_seen', '1');
    } catch {
      // ignore
    }
    setSettingsOpen(false);
    // 切换回单机时清掉原 Docker/云端令牌，避免拿旧令牌撞单机后端弹出登录框
    clearAuthToken();
    setAuthUser(null);
    lastSavedBaseRef.current = '';
    setApiBaseUrl('');
    setAdoptedApiBaseUrl('');
    saveLastMode('live');
    const st = await getStandaloneStatus();
    if (st?.available && st.running && st.baseUrl) {
      setAdoptedApiBaseUrl(st.baseUrl);
      setBackendOnline(true);
      setBackendOfflineOpen(false);
      setStartupStage('idle');
      await enterLiveAfterHealthUp('已切换到本机单机服务（免登录）');
      return;
    }
    await handleStartStandaloneFlow();
  }, [enterLiveAfterHealthUp, handleStartStandaloneFlow]);

  useEffect(() => {
    let active = true;
    let hintTimer: number | null = null;
    const maybeShowLegacyHint = (msg: string) => {
      try {
        if (window.localStorage.getItem('opspilot.standalone.switch_hint_seen') === '1') return;
        window.localStorage.setItem('opspilot.standalone.switch_hint_seen', '1');
      } catch {
        return;
      }
      hintTimer = window.setTimeout(() => {
        if (active) showToast(msg);
      }, 700);
    };
    const init = async () => {
      if (isDesktopApp()) {
        const savedBase = getSavedApiBaseUrl();
        const savedMode = getSavedLastMode();
        const st = await getStandaloneStatus();
        if (!active) return;
        if (st?.available) {
          standaloneAvailableRef.current = true;
          setStandaloneAvailable(true);
          if (!savedBase) {
            if (st.running && st.baseUrl) {
              setAdoptedApiBaseUrl(st.baseUrl);
              if (!getAuthToken() && savedMode !== 'demo') {
                await tryAutoLoginStandalone();
              }
            } else if (savedMode !== 'demo') {
              setBackendOfflineOpen(true);
              setStartupChecked(true);
              await handleStartStandaloneFlow();
              return;
            } else {
              maybeShowLegacyHint('当前为演示模式，如需免 Docker 使用真实功能，可点右上角「设置」切到「本机单机服务」');
            }
          } else {
            maybeShowLegacyHint('当前沿用原有后端地址，如需免 Docker 使用，可点右上角「设置」切到「本机单机服务」');
          }
        }
      }
      setStartupChecked(true);
      const ok = await checkBackendHealth();
      if (!active) return;
      setBackendOnline(ok);
      if (ok && !getAuthToken() && isStandaloneTarget() && getSavedLastMode() !== 'demo') {
        await tryAutoLoginStandalone();
      }
      if (ok && getAuthToken()) {
        try {
          const user = await liveApi.fetchMe();
          if (!active) return;
          setAuthUser(user);
          saveLastMode('live');
          clearStateForLiveSwitch();
          refreshLiveData('projects').catch((err) => {
            showToast(`拉取真实后端数据失败：${err instanceof Error ? err.message : String(err)}`);
          });
        } catch {
          clearAuthToken();
          if (isStandaloneTarget() && getSavedLastMode() !== 'demo' && (await tryAutoLoginStandalone())) {
            try {
              const user = await liveApi.fetchMe();
              if (!active) return;
              setAuthUser(user);
              saveLastMode('live');
              clearStateForLiveSwitch();
              refreshLiveData('projects').catch(() => {});
              return;
            } catch {
              clearAuthToken();
            }
          }
          if (active) setAuthUser(null);
        }
      } else if (!ok && shouldShowOfflineOnStartup(getSavedLastMode(), Boolean(getAuthToken()))) {
        openBackendOfflineScreen();
      }
    };
    void init();
    return () => {
      active = false;
      if (hintTimer !== null) window.clearTimeout(hintTimer);
      healthPollSeqRef.current += 1;
      clearScheduledTimers();
    };
  }, [clearScheduledTimers, clearStateForLiveSwitch, handleStartStandaloneFlow, openBackendOfflineScreen, refreshLiveData, showToast]);

  // 桌面端启动时自动检查 GitHub Releases 更新清单；离线或未发清单时静默忽略
  useEffect(() => {
    if (!isDesktopApp()) return;
    let active = true;
    const timer = window.setTimeout(() => {
      checkForUpdates(APP_VERSION, { silent: true })
        .then((info) => {
          if (!active || !info.hasUpdate) return;
          if (dismissedUpdateVersionRef.current === info.latest) return;
          setPendingUpdate(info);
          setUpdateError(null);
          setUpdateProgress(null);
          setUpdateModalOpen(true);
        })
        .catch(() => {
          // 启动静默检查失败不打扰用户（仍可在设置里手动检查）
        });
    }, 350);
    return () => {
      active = false;
      window.clearTimeout(timer);
    };
  }, []);

  // 演示模式下低频探测本地后端是否上线，首次检测到上线时提示可切换直连
  useEffect(() => {
    if (mode === 'live' || backendOfflineOpen) return;
    let active = true;
    const probe = async () => {
      if (document.hidden) return;
      const ok = await checkBackendHealth();
      if (!active) return;
      setBackendOnline((prev) => (prev === ok ? prev : ok));
      if (ok && !backendOnlineNotifiedRef.current && !getAuthToken()) {
        backendOnlineNotifiedRef.current = true;
        showToast('检测到后端服务已上线，点击右上角「直连后端」登录体验');
      }
    };
    const id = window.setInterval(() => {
      void probe();
    }, 20000);
    return () => {
      active = false;
      window.clearInterval(id);
    };
  }, [mode, backendOfflineOpen, showToast]);

  // 深链同步：视图变化写回 hash，hash 变化切视图（接入页 #/projects）
  useEffect(() => {
    const target = `#/${activeView}`;
    if (window.location.hash !== target) window.history.replaceState(null, '', target);
  }, [activeView]);
  useEffect(() => {
    const onHash = () => {
      const h = window.location.hash.replace('#/', '');
      if (h === 'command' || h === 'chaos' || h === 'resilience' || h === 'projects') setActiveView(h);
    };
    window.addEventListener('hashchange', onHash);
    return () => window.removeEventListener('hashchange', onHash);
  }, []);

  // 全局快捷键：Ctrl/⌘+K 命令面板，Alt+1~4 切换主导航
  useEffect(() => {
    const handleGlobalKey = (e: KeyboardEvent) => {
      const mod = e.ctrlKey || e.metaKey;
      if (mod && !e.altKey && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        setPaletteOpen((prev) => !prev);
        return;
      }
      if (e.altKey && !mod && !e.shiftKey) {
        const target: NavView | undefined =
          e.key === '1'
            ? 'command'
            : e.key === '2'
              ? 'chaos'
              : e.key === '3'
                ? 'resilience'
                : e.key === '4'
                  ? 'projects'
                  : undefined;
        if (target) {
          e.preventDefault();
          setActiveView(target);
        }
      }
    };
    window.addEventListener('keydown', handleGlobalKey);
    return () => window.removeEventListener('keydown', handleGlobalKey);
  }, []);

  const selectedTicketStatus =
    tickets.find((t) => t.id === selectedTicketId)?.status ?? null;
  const isSelectedTicketTerminal =
    selectedTicketStatus !== null && TERMINAL_TICKET_STATUSES.has(selectedTicketStatus);

  // Live 模式下使用 fetchEventSource 订阅 SSE（携带 Authorization: Bearer 与 Last-Event-ID 断线回放）
  useEffect(() => {
    if (mode !== 'live' || !selectedTicketId) return;
    // 刚切到直连模式时，选中项可能还是演示工单（如 101）；真实后端不存在该工单，不能拿它去订阅 SSE
    if (!liveTicketIdsRef.current.has(selectedTicketId)) return;
    const token = getAuthToken();
    if (!token) {
      setLoginHint('请先登录以接入实时排障流');
      setLoginModalOpen(true);
      return;
    }

    let cancelled = false;
    let unsubscribe: (() => void) | null = null;
    let latestEventId = 0;

    setEventsLoading(true);
    liveApi
      .getTicketEvents(selectedTicketId, 0)
      .then((history) => {
        if (cancelled) return;
        setEventsByTicket((prev) => ({ ...prev, [selectedTicketId]: history }));
        if (history.length > 0) {
          latestEventId = history[history.length - 1].id;
        }
      })
      .catch(() => {})
      .finally(() => {
        if (!cancelled) {
          setEventsLoading(false);
        }
        // 终态工单无需建立长连接
        if (cancelled || isSelectedTicketTerminal) return;

        unsubscribe = subscribeTicketSse({
          ticketId: selectedTicketId,
          token,
          lastEventId: latestEventId > 0 ? latestEventId : undefined,
          onEvent: (newEvent) => {
            if (cancelled) return;
            setEventsByTicket((prev) => {
              const list = prev[selectedTicketId] ?? [];
              if (list.some((item) => item.id === newEvent.id)) return prev;
              return { ...prev, [selectedTicketId]: [...list, newEvent] };
            });
            if (newEvent.eventType === 'hitl_card') {
              pushNotification(
                'OpsPilot · 需要你人工确认',
                `工单 #${selectedTicketId} 的高危修复动作等待你审批后执行`,
              );
            } else if (newEvent.eventType === 'rca_report') {
              pushNotification(
                'OpsPilot · 根因定位完成',
                `工单 #${selectedTicketId} 已生成根因报告，可前往查看结论`,
              );
            } else if (newEvent.eventType === 'done') {
              pushNotification(
                'OpsPilot · 排障已完成',
                `工单 #${selectedTicketId} 的自动排障流程已结束`,
              );
            }
            if (
              newEvent.eventType === 'hitl_card' ||
              newEvent.eventType === 'verify_result' ||
              newEvent.eventType === 'state_change' ||
              newEvent.eventType === 'rca_report' ||
              newEvent.eventType === 'done'
            ) {
              refreshLiveData().catch(() => {});
              refreshLiveActions(selectedTicketId);
            }
          },
          onUnauthorized: () => {
            // 只清理本次订阅所使用的令牌，避免旧的失败订阅把新登录的令牌清掉
            if (getAuthToken() !== token) return;
            clearAuthToken();
            void handleAuthExpired('实时流认证失败或已过期，请重新登录');
          },
          onDone: () => {
            refreshLiveData().catch(() => {});
            refreshLiveActions(selectedTicketId);
          },
          onError: () => {
            // 非 401 异常已在 sseClient 内部完成指数退避重试
          },
        });
      });

    refreshLiveActions(selectedTicketId);

    return () => {
      cancelled = true;
      unsubscribe?.();
    };
  }, [mode, selectedTicketId, isSelectedTicketTerminal, authUser, refreshLiveData, refreshLiveActions, pushNotification]);

  // Live 模式下定时静默刷新工单列表，并响应桌面端 Rust 巡检建单事件（新单免手动刷新即出现）
  useEffect(() => {
    if (mode !== 'live' || !authUser) return;
    const pollSilent = () => {
      if (livePollInFlightRef.current) return;
      livePollInFlightRef.current = true;
      refreshLiveData(undefined, { silent: true })
        .catch(() => {})
        .finally(() => {
          livePollInFlightRef.current = false;
        });
    };
    const intervalId = window.setInterval(pollSilent, 8000);
    let disposed = false;
    let unlisten: (() => void) | null = null;
    void listenStandaloneTicketsChanged(() => {
      if (!disposed) {
        pollSilent();
      }
    }).then((fn) => {
      if (disposed) {
        fn();
      } else {
        unlisten = fn;
      }
    });
    return () => {
      disposed = true;
      window.clearInterval(intervalId);
      unlisten?.();
    };
  }, [mode, authUser, refreshLiveData]);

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

  const resetToDemoState = useCallback(() => {
    clearScheduledTimers();
    liveRequestSeqRef.current += 1;
    liveTicketIdsRef.current = new Set();
    knownTicketIdsRef.current = new Set();
    modeRef.current = 'demo';
    setMode('demo');
    setTickets(initialDemo.tickets);
    setEventsByTicket(initialDemo.eventsByTicket);
    setActionsByTicket(initialDemo.actionsByTicket);
    setSelectedTicketId(initialDemo.tickets[0]?.id ?? null);
    setSimStatus(initialDemo.simulatorStatus);
    setCacheStats(initialDemo.cacheStats);
    setGovernanceStatus(initialDemo.governanceStatus);
    setProjects(DEMO_PROJECTS);
    setSelectedProjectId(DEMO_PROJECTS[0].id);
    setProjectStatus(DEMO_PROJECT_STATUS);
    setProjectDeepStatus(null);
    setLatestProjectDiagnosis(null);
    setLastScanSummary(null);
    setTicketDomainFilter('ALL');
    setTicketStatusFilter('ALL');
    setTicketSearch('');
  }, [clearScheduledTimers, initialDemo]);

  const handleChangeMode = async (nextMode: 'live' | 'demo') => {
    if (nextMode === 'live') {
      if (isStandaloneTarget()) {
        const st = await getStandaloneStatus();
        if (!st?.running || !st.baseUrl) {
          await handleStartStandaloneFlow();
          return;
        }
        setAdoptedApiBaseUrl(st.baseUrl);
        setBackendOnline(true);
        setBackendOfflineOpen(false);
        await enterLiveAfterHealthUp('已切换至本机单机服务（免登录）');
        return;
      }
      const ok = await checkBackendHealth();
      setBackendOnline(ok);
      if (!ok) {
        // 直连探测不通时停在已批准的「后端还没启动」样例屏，不白屏、不刷报错、不误打演示数据
        openBackendOfflineScreen();
        return;
      }
      setBackendOfflineOpen(false);
      if (!getAuthToken()) {
        saveLastMode('live');
        setLoginHint('后端已连通，请先登录后切换至直连模式');
        setLoginModalOpen(true);
        return;
      }
      saveLastMode('live');
      clearStateForLiveSwitch();
      try {
        await refreshLiveData('projects');
        showToast(`已切换至直连后端模式（${getApiBaseUrl() || '同源反代'} · 仅显示真实项目）`);
      } catch (err) {
        showToast(`拉取真实后端数据失败：${err instanceof Error ? err.message : String(err)}`);
      }
    } else {
      healthPollSeqRef.current += 1;
      saveLastMode('demo');
      setBackendOfflineOpen(false);
      setStartupStage('idle');
      resetToDemoState();
      showToast('已切换至演示模式（仅模拟样本，无需启动后端）');
    }
  };

  const handleEnterDemoFromOffline = useCallback(() => {
    healthPollSeqRef.current += 1;
    saveLastMode('demo');
    setBackendOfflineOpen(false);
    setStartupStage('idle');
    setStartupStatusMsg('');
    setStartupErrorKind(null);
    setStartupErrorMsg(null);
    setStartupErrorDetail(null);
    resetToDemoState();
    showToast('已进入演示模式（仅模拟样本，不会调用真实后端）');
  }, [resetToDemoState, showToast]);

  const handleOfflineRecheck = useCallback(async () => {
    setOfflineRechecking(true);
    try {
      const ok = await checkBackendHealth();
      setBackendOnline(ok);
      if (ok) {
        setStartupStage('ready');
        setStartupStatusMsg(STAGE_MESSAGES.ready);
        setStartupErrorKind(null);
        setStartupErrorMsg(null);
        setStartupErrorDetail(null);
        setBackendOfflineOpen(false);
        setStartupStage('idle');
        await enterLiveAfterHealthUp('后端已连通，已进入直连模式');
      } else {
        setStartupStage('idle');
        setStartupErrorKind(null);
        setStartupErrorMsg(null);
        setStartupErrorDetail(null);
        setStartupStatusMsg('刚才检测时仍未启动，可点「一键启动后端」或先看演示。');
      }
    } finally {
      setOfflineRechecking(false);
    }
  }, [enterLiveAfterHealthUp]);

  const handlePickLocalProjectDir = useCallback(async () => {
    if (!isDesktopApp()) {
      setStartupStage('failed');
      setStartupErrorKind('WEB_UNSUPPORTED');
      setStartupErrorMsg('网页版无法打开本地目录选择框。');
      setStartupErrorDetail(null);
      return;
    }
    try {
      const next = await pickLocalBackendDir();
      if (!next) return;
      setLocalBackendDir(next.path);
      if (next.valid) {
        setStartupStage('idle');
        setStartupErrorKind(null);
        setStartupErrorMsg(null);
        setStartupErrorDetail(null);
        setStartupStatusMsg('已记住项目目录，点「一键启动后端」即可启动。');
      } else {
        setStartupStage('failed');
        setStartupErrorKind('DIR_MISSING');
        setStartupErrorMsg(next.reason || '这个文件夹不是有效的 OpsPilot 项目目录。');
        setStartupErrorDetail('请重新选择包含 docker-compose.yml 的 OpsPilot 项目根目录。');
      }
    } catch (err) {
      setStartupStage('failed');
      setStartupErrorKind('DIR_MISSING');
      setStartupErrorMsg(err instanceof Error ? err.message : '选择文件夹失败。');
      setStartupErrorDetail(null);
    }
  }, []);

  const handleStartLocalBackend = useCallback(async () => {
    const pollSeq = ++healthPollSeqRef.current;
    if (!isDesktopApp()) {
      setStartupStage('failed');
      setStartupErrorKind('WEB_UNSUPPORTED');
      setStartupErrorMsg('当前为网页版，无法直接启动本机 Docker。');
      setStartupErrorDetail(null);
      return;
    }
    setStartupErrorKind(null);
    setStartupErrorMsg(null);
    setStartupErrorDetail(null);
    setStartupStage('locating');
    setStartupStatusMsg(STAGE_MESSAGES.locating);

    let unlisten: (() => void) | null = null;
    try {
      unlisten = await listenLocalBackendProgress((evt) => {
        if (healthPollSeqRef.current !== pollSeq) return;
        setStartupStage(evt.stage);
        setStartupStatusMsg(evt.message || STAGE_MESSAGES[evt.stage]);
      });
      const res = await startLocalBackend();
      if (healthPollSeqRef.current !== pollSeq) return;
      if (res.projectDir) setLocalBackendDir(res.projectDir);
      if (!res.ok) {
        setStartupStage('failed');
        setStartupErrorKind(res.errorKind ?? 'START_FAILED');
        setStartupErrorMsg(res.message);
        setStartupErrorDetail(res.detail);
        return;
      }

      setStartupStage('waiting_health');
      setStartupStatusMsg(STAGE_MESSAGES.waiting_health);
      const deadline = Date.now() + 90_000;
      while (Date.now() < deadline) {
        if (healthPollSeqRef.current !== pollSeq) return;
        const ok = await checkBackendHealth();
        if (healthPollSeqRef.current !== pollSeq) return;
        if (ok) {
          setBackendOnline(true);
          setStartupStage('ready');
          setStartupStatusMsg(STAGE_MESSAGES.ready);
          await new Promise((resolve) => window.setTimeout(resolve, 420));
          if (healthPollSeqRef.current !== pollSeq) return;
          setBackendOfflineOpen(false);
          setStartupStage('idle');
          await enterLiveAfterHealthUp('后端已启动，已进入直连工作台');
          return;
        }
        await new Promise((resolve) => window.setTimeout(resolve, 1500));
      }
      setStartupStage('failed');
      setStartupErrorKind('TIMEOUT');
      setStartupErrorMsg('服务已开始启动，但等待后端就绪超时。');
      setStartupErrorDetail('首次启动或电脑较忙时可能更久，可稍等片刻点「重新检测」。');
    } catch (err) {
      if (healthPollSeqRef.current !== pollSeq) return;
      setStartupStage('failed');
      setStartupErrorKind('START_FAILED');
      setStartupErrorMsg(err instanceof Error ? err.message : '启动过程中遇到异常。');
      setStartupErrorDetail(null);
    } finally {
      unlisten?.();
    }
  }, [enterLiveAfterHealthUp]);

  const requireRole = (
    allowed: Array<'VIEWER' | 'ONCALL_SRE' | 'ADMIN'>,
    actionLabel: string,
    forceDemo = false,
  ): boolean => {
    if (forceDemo || mode !== 'live') return true;
    if (!authUser) {
      setLoginHint(`执行「${actionLabel}」前请先登录`);
      setLoginModalOpen(true);
      return false;
    }
    if (!allowed.includes(authUser.role)) {
      showToast(`当前角色 ${authUser.role} 无权执行「${actionLabel}」`);
      return false;
    }
    return true;
  };

  const handleTriggerFault = async (domain: SimFaultDomain, forceDemo = false) => {
    if (!requireRole(['ADMIN'], `制造 ${domain} 故障`, forceDemo)) return;
    setBusyAction(domain);
    try {
      if (!forceDemo && mode === 'live') {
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

  const handleDispatchAlert = async (domain: FaultDomain, stormBurst = false, forceDemo = false) => {
    // 直连模式下 /api/alerts/ingest 需 ONCALL_SRE / ADMIN 登录态（或外部 HMAC 签名），演示模式不拦截
    if (!requireRole(['ONCALL_SRE', 'ADMIN'], '注入故障告警', forceDemo)) return;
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

      if (!forceDemo && mode === 'live') {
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
        isDemo: true,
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
            'AI 暂时不可用，已用本地规则兜底生成建议，排障不中断。';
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
          '【后续处理】已输出处置方案，工单闭环并释放去重故障特征。';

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

  // 一键完整体验剧本。forceDemo 时全程走本地演示数据，绝不调用 liveApi：
  // 向导里刚切 demo 时 setMode 尚未生效，闭包 mode 可能仍是 'live'，不能靠它判断。
  const handleRunScenario = async (scenario: 'db-hitl' | 'compound' | 'storm', forceDemo = false) => {
    if (scenario === 'db-hitl') {
      // 刚从直连切到演示时，闭包里的 tickets 仍是旧 live 列表，必须回退到演示初始数据，避免误定位旧 live 工单
      const candidateTickets = forceDemo && mode !== 'demo' ? initialDemo.tickets : tickets;
      const pendingDb = candidateTickets.find(
        (t) => t.status === 'PENDING_APPROVAL' && (!forceDemo || !liveTicketIdsRef.current.has(t.id)),
      );
      if ((forceDemo || mode === 'demo') && pendingDb) {
        setSelectedTicketId(pendingDb.id);
        showToast('已定位到待你确认的 DB 慢 SQL 工单，请直接点击右侧「批准执行并自动复查」体验闭环！');
        return;
      }
      await handleTriggerFault('DB', forceDemo);
      await handleDispatchAlert('DB', false, forceDemo);
      if (forceDemo) {
        showToast('已模拟一次故障：看 AI 排查完后，在黄色审批卡点「同意」走完流程');
      }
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
        if (!requireRole(['ONCALL_SRE', 'ADMIN'], '人工审批决策')) return;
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
    showToast('已触发熔断（OPEN）！现在回到「排障演练台」发起排障，会看到系统自动切到本地规则兜底');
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
                containerName: 'demo-postgres',
                found: true,
                status: 'exited',
                running: false,
                exitCode: 0,
                oomKilled: false,
                restartCount: 0,
                startedAt: '',
                finishedAt: '',
                diagnosisTag: 'STOPPED_NORMALLY (ExitCode 0)',
                tailLogs: ['LOG: demo database system is shut down'],
              },
              {
                containerName: 'demo-index-db',
                found: true,
                status: 'exited',
                running: false,
                exitCode: 137,
                oomKilled: true,
                restartCount: 1,
                startedAt: '',
                finishedAt: '',
                diagnosisTag: 'OOM_KILLED (ExitCode 137)',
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
    setProjectStatus(null);
    setProjectDeepStatus(null);
    try {
      const list = await liveApi.listProjects();
      if (modeRef.current !== 'live') return;
      setProjects(list);
      if (list.length > 0) {
        const nextId = selectedProjectId && list.some((p) => p.id === selectedProjectId) ? selectedProjectId : list[0].id;
        setSelectedProjectId(nextId);
        const deep = await liveApi.getProjectDeepStatus(nextId);
        if (modeRef.current !== 'live') return;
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
      projectKey: 'demo-sandbox-shop',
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
    // 演示模式不保存令牌明文：只记「是否已配置」，避免令牌滞留在前端状态里
    const { gitAccessToken, clearGitAccessToken, ...restPayload } = payload;
    const created: ProjectProfile = {
      ...restPayload,
      gitTokenConfigured: clearGitAccessToken
        ? false
        : gitAccessToken
          ? true
          : (projects.find((p) => p.id === editingId)?.gitTokenConfigured ?? false),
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

      // Demo 模式：模拟完整的多步深度取证 + 结构化 RcaVerdict 诊断结论
      const proj = projects.find((p) => p.id === projectId) ?? projects[0];
      const newId = ++ticketIdSeqRef.current;
      const ticketNo = `OPS-DEMO-PRJ-${String(newId).slice(-3)}`;
      const demoVerdict: RcaVerdict = {
        lockLevel: 'INFRA_CONTAINER',
        confidence: 'HIGH',
        primaryRootCause: {
          target: 'ragent-postgres (:5432) / neo4j (:7474)',
          summary:
            '依据服务关系归约 [EV-1] 与容器运行态 [EV-2]，一级根因锁定为底层容器 ragent-postgres（ExitCode=0 人工停机）与 neo4j（ExitCode=137 OOM 被杀）；应用日志 [EV-3] 与源码窗口 [EV-4] 证实 Ragent 主服务启动连接被拒系下游依赖离线引发。',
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
          summary: '建议调大 neo4j 内存限制后经你确认后启动 ragent-postgres 与 neo4j 容器，并由 VerifierAgent 复查翻绿。',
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
        serviceName: proj?.displayName ?? '演示商城样本',
        alertFingerprint: `manual:${proj?.projectKey ?? 'demo-sandbox-shop'}:demo`,
        activeFingerprint: null,
        faultDomain: 'DB',
        severity: 'P1',
        status: 'RESOLVED',
        diagnosisMode: 'AI',
        alertCount: 1,
        lastFiredAt: new Date().toISOString(),
        alertPayload: JSON.stringify({ summary: `${proj?.displayName ?? '演示商城样本'} 深度故障锁定`, projectKey: proj?.projectKey }),
        targetProjectId: projectId,
        rcaSummary: demoSummary,
        rcaVerdictJson: JSON.stringify(demoVerdict),
        evidenceSnapshot: JSON.stringify(demoEvidence),
        ownerNode: 'opspilot-demo',
        version: 2,
        createTime: new Date().toISOString(),
        isDemo: true,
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
            payloadJson: JSON.stringify({ thought: '启动「服务关系归约 → 容器运行态 → 4 语言根异常 → 脱敏源码窗口」深度下钻锁定流程。' }),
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
        projectKey: proj?.projectKey ?? 'demo-sandbox-shop',
        displayName: proj?.displayName ?? '演示商城样本',
        streamUrl: `/api/tickets/${newId}/stream`,
        rcaSummary: demoSummary,
        rcaVerdict: demoVerdict,
      });
      setSelectedTicketId(newId);
      setActiveView('command');
      showToast(`演示模式：已生成「${proj?.displayName ?? '项目'}」结构化诊断结论（${ticketNo}）`);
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

  const filteredTickets = useMemo(() => {
    const kw = ticketSearch.trim().toLowerCase();
    return tickets.filter((t) => {
      if (ticketDomainFilter !== 'ALL' && t.faultDomain !== ticketDomainFilter) return false;
      if (ticketStatusFilter !== 'ALL') {
        if (ticketStatusFilter === 'IN_PROGRESS') {
          if (!['PENDING', 'INVESTIGATING', 'EXECUTING', 'VERIFYING'].includes(t.status)) return false;
        } else if (ticketStatusFilter === 'FAILED_GROUP') {
          if (!['FAILED', 'EXEC_FAILED', 'MANUAL_REQUIRED', 'REJECTED', 'TIMEOUT_CLOSED'].includes(t.status)) {
            return false;
          }
        } else if (t.status !== ticketStatusFilter) {
          return false;
        }
      }
      if (kw) {
        const haystack = `${t.ticketNo} ${t.serviceName} ${t.alertFingerprint} ${t.alertPayload || ''}`.toLowerCase();
        if (!haystack.includes(kw)) return false;
      }
      return true;
    });
  }, [tickets, ticketDomainFilter, ticketStatusFilter, ticketSearch]);

  const hasActiveTicketFilter =
    ticketDomainFilter !== 'ALL' || ticketStatusFilter !== 'ALL' || ticketSearch.trim() !== '';

  const resetTicketFilters = () => {
    setTicketDomainFilter('ALL');
    setTicketStatusFilter('ALL');
    setTicketSearch('');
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

  const liveLoadingStatus = refreshing
    ? '正在刷新故障工单与平台数据'
    : projectBusy
      ? '正在探测接入项目状态'
      : '';

  const [scenarioMenuOpen, setScenarioMenuOpen] = useState(false);
  const scenarioMenuRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!scenarioMenuOpen) return;
    const handleClickOutside = (e: MouseEvent) => {
      if (scenarioMenuRef.current && !scenarioMenuRef.current.contains(e.target as Node)) {
        setScenarioMenuOpen(false);
      }
    };
    const handleKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        setScenarioMenuOpen(false);
      }
    };
    document.addEventListener('mousedown', handleClickOutside);
    document.addEventListener('keydown', handleKeyDown);
    return () => {
      document.removeEventListener('mousedown', handleClickOutside);
      document.removeEventListener('keydown', handleKeyDown);
    };
  }, [scenarioMenuOpen]);

  const DOMAIN_CHIPS = [
    { value: 'ALL', label: '全部' },
    { value: 'DB', label: 'DB' },
    { value: 'APP', label: 'APP' },
    { value: 'REDIS', label: 'Redis' },
    { value: 'MQ', label: 'MQ' },
    { value: 'UNKNOWN', label: '复合' },
  ] as const;

  const SCENARIO_ITEMS = [
    {
      key: 'db-hitl' as const,
      index: '01',
      title: '数据库卡死 + 人工确认（慢 SQL）',
      desc: 'AI 查出慢查询 → 暂停等你授权 → 自动清理并复查恢复',
    },
    {
      key: 'compound' as const,
      index: '02',
      title: '缓存 + 消息同时堵车（缓存 + 消息队列）',
      desc: '同时注入大 Key 与消息积压，验证多智能体并行分工排查',
    },
    {
      key: 'storm' as const,
      index: '03',
      title: '100 条重复报错合并（告警去重）',
      desc: '模拟 1 秒涌入 100 条告警，验证 Redis Lua 去重仅建 1 单',
    },
  ];

  const handleManualRefresh = () => {
    if (mode === 'live') {
      refreshLiveData()
        .then(() => {
          if (selectedTicketId) refreshLiveActions(selectedTicketId);
          showToast('已刷新实时数据');
        })
        .catch(() => {
          showToast('刷新实时数据失败，请检查后端连接');
        });
    } else {
      showToast('当前是演示模式，点右上角「模拟一次故障」即可直接体验');
    }
  };

  const handleExportCurrentTicket = () => {
    if (!selectedTicket) {
      showToast('当前没有可导出的工单');
      return;
    }
    exportTicketReport(selectedTicket, selectedEvents, selectedActions);
    showToast(`已导出工单 ${selectedTicket.ticketNo} 的排障报告 (Markdown)`);
  };

  const handleToggleNotify = async (enabled: boolean) => {
    if (!enabled) {
      setNotifyOn(false);
      showToast('已关闭系统通知');
      return;
    }
    const granted = await requestNotificationPermission();
    if (!granted) {
      setNotifyOn(false);
      showToast('系统未授予通知权限，已保持关闭');
      return;
    }
    setNotifyOn(true);
    showToast('已开启系统通知：等你确认、诊断结论与新工单会提醒你');
  };

  const handleOpenUpdateModal = useCallback((info: UpdateInfo) => {
    setSettingsOpen(false);
    setPendingUpdate(info);
    setUpdateError(null);
    setUpdateProgress(null);
    setUpdateModalOpen(true);
  }, []);

  const handleDismissUpdate = useCallback(() => {
    if (updateInstalling) return;
    if (pendingUpdate?.latest) {
      dismissedUpdateVersionRef.current = pendingUpdate.latest;
    }
    setUpdateModalOpen(false);
    setUpdateError(null);
    setUpdateProgress(null);
    void clearPendingUpdate();
  }, [pendingUpdate, updateInstalling]);

  const handleInstallPendingUpdate = useCallback(async () => {
    if (!pendingUpdate || updateInstalling) return;
    setUpdateInstalling(true);
    setUpdateError(null);
    setUpdateProgress({ phase: 'downloading', downloadedBytes: 0, totalBytes: null, percent: 0 });
    try {
      await installUpdate(pendingUpdate, setUpdateProgress);
    } catch (err) {
      setUpdateError(err instanceof Error ? err.message : String(err));
      setUpdateInstalling(false);
      setUpdateProgress(null);
    }
  }, [pendingUpdate, updateInstalling]);

  const handleQuickCheckUpdate = async () => {
    try {
      const info = await checkForUpdates(APP_VERSION);
      if (info.hasUpdate) {
        handleOpenUpdateModal(info);
      } else {
        showToast(`当前已是最新版本 v${APP_VERSION}`);
      }
    } catch (err) {
      showToast(`检查更新失败：${err instanceof Error ? err.message : String(err)}`);
    }
  };

  const handleSelectTicketByNo = useCallback(
    async (ticketNo: string) => {
      if (mode === 'live' && ticketNo.toUpperCase().startsWith('OPS-DEMO-')) {
        showToast('直连模式下已隔离演示工单，请切回演示模式查看');
        return;
      }
      const existing = tickets.find((t) => t.ticketNo === ticketNo);
      if (existing) {
        setSelectedTicketId(existing.id);
        setActiveView('command');
        return;
      }
      if (mode === 'live') {
        try {
          const fetched = await liveApi.getTicket(ticketNo);
          liveTicketIdsRef.current.add(fetched.id);
          setTickets((prev) =>
            prev.some((t) => t.id === fetched.id) ? prev : [fetched, ...prev],
          );
          setSelectedTicketId(fetched.id);
          setActiveView('command');
          return;
        } catch (err) {
          showToast(`打开工单 ${ticketNo} 失败：${err instanceof Error ? err.message : String(err)}`);
          return;
        }
      }
      showToast(`未在当前演示队列找到工单 ${ticketNo}`);
    },
    [tickets, mode, showToast],
  );

  const handleLogout = () => {
    liveApi.logout();
    saveLastMode('demo');
    setAuthUser(null);
    resetToDemoState();
    showToast('已退出登录并切回演示模式');
  };

  const paletteCommands: CommandPaletteItem[] = [
    // 页面导航
    {
      id: 'nav:command',
      group: '页面导航',
      title: '智能排障台',
      hint: '工单队列 · 诊断结论 · 等你确认',
      keywords: 'command 排障 工单 根因 控制台',
      icon: <Terminal size={14} aria-hidden="true" />,
      onSelect: () => setActiveView('command'),
    },
    {
      id: 'nav:chaos',
      group: '页面导航',
      title: '故障模拟实验室',
      hint: 'DB / APP / Redis / MQ',
      keywords: 'chaos 故障 模拟 实验室 注入',
      icon: <Flame size={14} aria-hidden="true" />,
      onSelect: () => setActiveView('chaos'),
    },
    {
      id: 'nav:resilience',
      group: '页面导航',
      title: '系统安全防护',
      hint: '熔断 · 限流 · 缓存防穿透',
      keywords: 'resilience 熔断 限流 缓存 防护 安全',
      icon: <Radar size={14} aria-hidden="true" />,
      onSelect: () => setActiveView('resilience'),
    },
    {
      id: 'nav:projects',
      group: '页面导航',
      title: '项目接入与通知',
      hint: '服务关系图 · 日志变更 · 群审批',
      keywords: 'projects 项目 监控 服务关系图 接入 飞书 钉钉 通知 mcp',
      icon: <Link2 size={14} aria-hidden="true" />,
      onSelect: () => setActiveView('projects'),
    },
    {
      id: 'action:guide',
      group: '常用操作',
      title: '打开使用说明（功能功效与新手指南）',
      hint: '4 步闭环 · 账号权限 · 常见问题',
      keywords: 'guide help manual docs 使用说明 帮助 文档 教程',
      icon: <BookOpen size={14} aria-hidden="true" />,
      onSelect: () => setGuideOpen(true),
    },
    // 运行模式
    {
      id: 'mode:demo',
      group: '运行模式',
      title: '切换到演示模式',
      hint: mode === 'demo' ? '当前已是演示模式' : '无需后端即可体验',
      keywords: 'demo 演示 离线 沙盒',
      icon: <Sparkles size={14} aria-hidden="true" />,
      disabled: mode === 'demo',
      onSelect: () => {
        void handleChangeMode('demo');
      },
    },
    {
      id: 'mode:live',
      group: '运行模式',
      title: '切换到直连后端',
      hint: mode === 'live' ? '当前已直连后端' : '需先启动本地后端并登录',
      keywords: 'live 直连 后端 实时 真实',
      icon: <Wifi size={14} aria-hidden="true" />,
      disabled: mode === 'live',
      onSelect: () => {
        void handleChangeMode('live');
      },
    },
    // 常用操作
    {
      id: 'action:refresh',
      group: '常用操作',
      title: '刷新数据',
      hint: mode === 'live' ? '重新拉取工单与遥测' : '演示模式提示',
      keywords: 'refresh reload 刷新 同步 重载',
      icon: <RefreshCw size={14} aria-hidden="true" />,
      onSelect: handleManualRefresh,
    },
    {
      id: 'action:export',
      group: '常用操作',
      title: '导出当前工单排障报告',
      hint: selectedTicket ? `${selectedTicket.ticketNo} · Markdown` : '当前未选中工单',
      keywords: 'export report download 导出 报告 markdown 下载',
      icon: <Download size={14} aria-hidden="true" />,
      disabled: !selectedTicket,
      onSelect: handleExportCurrentTicket,
    },
    {
      id: 'action:notify',
      group: '常用操作',
      title: notifyOn ? '关闭系统通知' : '开启系统通知',
      hint: '等你确认 / 诊断结论 / 新工单提醒',
      keywords: 'notification notify 通知 提醒 桌面 系统',
      icon: <Bell size={14} aria-hidden="true" />,
      onSelect: () => {
        void handleToggleNotify(!notifyOn);
      },
    },
    {
      id: 'action:motion',
      group: '常用操作',
      title: motionOn ? '关闭界面动效' : '开启界面动效',
      hint: '动效总开关',
      keywords: 'motion animation 动效 动画 关闭 开启',
      icon: <Zap size={14} aria-hidden="true" />,
      onSelect: () => setMotionOn((prev) => !prev),
    },
    // 设置与关于
    {
      id: 'settings:open',
      group: '设置与关于',
      title: '打开设置 · 后端连接',
      hint: 'Base URL / 通知 / 更新 / 快捷键',
      keywords: 'settings config 设置 配置 后端 连接',
      icon: <Settings size={14} aria-hidden="true" />,
      onSelect: () => setSettingsOpen(true),
    },
    {
      id: 'auth:login',
      group: '设置与关于',
      title: authUser ? `退出登录（${authUser.username} · ${authUser.role}）` : '登录直连后端',
      hint: authUser ? '退出并切回演示模式' : '使用 JWT 登录',
      keywords: 'login logout auth 登录 退出 账号 认证',
      icon: authUser ? <LogOut size={14} aria-hidden="true" /> : <LogIn size={14} aria-hidden="true" />,
      onSelect: () => {
        if (authUser) {
          handleLogout();
        } else {
          setLoginHint(null);
          setLoginModalOpen(true);
        }
      },
    },
    {
      id: 'about:update',
      group: '设置与关于',
      title: '检查更新',
      hint: `当前 v${APP_VERSION}`,
      keywords: 'update upgrade version 更新 升级 版本',
      icon: <RefreshCw size={14} aria-hidden="true" />,
      onSelect: () => {
        void handleQuickCheckUpdate();
      },
    },
    {
      id: 'about:github',
      group: '设置与关于',
      title: '打开 GitHub 仓库',
      hint: 'github.com/lxxyyy29/ops-pilot',
      keywords: 'github repo 仓库 开源 star 源码',
      icon: <Github size={14} aria-hidden="true" />,
      onSelect: () => {
        void openExternalUrl(REPO_URL);
      },
    },
  ];

  if (selectedTicket && selectedTicket.status === 'PENDING_APPROVAL') {
    paletteCommands.push({
      id: 'action:approve',
      group: '常用操作',
      title: `处理待确认审批：${selectedTicket.ticketNo}`,
      hint: '高危修复动作等你确认',
      keywords: 'approve hitl 审批 确认 待确认',
      icon: <Bell size={14} aria-hidden="true" />,
      onSelect: () => setActiveView('command'),
    });
  }

  tickets.slice(0, 12).forEach((ticket) => {
    paletteCommands.push({
      id: `ticket:${ticket.id}`,
      group: '工单快速跳转',
      title: `${ticket.ticketNo} · ${ticket.serviceName}`,
      hint: `${ticket.status} · ${ticket.faultDomain} · ${ticket.severity}`,
      keywords: `ticket 工单 ${ticket.ticketNo} ${ticket.serviceName} ${ticket.faultDomain}`,
      icon: <Terminal size={14} aria-hidden="true" />,
      onSelect: () => {
        setSelectedTicketId(ticket.id);
        setActiveView('command');
      },
    });
  });

  return (
    <div className={`ops-shell ${activeView === 'command' ? 'ops-shell-cockpit' : ''}`}>
      <p className="sr-only" role="status" aria-live="polite">
        {liveLoadingStatus}
      </p>

      <aside className="ops-sidebar scroller" aria-label="主功能导航">
        <div className="ops-brand">
          <div className="ops-brand-mark" aria-hidden="true">
            <svg width="16" height="16" viewBox="0 0 18 18" fill="none">
              <circle cx="9" cy="9" r="7" stroke="currentColor" strokeWidth="1.2" strokeOpacity="0.4" />
              <circle cx="9" cy="9" r="4" stroke="currentColor" strokeWidth="1.1" strokeOpacity="0.65" />
              <circle cx="9" cy="9" r="1.8" fill="currentColor" />
              <path d="M9 2V5M16 9H13" stroke="currentColor" strokeWidth="1.3" strokeLinecap="round" />
            </svg>
          </div>
          <div className="min-w-0">
            <div className="ops-brand-name">OpsPilot</div>
            <div className="ops-brand-sub">AIOps Control Deck</div>
          </div>
        </div>

        <div
          className={`hidden lg:flex mx-1 mb-1 px-2.5 py-1.5 rounded-[8px] border text-[11px] items-center gap-1.5 ${
            mode === 'demo'
              ? 'border-[rgba(245,165,36,0.34)] bg-[rgba(245,165,36,0.08)] text-amber'
              : 'border-[rgba(63,207,142,0.30)] bg-[rgba(63,207,142,0.08)] text-mint'
          }`}
          data-testid="sidebar-mode-badge"
        >
          <span
            className={`ops-dot ${mode === 'demo' ? 'ops-dot-amber' : 'ops-dot-mint'} !w-1.5 !h-1.5 shrink-0`}
            aria-hidden="true"
          />
          <span className="truncate font-medium">
            {mode === 'demo' ? '演示沙盒 · 仅模拟数据' : '直连后端 · 仅真实项目'}
          </span>
        </div>

        <nav className="ops-nav-list" aria-label="页面切换">
          <button
            type="button"
            className={`ops-nav-item ${activeView === 'command' ? 'active' : ''}`}
            aria-current={activeView === 'command' ? 'page' : undefined}
            aria-label="智能排障台"
            data-testid="nav-command"
            onClick={() => setActiveView('command')}
          >
            <div className="ops-nav-desktop-row flex items-center justify-between gap-2 w-full">
              <span className="inline-flex items-center gap-2 min-w-0">
                <Terminal size={16} className="ops-nav-icon" aria-hidden="true" />
                <span className="ops-nav-title truncate">智能排障台</span>
              </span>
              {pendingApprovalCount > 0 && (
                <span className="inline-flex items-center gap-1.5 ops-mono text-[11px] text-amber shrink-0">
                  <span className="ops-dot ops-dot-amber !w-1.5 !h-1.5" aria-hidden="true" />
                  <span>{pendingApprovalCount}</span>
                </span>
              )}
            </div>
            <span className="ops-nav-desc">
              {mode === 'demo' ? '演示工单 · 体验 AI 排查闭环' : '真实项目工单 · 已隔离演示数据'}
            </span>
            <Terminal size={18} className="ops-nav-icon ops-nav-dock-icon" aria-hidden="true" />
            <span className="ops-nav-short-label">排障台</span>
            {pendingApprovalCount > 0 && (
              <span className="ops-nav-dock-dot bg-amber" aria-hidden="true" />
            )}
          </button>

          <button
            type="button"
            className={`ops-nav-item ${activeView === 'chaos' ? 'active' : ''}`}
            aria-current={activeView === 'chaos' ? 'page' : undefined}
            aria-label="故障模拟实验室"
            data-testid="nav-chaos"
            onClick={() => setActiveView('chaos')}
          >
            <div className="ops-nav-desktop-row flex items-center justify-between gap-2 w-full">
              <span className="inline-flex items-center gap-2 min-w-0">
                <Flame size={16} className="ops-nav-icon" aria-hidden="true" />
                <span className="ops-nav-title truncate">故障模拟实验室</span>
              </span>
              {activeFaultCount > 0 ? (
                <span className="inline-flex items-center gap-1.5 ops-mono text-[11px] text-flame shrink-0">
                  <span className="ops-dot ops-dot-flame !w-1.5 !h-1.5" aria-hidden="true" />
                  <span>{activeFaultCount}</span>
                </span>
              ) : mode === 'live' ? (
                <span className="ops-mono text-[10px] text-ink-4 shrink-0">演练</span>
              ) : null}
            </div>
            <span className="ops-nav-desc">
              {mode === 'demo' ? '安全制造 4 类模拟故障演练' : '隔离演练靶场（不影响线上）'}
            </span>
            <Flame size={18} className="ops-nav-icon ops-nav-dock-icon" aria-hidden="true" />
            <span className="ops-nav-short-label">模拟室</span>
            {activeFaultCount > 0 && (
              <span className="ops-nav-dock-dot bg-flame" aria-hidden="true" />
            )}
          </button>

          <button
            type="button"
            className={`ops-nav-item ${activeView === 'resilience' ? 'active' : ''}`}
            aria-current={activeView === 'resilience' ? 'page' : undefined}
            aria-label="系统安全防护"
            data-testid="nav-resilience"
            onClick={() => setActiveView('resilience')}
          >
            <div className="ops-nav-desktop-row flex items-center justify-between gap-2 w-full">
              <span className="inline-flex items-center gap-2 min-w-0">
                <Radar size={16} className="ops-nav-icon" aria-hidden="true" />
                <span className="ops-nav-title truncate">系统安全防护</span>
              </span>
              {governanceStatus.circuitBreaker.state !== 'CLOSED' ? (
                <span className="inline-flex items-center gap-1 ops-mono text-[10.5px] text-flame shrink-0">
                  <span className="ops-dot ops-dot-flame !w-1.5 !h-1.5" aria-hidden="true" />
                  <span>OPEN</span>
                </span>
              ) : (
                <span className="ops-dot ops-dot-mint !w-1.5 !h-1.5 shrink-0 opacity-70" aria-hidden="true" />
              )}
            </div>
            <span className="ops-nav-desc">防 AI 卡死 · 防消息堵死 · 防刷库</span>
            <Radar size={18} className="ops-nav-icon ops-nav-dock-icon" aria-hidden="true" />
            <span className="ops-nav-short-label">安全防护</span>
            {governanceStatus.circuitBreaker.state !== 'CLOSED' && (
              <span className="ops-nav-dock-dot bg-flame" aria-hidden="true" />
            )}
          </button>

          <button
            type="button"
            className={`ops-nav-item ${activeView === 'projects' ? 'active' : ''}`}
            aria-current={activeView === 'projects' ? 'page' : undefined}
            aria-label="项目接入与通知"
            data-testid="nav-projects"
            onClick={() => setActiveView('projects')}
          >
            <div className="ops-nav-desktop-row flex items-center justify-between gap-2 w-full">
              <span className="inline-flex items-center gap-2 min-w-0">
                <Link2 size={16} className="ops-nav-icon" aria-hidden="true" />
                <span className="ops-nav-title truncate">项目接入与通知</span>
              </span>
              {mode === 'live' ? (
                projectStatus ? (
                  <span
                    className={`ops-mono text-[11px] shrink-0 ${
                      projectStatus.overallStatus === 'HEALTHY' ? 'text-mint' : 'text-amber'
                    }`}
                  >
                    {projectStatus.upCount}/{projectStatus.totalCount}
                  </span>
                ) : projects.length > 0 ? (
                  <span className="ops-mono text-[11px] text-mint shrink-0" data-testid="sidebar-projects-badge">
                    {projects.length} 项
                  </span>
                ) : null
              ) : (
                <span className="ops-mono text-[10px] text-amber shrink-0" data-testid="sidebar-projects-badge">
                  示例
                </span>
              )}
            </div>
            <span className="ops-nav-desc">
              {mode === 'demo' ? '只读走查接入流程与通知示例' : '管理真实接入项目、信号与审批'}
            </span>
            <Link2 size={18} className="ops-nav-icon ops-nav-dock-icon" aria-hidden="true" />
            <span className="ops-nav-short-label">接入通知</span>
            {projectStatus && projectStatus.overallStatus !== 'HEALTHY' && (
              <span className="ops-nav-dock-dot bg-amber" aria-hidden="true" />
            )}
          </button>
        </nav>

        <div className="ops-sidebar-footer">
          <details className="ops-disclosure">
            <summary>后台组件（一般不用管）</summary>
            <div className="ops-disclosure-body ops-mono text-[11px] text-ink-3 flex flex-col gap-1">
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
        refreshing={refreshing}
        motionOn={motionOn}
        authUser={authUser}
        onOpenLogin={() => {
          setLoginHint(null);
          setLoginModalOpen(true);
        }}
        onOpenSettings={() => setSettingsOpen(true)}
        onOpenGuide={() => setGuideOpen(true)}
        onOpenOnboarding={() => setOnboardingOpen(true)}
        onOpenPalette={() => setPaletteOpen(true)}
        onLogout={handleLogout}
        onToggleMotion={() => setMotionOn((prev) => !prev)}
        onChangeMode={handleChangeMode}
        onRefresh={handleManualRefresh}
      />

      <main className="ops-workspace">
        {activeView === 'command' && (
          <div key="command" className="ops-view-enter ops-stagger ops-command-view flex flex-col gap-3.5 min-w-0">
            <PageHeader
              eyebrow={mode === 'demo' ? '01 / DEMO SANDBOX' : '01 / LIVE COMMAND'}
              title={mode === 'demo' ? '智能排障台（演示模式）' : '智能排障台（直连后端）'}
              lead={
                mode === 'demo'
                  ? '当前为离线演示沙盒，仅展示模拟工单与排查流程；切到「直连后端」即可查看真实项目。'
                  : '已直连真实后端，仅展示真实接入项目的工单、统计与根因结论，已彻底隔离演示样本。'
              }
              action={
                mode === 'live' ? (
                  <div className="flex items-center gap-2 shrink-0 flex-wrap">
                    <button
                      type="button"
                      className="ops-btn-ghost"
                      disabled={refreshing}
                      onClick={handleManualRefresh}
                    >
                      <RefreshCw size={14} className={refreshing ? 'motion-safe:animate-spin' : ''} aria-hidden="true" />
                      <span>刷新真实工单</span>
                    </button>
                    <button
                      type="button"
                      className="ops-btn-volt"
                      onClick={() => setActiveView('projects')}
                    >
                      <Link2 size={14} aria-hidden="true" />
                      <span>查看接入项目</span>
                    </button>
                  </div>
                ) : (
                  <div className="relative" ref={scenarioMenuRef}>
                  <button
                    type="button"
                    className="ops-btn-volt"
                    disabled={busyAction !== null}
                    aria-haspopup="menu"
                    aria-expanded={scenarioMenuOpen}
                    onClick={() => setScenarioMenuOpen((prev) => !prev)}
                  >
                    <span>模拟一次故障</span>
                    <ChevronDown
                      size={14}
                      className={`transition-transform duration-200 ${scenarioMenuOpen ? 'rotate-180' : ''}`}
                      aria-hidden="true"
                    />
                  </button>
                  {scenarioMenuOpen && (
                    <div
                      className="ops-scenario-menu absolute right-0 top-[calc(100%+8px)] z-40"
                      role="menu"
                      aria-label="演示故障场景列表"
                    >
                      {SCENARIO_ITEMS.map((item) => (
                        <button
                          key={item.key}
                          type="button"
                          role="menuitem"
                          className="ops-scenario-option"
                          disabled={busyAction !== null}
                          onClick={() => {
                            setScenarioMenuOpen(false);
                            handleRunScenario(item.key);
                          }}
                        >
                          <span className="ops-scenario-num">{item.index}</span>
                          <div className="flex flex-col gap-0.5 min-w-0 flex-1">
                            <span className="text-[13px] font-semibold text-ink-1 leading-snug">
                              {item.title}
                            </span>
                            <span className="text-[11.5px] text-ink-3 leading-relaxed">
                              {item.desc}
                            </span>
                          </div>
                          <ArrowRight size={14} className="text-ink-4 mt-0.5 shrink-0" aria-hidden="true" />
                        </button>
                      ))}
                    </div>
                  )}
                  </div>
                )
              }
            />

            {/* 48px 紧凑查询条 */}
            <section className="ops-query-bar" aria-label="故障工单筛选区">
              <div className="ops-chip-group" role="group" aria-label="故障域筛选">
                {DOMAIN_CHIPS.map((chip) => {
                  const active = ticketDomainFilter === chip.value;
                  return (
                    <button
                      key={chip.value}
                      type="button"
                      className={`ops-chip ${active ? 'active' : ''}`}
                      aria-pressed={active}
                      onClick={() => setTicketDomainFilter(chip.value)}
                    >
                      {chip.label}
                    </button>
                  );
                })}
              </div>

              <span className="ops-query-divider hidden lg:inline-block" aria-hidden="true" />

              <Select
                id="cmd-filter-status"
                aria-label="工单状态筛选"
                className="w-full sm:w-[172px]"
                value={ticketStatusFilter}
                onChange={setTicketStatusFilter}
                options={[
                  { value: 'ALL', label: '全部状态' },
                  { value: 'PENDING_APPROVAL', label: '等你确认' },
                  { value: 'IN_PROGRESS', label: '排查 / 修复中' },
                  { value: 'RESOLVED', label: '已解决' },
                  { value: 'DEGRADED_DONE', label: '规则兜底完成' },
                  { value: 'FAILED_GROUP', label: '需人工处理 / 关闭' },
                ]}
              />

              <Input
                id="cmd-filter-keyword"
                aria-label="关键词搜索"
                allowClear
                className="flex-1 min-w-[160px]"
                prefix={<Search size={13} className="text-ink-3" aria-hidden="true" />}
                placeholder="搜索编号、服务名或异常摘要"
                value={ticketSearch}
                onChange={(e) => setTicketSearch(e.target.value)}
              />

              {mode === 'live' && (
                <Select
                  id="cmd-filter-scope"
                  aria-label="真实数据范围"
                  className="w-full sm:w-[146px]"
                  value={liveTicketScope}
                  onChange={(nextScope: TicketDataScope) => {
                    setLiveTicketScope(nextScope);
                    refreshLiveData(nextScope).catch((err) => {
                      showToast(`切换数据范围失败：${err instanceof Error ? err.message : String(err)}`);
                    });
                  }}
                  options={[
                    { value: 'projects', label: '仅已接入项目' },
                    { value: 'real', label: '含未归属告警' },
                  ]}
                />
              )}

              <div className="flex items-center gap-1 ml-auto shrink-0">
                <button
                  type="button"
                  className="ops-btn-text !min-h-[32px]"
                  disabled={!hasActiveTicketFilter}
                  onClick={resetTicketFilters}
                >
                  重置
                </button>
                {mode === 'demo' && (
                  <button
                    type="button"
                    className="ops-btn-text !min-h-[32px]"
                    disabled={busyAction !== null}
                    onClick={() => handleRecoverFault('ALL')}
                  >
                    <RotateCcw size={13} aria-hidden="true" />
                    <span>恢复模拟故障</span>
                  </button>
                )}
              </div>
            </section>

            {/* 首屏核心驾驶舱：左队列 + 右事故现场 */}
            <div className="ops-command-grid">
              <TicketQueuePanel
                tickets={filteredTickets}
                totalCount={tickets.length}
                selectedTicketId={selectedTicketId}
                mode={mode}
                liveScope={liveTicketScope}
                loading={refreshing && tickets.length === 0}
                hasActiveFilter={hasActiveTicketFilter}
                onSelectTicket={setSelectedTicketId}
                onResetFilters={resetTicketFilters}
                onSimulateFault={() => void handleRunScenario('db-hitl')}
                onGoProjects={() => setActiveView('projects')}
              />

              <AgentTimelineStage
                ticket={selectedTicket}
                events={selectedEvents}
                actions={selectedActions}
                allTickets={tickets}
                mode={mode}
                userRole={authUser?.role ?? null}
                isLiveTicket={mode === 'live' && selectedTicketId !== null && liveTicketIdsRef.current.has(selectedTicketId)}
                loading={eventsLoading}
                replaying={replaying}
                hitlBusy={hitlBusy}
                onSimulateDisconnectReplay={handleSimulateDisconnectReplay}
                onSelectTicketNo={(no) => void handleSelectTicketByNo(no)}
                onHitlDecision={handleHitlDecision}
              />
            </div>
          </div>
        )}

        {activeView === 'chaos' && (
          <div key="chaos" className="ops-view-enter min-w-0">
            <ChaosLabView
              simStatus={simStatus}
              busyAction={busyAction}
              onTriggerFault={handleTriggerFault}
              onRecoverFault={handleRecoverFault}
              onJumpToInvestigate={handleJumpToInvestigate}
            />
          </div>
        )}

        {activeView === 'resilience' && (
          <div key="resilience" className="ops-view-enter min-w-0">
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
          </div>
        )}

        {activeView === 'projects' && (
          <div key="projects" className="ops-view-enter min-w-0">
            <ProjectAccessView
              mode={mode}
              authUser={authUser}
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
              onDiscoverLocal={() => liveApi.discoverLocalProjects()}
              onProbeProjectUrl={(url) => liveApi.probeProjectUrl(url)}
              onSwitchToLive={() => void handleChangeMode('live')}
              onSaveProject={handleSaveProject}
              onDeleteProject={handleDeleteProject}
              onReadSourceSnippet={handleReadProjectSource}
              onDiagnoseProject={handleDiagnoseProject}
              autoOpenCreateSignal={autoOpenProjectCreateSeq}
              autoOpenRequest={autoOpenProjectRequest}
              onOpenTicket={(tid) => {
                setSelectedTicketId(tid);
                setActiveView('command');
              }}
            />
          </div>
        )}
      </main>

      <UserGuideModal
        open={guideOpen}
        mode={mode}
        onClose={() => setGuideOpen(false)}
        onJumpToView={(view) => setActiveView(view)}
        onOpenOnboarding={() => setOnboardingOpen(true)}
        onOpenSettings={() => setSettingsOpen(true)}
      />

      <OnboardingWizardModal
        open={startupChecked && onboardingOpen && !updateModalOpen && !backendOfflineOpen}
        mode={mode}
        isStandalone={standaloneAvailable}
        authUser={authUser}
        onClose={() => setOnboardingOpen(false)}
        onOpenGuide={() => setGuideOpen(true)}
        onJumpToView={(view) => setActiveView(view)}
        onSwitchMode={(nextMode) => handleChangeMode(nextMode)}
        onShowToast={showToast}
        onRunDemo={() => void handleRunScenario('db-hitl', true)}
        onOpenProjectOnboarding={(opts) => {
          setActiveView('projects');
          setAutoOpenProjectCreateSeq((s) => {
            const next = s + 1;
            setAutoOpenProjectRequest({
              seq: next,
              tab: opts?.tab ?? 'probe',
              initialUrl: opts?.initialUrl,
            });
            return next;
          });
        }}
      />

      <SettingsModal
        open={settingsOpen}
        onCancel={() => setSettingsOpen(false)}
        notifyOn={notifyOn}
        onToggleNotify={handleToggleNotify}
        onShowToast={showToast}
        onOpenUpdateModal={handleOpenUpdateModal}
        isAdmin={authUser?.role === 'ADMIN'}
        onRestartStandalone={standaloneAvailable ? handleRestartStandalone : undefined}
        onSwitchToStandalone={standaloneAvailable ? handleSwitchToStandalone : undefined}
        onSaved={async (savedBase, online) => {
          setSettingsOpen(false);
          setBackendOnline(online);
          const nextSaved = getSavedApiBaseUrl();
          if (nextSaved !== lastSavedBaseRef.current) {
            lastSavedBaseRef.current = nextSaved;
            clearAuthToken();
            setAuthUser(null);
          }
          if (online) {
            setBackendOfflineOpen(false);
            setStartupStage('idle');
            showToast(savedBase ? `已切换后端地址：${savedBase}` : '已切换为同源反代模式');
            if (getAuthToken() || isStandaloneTarget()) {
              await enterLiveAfterHealthUp();
            } else {
              saveLastMode('live');
              setLoginHint('后端已连通，请登录后切换至直连模式');
              setLoginModalOpen(true);
            }
          } else {
            showToast('地址已保存，但当前无法连通，保持演示模式');
          }
        }}
      />

      <LoginModal
        open={loginModalOpen}
        hint={loginHint}
        onCancel={() => {
          setLoginModalOpen(false);
          setLoginHint(null);
          if (!authUser) {
            setMode('demo');
          }
        }}
        onSuccess={async (user) => {
          lastSavedBaseRef.current = getSavedApiBaseUrl();
          setAuthUser(user);
          saveLastMode('live');
          setBackendOfflineOpen(false);
          setLoginModalOpen(false);
          setLoginHint(null);
          setBackendOnline(true);
          clearStateForLiveSwitch();
          try {
            await refreshLiveData('projects');
            showToast(`已登录 ${user.username}（${user.role}）并切换至直连模式（仅真实项目）`);
          } catch (err) {
            showToast(`已登录，但拉取真实后端数据失败：${err instanceof Error ? err.message : String(err)}`);
          }
        }}
      />

      <UpdateModal
        open={updateModalOpen}
        updateInfo={pendingUpdate}
        installing={updateInstalling}
        progress={updateProgress}
        error={updateError}
        onDismiss={handleDismissUpdate}
        onInstall={() => {
          void handleInstallPendingUpdate();
        }}
      />

      {backendOfflineOpen && (
        <BackendOfflineScreen
          stage={startupStage}
          statusMessage={startupStatusMsg}
          errorKind={startupErrorKind}
          errorMessage={startupErrorMsg}
          errorDetail={startupErrorDetail}
          rechecking={offlineRechecking}
          isDesktop={isDesktopApp()}
          isStandalone={standaloneAvailable}
          projectDirPath={localBackendDir}
          onStartBackend={() => {
            if (standaloneAvailable) {
              void handleStartStandaloneFlow();
            } else {
              void handleStartLocalBackend();
            }
          }}
          onPickProjectDir={() => {
            void handlePickLocalProjectDir();
          }}
          onRecheck={() => {
            void handleOfflineRecheck();
          }}
          onEnterDemo={handleEnterDemoFromOffline}
          onOpenSettings={() => setSettingsOpen(true)}
        />
      )}

      <CommandPalette
        open={paletteOpen}
        items={paletteCommands}
        onClose={() => setPaletteOpen(false)}
      />

      {toast && (
        <div className="ops-toast" role="status" aria-live="polite">
          <span className="ops-dot ops-dot-volt" aria-hidden="true" />
          <span>{toast}</span>
        </div>
      )}
    </div>
  );
}
