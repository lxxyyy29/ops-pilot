export type FaultDomain = 'DB' | 'REDIS' | 'MQ' | 'APP' | 'UNKNOWN';
export type SimFaultDomain = 'DB' | 'APP' | 'REDIS' | 'MQ';
export type Severity = 'P0' | 'P1' | 'P2';
export type TicketStatus =
  | 'PENDING'
  | 'INVESTIGATING'
  | 'PENDING_APPROVAL'
  | 'EXECUTING'
  | 'VERIFYING'
  | 'RESOLVED'
  | 'DEGRADED_DONE'
  | 'REJECTED'
  | 'TIMEOUT_CLOSED'
  | 'FAILED'
  | 'EXEC_FAILED'
  | 'MANUAL_REQUIRED';

export interface OpsTicket {
  id: number;
  ticketNo: string;
  serviceName: string;
  alertFingerprint: string;
  activeFingerprint: string | null;
  faultDomain: FaultDomain;
  severity: Severity;
  status: TicketStatus;
  diagnosisMode: 'AI' | 'RULE_DEGRADED';
  alertCount: number;
  lastFiredAt: string;
  alertPayload: string;
  targetProjectId?: number | null;
  rcaSummary: string | null;
  rcaVerdictJson?: string | null;
  evidenceSnapshot: string | null;
  ownerNode: string | null;
  version: number;
  createTime: string;
  updateTime?: string | null;
  traceId?: string;
  /** 仅前端演示沙盒数据置 true；直连模式严禁混入 */
  isDemo?: boolean;
}

export type TicketDataScope = 'projects' | 'real';

export interface SimilarTicketView {
  ticketNo: string;
  serviceName: string;
  faultDomain: string;
  severity: string;
  status: string;
  score: number;
  matchReasons: string[];
  rcaSummary: string | null;
  createTime: string | null;
  updateTime: string | null;
}

export interface TicketGroupingView {
  ticketNo: string;
  alertCount: number;
  mergedCount: number;
  firstFiredAt: string | null;
  lastFiredAt: string | null;
  stillActive: boolean;
  explanation: string;
  reasons: string[];
}

export type ActionItemStatus = 'OPEN' | 'DONE';
export type ActionItemSource = 'POSTMORTEM' | 'MANUAL';

export interface ActionItemView {
  id: number;
  ticketNo: string;
  title: string;
  owner: string | null;
  dueDate: string | null;
  status: ActionItemStatus;
  source: ActionItemSource;
  createdAt: string | null;
  updatedAt: string | null;
  doneAt: string | null;
}

export interface FromPostmortemActionItemsResult {
  createdCount: number;
  skippedCount: number;
  items: ActionItemView[];
}

export interface OpsTicketEvent {
  id: number;
  ticketId: number;
  eventType:
    | 'state_change'
    | 'rag_hit'
    | 'tool_call'
    | 'tool_result'
    | 'thought'
    | 'rca_report'
    | 'hitl_card'
    | 'verify_result'
    | 'error'
    | 'done';
  agentName: string;
  payloadJson: string;
  createTime: string;
}

export interface EvidenceEntry {
  evidenceId: string;
  toolName: string;
  argumentsJson: string;
  result: unknown;
  collectedAt: string;
}

export interface PoolMetrics {
  poolName: string;
  activeConnections: number;
  idleConnections: number;
  totalConnections: number;
  threadsAwaitingConnection: number;
  maxPoolSize: number;
}

export interface ThreadPoolMetrics {
  poolName: string;
  activeCount: number;
  poolSize: number;
  maxPoolSize: number;
  queueSize: number;
  queueCapacity: number;
  rejectedCount: number;
}

export interface MqConsumerLagInfo {
  topic: string;
  consumerGroup: string;
  paused: boolean;
  consumerLag: number;
  producedCount: number;
  consumedCount: number;
  dlqCount: number;
}

export interface SimulatorStatus {
  simulator: {
    dbFaultActive: boolean;
    appNpeEnabled: boolean;
    appPoolSaturated: boolean;
    redisFaultActive?: boolean;
    mqConsumerPaused?: boolean;
    mqConsumerLag?: number;
    mqDlqCount?: number;
    degradeSwitches: Record<string, boolean>;
    appRejectedCount: number;
    bufferedErrorLogs: number;
  };
  dbPool: PoolMetrics;
  appThreadPool: ThreadPoolMetrics;
  activeSlowSqlCount: number;
  redisBigKeyCount?: number;
  mqLag?: MqConsumerLagInfo;
}

export interface CacheStats {
  bloomBlockedCount: number;
  nullCacheHitCount: number;
  cacheHitCount: number;
  dbFallbackCount: number;
}

export type ApprovalStatus =
  | 'WAITING'
  | 'APPROVED'
  | 'REJECTED'
  | 'EXPIRED'
  | 'EXECUTED'
  | 'FAILED';

export interface OpsTicketAction {
  id: string;
  ticketId: number;
  toolName: string;
  toolParamsJson: string;
  riskLevel: 'HIGH' | 'CRITICAL' | string;
  approvalStatus: ApprovalStatus;
  approver: string | null;
  rejectReason: string | null;
  executeResult: string | null;
  expireTime: string | null;
  createTime: string | null;
  updateTime: string | null;
}

export interface HitlDecisionResult {
  actionId: string;
  ticketId: number;
  decision: string;
  actionStatus: string;
  ticketStatus: string;
  toolName: string;
  executeResult: string | null;
  verification: {
    passed?: boolean;
    summary?: string;
    detail?: string;
    attempt?: number;
  } | null;
}

export interface RateLimiterStats {
  maxCapacity: number;
  activePermits: number;
  queuedRequests: number;
  p0Granted: number;
  p1Granted: number;
  p2Granted: number;
  agedPromotedCount: number;
  rejectedCount: number;
  p1AgingMs: number;
  p2AgingMs: number;
}

export type CircuitState = 'CLOSED' | 'OPEN' | 'HALF_OPEN';

export interface CircuitBreakerSnapshot {
  state: CircuitState;
  windowSamples: number;
  windowFailureRate: number;
  consecutiveFailures: number;
  totalTrips: number;
  lastTripReason: string;
  ttftTimeoutMs: number;
  openCooldownMs: number;
}

export interface GovernanceStatus {
  rateLimiter: RateLimiterStats;
  circuitBreaker: CircuitBreakerSnapshot;
}

export type ProjectType =
  | 'JAVA_SPRING'
  | 'PYTHON'
  | 'NODE'
  | 'GO'
  | 'DOCKER_COMPOSE'
  | 'GENERIC';

export type ProjectSourceMode = 'NONE' | 'LOCAL_PATH' | 'REMOTE_GIT';
export type LogSourceType = 'LOCAL_FILE' | 'DOCKER_CONTAINER' | 'REMOTE_HTTP_TAIL';

export interface TopologyNode {
  id: string;
  name: string;
  domain: string;
  protocol: 'HTTP' | 'TCP' | string;
  endpoint: string;
  containerName: string | null;
  accept4xxAsAlive: boolean;
  dependsOn: string[];
  dockerHint: string;
}

export interface LogSourceConfig {
  id: string;
  name: string;
  type: LogSourceType;
  pathOrTarget: string;
  authHeaderEnv: string | null;
}

export interface ProbeConfig {
  actuatorHealthUrl: string | null;
  metricsUrl: string | null;
}

/** 服务器信号配置：目标服务器的健康/日志/指标地址与采集方式（PULL=OpsPilot 拉取，PUSH=服务器定时转发到 /api/ingest/{source}） */
export interface SignalConfig {
  serverBaseUrl: string | null;
  healthUrl: string | null;
  logsUrl: string | null;
  metricsUrl: string | null;
  ingestSource: string | null;
  collectMode: 'PUSH' | 'PULL' | string | null;
  intervalSec: number | null;
}

export interface RemediationWebhookConfig {
  id: string;
  name: string;
  targetNodeId: string;
  url: string;
  method: string;
  bodyTemplate: string | null;
  authHeaderEnv: string | null;
}

export interface ProjectProfile {
  id: number;
  projectKey: string;
  displayName: string;
  projectType: ProjectType | string;
  sourceMode: ProjectSourceMode | string;
  repoRoot: string | null;
  gitRepoUrl: string | null;
  gitBranch: string | null;
  basePackage: string | null;
  topology: TopologyNode[];
  logSources: LogSourceConfig[];
  probeConfig: ProbeConfig | null;
  patrolEnabled: boolean;
  patrolIntervalSec: number;
  remediationWebhooks: RemediationWebhookConfig[];
  enabled: boolean;
  /** 私有仓库令牌是否已保存（只回状态，永不回显明文） */
  gitTokenConfigured?: boolean;
  signalConfig?: SignalConfig | null;
  createTime: string | null;
  updateTime: string | null;
}

export interface ProjectUpsertRequest {
  projectKey: string;
  displayName: string;
  projectType: string;
  sourceMode: string;
  repoRoot: string | null;
  gitRepoUrl: string | null;
  gitBranch: string | null;
  basePackage: string | null;
  topology: TopologyNode[];
  logSources: LogSourceConfig[];
  probeConfig: ProbeConfig | null;
  patrolEnabled: boolean;
  patrolIntervalSec: number;
  remediationWebhooks: RemediationWebhookConfig[];
  enabled: boolean;
  /** 私有仓库只读令牌（只写不回显；留空=不修改已保存令牌，公开仓库不用填） */
  gitAccessToken?: string | null;
  /** true 时清除已保存的私有仓库令牌 */
  clearGitAccessToken?: boolean;
  signalConfig: SignalConfig | null;
}

export interface DiscoverDraftResponse {
  projectKey: string;
  displayName: string;
  projectType: string;
  sourceMode: string;
  repoRoot: string;
  basePackage: string | null;
  topology: TopologyNode[];
  logSources: LogSourceConfig[];
  discoveredFiles: string[];
}

export interface LocalDiscoveredService {
  candidateId: string;
  source: 'DOCKER' | 'PORT' | string;
  name: string;
  projectKey: string;
  containerName: string | null;
  image: string | null;
  domain: string;
  protocol: string;
  endpoint: string;
  port: number;
  healthFound: boolean;
  healthUrl: string | null;
  metricsFound: boolean;
  metricsUrl: string | null;
  projectType: string;
  isSelf: boolean;
  summary: string;
}

export interface LocalDiscoveryResponse {
  dockerAvailable: boolean;
  dockerNote: string;
  scannedHosts: string[];
  candidates: LocalDiscoveredService[];
}

export interface UrlProbePathResult {
  kind: 'HEALTH' | 'METRICS' | 'LOGS' | 'ROOT' | 'CUSTOM' | string;
  url: string;
  httpStatus: number;
  ok: boolean;
  authRequired: boolean;
  htmlPage: boolean;
  matched: boolean;
  latencyMs: number;
  summary: string;
}

export interface UrlProbeDraft {
  projectKey: string;
  displayName: string;
  projectType: string;
  sourceMode: string;
  topology: TopologyNode[];
  logSources: LogSourceConfig[];
  signalConfig: SignalConfig | null;
}

export interface UrlProbeResponse {
  inputUrl: string;
  baseUrl: string;
  reachable: boolean;
  overallVerdict: 'READY' | 'PARTIAL' | 'UNREACHABLE' | string;
  inferredProjectType: string;
  typeConfident?: boolean;
  typeConfidence?: 'HIGH' | 'MEDIUM' | 'UNCERTAIN' | string;
  typeReason?: string;
  detectedSignals?: string[];
  probedPaths: UrlProbePathResult[];
  missingItems: string[];
  suggestions: string[];
  draft: UrlProbeDraft | null;
}

export interface ComponentHealthStatus {
  id: string;
  name: string;
  domain: string;
  protocol: string;
  endpoint: string;
  containerName: string | null;
  up: boolean;
  latencyMs: number;
  detail: string;
  dependsOn: string[];
  role: 'HEALTHY' | 'ROOT_CAUSE_CANDIDATE' | 'CASCADING_IMPACT' | string;
  blockedBy: string[];
  dockerHint: string;
}

export interface ProjectStatusSnapshot {
  projectId: number;
  projectKey: string;
  displayName: string;
  projectType: string;
  sourceMode: string;
  overallStatus: 'HEALTHY' | 'DEGRADED' | 'DOWN' | string;
  upCount: number;
  totalCount: number;
  checkedAt: string;
  components: ComponentHealthStatus[];
  rootCauseCandidates: ComponentHealthStatus[];
  cascadingNodes: ComponentHealthStatus[];
}

export interface ContainerRuntimeInfo {
  containerName: string;
  found: boolean;
  status: string;
  running: boolean;
  exitCode: number;
  oomKilled: boolean;
  restartCount: number;
  startedAt: string;
  finishedAt: string;
  diagnosisTag: string;
  tailLogs: string[];
}

export interface RootExceptionEvidence {
  sourceName: string;
  sourceType: string;
  language: string;
  exceptionType: string;
  rootMessage: string;
  businessClassOrFunc: string | null;
  sourceFile: string | null;
  lineNumber: number | null;
  keyFrames: string[];
  rawExcerpt: string;
}

export interface SourceSnippetEvidence {
  projectKey: string;
  relativePath: string;
  startLine: number;
  endLine: number;
  focusLine: number;
  totalLines: number;
  redacted: boolean;
  content: string;
}

export interface GitCommitSummary {
  commitHash: string;
  author: string;
  date: string;
  subject: string;
  changedFiles: string[];
}

export interface RuntimeMetricsEvidence {
  configured: boolean;
  actuatorHealthUrl: string | null;
  actuatorReachable: boolean;
  actuatorStatus: string;
  actuatorSummary: string;
  metricsUrl: string | null;
  metricsReachable: boolean;
  keyMetrics: Record<string, string>;
}

export interface ProjectDeepStatus {
  topology: ProjectStatusSnapshot;
  containers: ContainerRuntimeInfo[];
  rootExceptions: RootExceptionEvidence[];
  recentCommits: GitCommitSummary[];
  runtimeMetrics: RuntimeMetricsEvidence;
}

export type RcaLockLevel =
  | 'INFRA_CONTAINER'
  | 'CONFIG'
  | 'CODE_LINE'
  | 'RESOURCE'
  | 'EXTERNAL_DEP'
  | 'INCONCLUSIVE';

export interface RcaVerdict {
  lockLevel: RcaLockLevel | string;
  confidence: 'HIGH' | 'MEDIUM' | 'LOW' | string;
  primaryRootCause: {
    target: string;
    summary: string;
    evidenceIds: string[];
  };
  cascadingImpacts: string[];
  codeOrConfigLocation: {
    language: string;
    file: string | null;
    line: number | null;
    snippet: string | null;
  } | null;
  recommendedAction: {
    type:
      | 'HITL_CONTAINER_START'
      | 'HITL_REMOTE_WEBHOOK'
      | 'CODE_FIX'
      | 'CONFIG_FIX'
      | 'MANUAL_CHECK'
      | string;
    summary: string;
  };
}

export interface ProjectDiagnoseResult {
  ticketId: number;
  ticketNo: string;
  status: string;
  diagnosisMode: string;
  deduplicated: boolean;
  alertCount: number;
  targetProjectId: number | null;
  projectKey: string;
  displayName: string;
  streamUrl: string;
  rcaSummary: string | null;
  rcaVerdict: RcaVerdict | null;
}

export interface EvidenceSignalView {
  id: number;
  source: string;
  severity: string;
  message: string;
  signalTime: string | null;
  attributes: Record<string, unknown> | null;
  createTime: string | null;
}

export interface EvidenceChangeView {
  id: number;
  kind: string;
  commitSha: string | null;
  version: string | null;
  author: string | null;
  env: string | null;
  branch: string | null;
  deployStatus: string | null;
  summary: string;
  changedFiles: string[];
  url: string | null;
  signalTime: string | null;
  createTime: string | null;
  minutesBeforeTicket: number | null;
}

export interface EvidenceBundle {
  ticketNo: string;
  serviceName: string;
  faultDomain: string;
  severity: string;
  status: string;
  rcaSummary: string | null;
  rcaVerdict: RcaVerdict | null;
  evidenceSnapshot: string | null;
  events: Array<{
    id: number;
    eventType: string;
    agentName: string;
    payload: unknown;
    createTime: string | null;
  }>;
  signals: EvidenceSignalView[];
  recentChanges?: EvidenceChangeView[];
  updateTime: string | null;
}

export interface UniversalSignalRecord {
  id: number;
  source: string;
  serviceName: string | null;
  severity: string;
  message: string | null;
  signalTime: string | null;
  attributesJson: string | null;
  fingerprint: string;
  ticketId: number | null;
  createTime: string | null;
}

export interface BackfillResult {
  scanned: number;
  linked: number;
  skipped: number;
}

export interface ApiKeyView {
  id: number;
  keyName: string;
  keyPrefix: string;
  role: 'VIEWER' | 'ONCALL_SRE' | 'ADMIN' | string;
  enabled: boolean;
  lastUsedAt: string | null;
  createTime: string | null;
  totalCalls: number;
  errorCalls: number;
  avgCostMs: number;
  dailyQuota: number;
  todayCalls: number;
}

export interface CreatedApiKeyView {
  id: number;
  keyName: string;
  keyPrefix: string;
  role: string;
  enabled: boolean;
  dailyQuota: number;
  plainKey: string;
  createTime: string | null;
}

export interface ApiAuditRecord {
  id: number;
  apiKeyId: number | null;
  principal: string | null;
  method: string;
  path: string;
  statusCode: number | null;
  costMs: number;
  createTime: string | null;
}

export interface NotifyChannelTypeInfo {
  type: string;
  displayName: string;
  supportsInteractiveApproval: boolean;
  supportsWebhookSecret: boolean;
  capabilityHint: string;
}

export interface NotifyChannelView {
  id: number;
  channelName: string;
  channelType: string;
  webhookUrlMasked: string;
  hasWebhookSecret: boolean;
  hasCallbackSecret: boolean;
  interactiveEnabled: boolean;
  enabled: boolean;
  subscribedEvents: string[];
  projectKey: string | null;
  approverAllowlist: string | null;
  callbackPath: string | null;
  successCount: number;
  failedCount: number;
  createTime: string | null;
  updateTime: string | null;
}

export interface NotifyChannelUpsertRequest {
  channelName: string;
  channelType: string;
  webhookUrl: string;
  webhookSecret?: string;
  callbackSecret?: string;
  interactiveEnabled: boolean;
  enabled: boolean;
  subscribedEvents: string[];
  projectKey?: string;
  approverAllowlist?: string;
}

export interface NotifyDeliveryRecord {
  id: number;
  channelId: number;
  channelName: string | null;
  channelType: string | null;
  ticketId: number | null;
  eventType: string;
  status: 'SUCCESS' | 'FAILED' | string;
  httpStatus: number | null;
  attempts: number;
  errorMsg: string | null;
  costMs: number;
  createTime: string | null;
}

export interface NotifyDeliveryResult {
  channelId: number;
  channelName: string;
  channelType: string;
  success: boolean;
  httpStatus: number | null;
  attempts: number;
  errorMsg: string | null;
  costMs: number;
}

export interface PostmortemReport {
  ticketNo: string;
  serviceName: string | null;
  severity: string | null;
  status: string | null;
  diagnosisMode: string | null;
  durationMinutes: number | null;
  alertCount: number;
  evidenceVerified: boolean;
  validEvidenceIds: string[];
  blockedInvalidRefs: string[];
  rootCauseNotes: string[];
  impactScope: string[];
  actionItems: string[];
  linkedSignalCount: number;
  suspectedChangeCount: number;
  hitlActionCount: number;
  generatedAt: string;
  markdown: string;
}
