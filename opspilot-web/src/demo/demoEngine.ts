import type {
  CacheStats,
  EvidenceEntry,
  GovernanceStatus,
  OpsTicket,
  OpsTicketAction,
  OpsTicketEvent,
  SimulatorStatus,
} from '../types/opspilot';

export interface DemoSnapshot {
  simulatorStatus: SimulatorStatus;
  cacheStats: CacheStats;
  governanceStatus: GovernanceStatus;
  tickets: OpsTicket[];
  eventsByTicket: Record<number, OpsTicketEvent[]>;
  actionsByTicket: Record<number, OpsTicketAction[]>;
}

const nowIso = () => new Date().toISOString();
const plusMinutesIso = (min: number) => new Date(Date.now() + min * 60_000).toISOString();

export function createInitialDemoSnapshot(): DemoSnapshot {
  const dbEvidence: EvidenceEntry[] = [
    {
      evidenceId: 'EV-1',
      toolName: 'getHikariPoolMetrics',
      argumentsJson: '{}',
      collectedAt: nowIso(),
      result: {
        poolName: 'opspilot-sim-target-pool',
        activeConnections: 5,
        idleConnections: 0,
        totalConnections: 5,
        threadsAwaitingConnection: 14,
        maxPoolSize: 5,
      },
    },
    {
      evidenceId: 'EV-2',
      toolName: 'queryActiveSlowSql',
      argumentsJson: '{"minDurationSec":1}',
      collectedAt: nowIso(),
      result: [
        {
          processId: 40812,
          user: 'root',
          db: 'opspilot_sim',
          command: 'Query',
          durationSec: 19,
          state: 'User sleep',
          sqlText: 'SELECT SLEEP(30) /* opspilot-sim-slow-sql worker-1 */',
        },
        {
          processId: 40813,
          user: 'root',
          db: 'opspilot_sim',
          command: 'Query',
          durationSec: 19,
          state: 'User sleep',
          sqlText: 'SELECT SLEEP(30) /* opspilot-sim-slow-sql worker-2 */',
        },
      ],
    },
  ];

  const appEvidence: EvidenceEntry[] = [
    {
      evidenceId: 'EV-1',
      toolName: 'tailAppErrorLogs',
      argumentsJson: '{"limit":10}',
      collectedAt: nowIso(),
      result: [
        {
          timestamp: nowIso(),
          traceId: '246484c6fdf84ffe',
          endpoint: '/api/simulator/order',
          exceptionType: 'NullPointerException',
          message: 'PricingRuleEngine.calculate failed: discountContext is null for orderNo=ORD-9527',
        },
        {
          timestamp: nowIso(),
          traceId: '246484c6fdf84ffe',
          endpoint: '/api/simulator/order',
          exceptionType: 'TaskRejectedException',
          message: 'simulatorBizExecutor queue full (active=4, queue=20)',
        },
      ],
    },
    {
      evidenceId: 'EV-2',
      toolName: 'getJvmThreadPoolMetrics',
      argumentsJson: '{}',
      collectedAt: nowIso(),
      result: {
        poolName: 'sim-biz-',
        activeCount: 4,
        poolSize: 4,
        maxPoolSize: 4,
        queueSize: 20,
        queueCapacity: 20,
        rejectedCount: 17,
      },
    },
  ];

  const redisMqEvidence: EvidenceEntry[] = [
    {
      evidenceId: 'EV-1',
      toolName: 'scanBigKeys',
      argumentsJson: '{"prefix":"sim:biz:","topN":5}',
      collectedAt: nowIso(),
      result: [
        { key: 'sim:biz:bigkey:order-cache-1', sizeBytes: 524288, ttlSec: 1742 },
        { key: 'sim:biz:bigkey:order-cache-2', sizeBytes: 524288, ttlSec: 1742 },
      ],
    },
    {
      evidenceId: 'EV-2',
      toolName: 'getMqConsumerLag',
      argumentsJson: '{"topic":"SIM_ORDER_EVENT_TOPIC","group":"SIM_ORDER_CONSUMER_GROUP"}',
      collectedAt: nowIso(),
      result: {
        topic: 'SIM_ORDER_EVENT_TOPIC',
        consumerGroup: 'SIM_ORDER_CONSUMER_GROUP',
        paused: true,
        consumerLag: 5000,
        producedCount: 5000,
        consumedCount: 0,
        dlqCount: 5,
      },
    },
  ];

  const ticket1: OpsTicket = {
    id: 101,
    ticketNo: 'OPS-20261216-9A4F2C',
    serviceName: 'order-service',
    alertFingerprint: 'fp:order-db-hikari-exhausted',
    activeFingerprint: 'fp:order-db-hikari-exhausted',
    faultDomain: 'DB',
    severity: 'P0',
    status: 'PENDING_APPROVAL',
    diagnosisMode: 'AI',
    alertCount: 100,
    lastFiredAt: nowIso(),
    alertPayload: JSON.stringify({
      alertName: 'HikariPoolExhausted',
      pool: 'opspilot-sim-target-pool',
      summary: '100 并发告警已由 Redis Lua 收敛为 1 单；连接池持续 100% 占满',
    }),
    rcaSummary:
      '【故障现象】order-service 数据库连接池持续 100% 占满，14 个业务线程等待连接超时。\n' +
      '【核心根因】依据 [EV-1] 靶场池 opspilot-sim-target-pool 活跃连接 5/5；依据 [EV-2] 独立只读探针从 SHOW FULL PROCESSLIST 捕获到多条耗时 19s+ 的长耗时慢 SQL（含 opspilot-sim-slow-sql 标记，processId=40812/40813），导致连接无法释放。\n' +
      '【建议修复】命中 @HighRiskTool 闸门，已在服务端固化 killSlowQuery(processId=40812) 审批单，等待人工批准后执行并触发 VerifierAgent 回归验证。',
    evidenceSnapshot: JSON.stringify(dbEvidence),
    ownerNode: 'opspilot-node-01',
    version: 3,
    createTime: nowIso(),
    traceId: 'fe74bc5df9ca4071',
    isDemo: true,
  };

  const ticket2: OpsTicket = {
    id: 102,
    ticketNo: 'OPS-20261216-3F003A',
    serviceName: 'order-service',
    alertFingerprint: 'fp:order-app-npe-rejected',
    activeFingerprint: null,
    faultDomain: 'APP',
    severity: 'P0',
    status: 'RESOLVED',
    diagnosisMode: 'AI',
    alertCount: 24,
    lastFiredAt: nowIso(),
    alertPayload: JSON.stringify({
      alertName: 'OrderEndpoint500Spike',
      summary: '订单接口 /api/simulator/order 报错率飙升且线程池出现 Rejected 拒绝异常',
    }),
    rcaSummary:
      '【故障现象】/api/simulator/order 接口批量返回 500，业务线程池开始拒绝新请求。\n' +
      '【核心根因】依据 [EV-1] PricingRuleEngine.calculate 抛出 NullPointerException（discountContext 为空）并伴随 TaskRejectedException；依据 [EV-2] sim-biz- 线程池 4/4 活跃、队列 20/20 满载、累计拒绝 17 次。\n' +
      '【闭环结果】建议开启 /api/simulator/order 端点降级开关止血，工单已释放 active_fingerprint 并完成闭环。',
    evidenceSnapshot: JSON.stringify(appEvidence),
    ownerNode: 'opspilot-node-01',
    version: 4,
    createTime: nowIso(),
    traceId: '246484c6fdf84ffe',
    isDemo: true,
  };

  const ticket3: OpsTicket = {
    id: 103,
    ticketNo: 'OPS-20261216-7C2E9B',
    serviceName: 'trade-cache-gateway',
    alertFingerprint: 'fp:compound-redis-bigkey-mq-lag',
    activeFingerprint: null,
    faultDomain: 'REDIS',
    severity: 'P1',
    status: 'RESOLVED',
    diagnosisMode: 'AI',
    alertCount: 42,
    lastFiredAt: nowIso(),
    alertPayload: JSON.stringify({
      alertName: 'RedisBigKeyAndMqLagCompound',
      summary: 'Redis sim:biz:* 大 Key 阻塞慢查询并引发 SIM_ORDER_CONSUMER_GROUP 5000 条消息积压',
    }),
    rcaSummary:
      '【故障现象】缓存侧 RT 飙升伴随下游 RocketMQ 订单事件消费积压 5000 条与 5 条死信。\n' +
      '【核心根因】HybridTriageRouter 精准识别 [REDIS, MQ] 跨域复合故障并启动 CompletableFuture 并行 DAG：依据 [EV-1] 捕获 2 个 512KB sim:biz:bigkey:* 大 Key；依据 [EV-2] SIM_ORDER_CONSUMER_GROUP 处于暂停态且积压 5000 条。\n' +
      '【闭环结果】已结合 PG16 RRF SOP 完成异步 UNLINK 与恢复消费处置方案输出，工单闭环释放活跃指纹。',
    evidenceSnapshot: JSON.stringify(redisMqEvidence),
    ownerNode: 'opspilot-node-01',
    version: 3,
    createTime: nowIso(),
    traceId: '891ac3d7e4b20c11',
    isDemo: true,
  };

  const events101: OpsTicketEvent[] = [
    {
      id: 1001,
      ticketId: 101,
      eventType: 'state_change',
      agentName: 'StateMachine',
      payloadJson: JSON.stringify({
        from: null,
        to: 'PENDING',
        reason: 'Redis Lua 收敛 100 并发风暴，RocketMQ Half Message COMMIT 建单成功',
      }),
      createTime: nowIso(),
    },
    {
      id: 1002,
      ticketId: 101,
      eventType: 'state_change',
      agentName: 'TicketInvestigateConsumer',
      payloadJson: JSON.stringify({
        from: 'PENDING',
        to: 'INVESTIGATING',
        reason: 'ops_mq_idempotent 抢占 180s 崩溃租约成功 (lockOwner=node-01:f7b057e1)',
      }),
      createTime: nowIso(),
    },
    {
      id: 1003,
      ticketId: 101,
      eventType: 'rag_hit',
      agentName: 'HybridRagRetriever',
      payloadJson: JSON.stringify({
        query: 'HikariPoolExhausted 慢SQL连接池耗尽',
        topHitTitle: 'SOP-DB-01: HikariCP 连接池打满与慢 SQL 紧急止血手册',
        rrfScore: 0.0328,
        latencyMs: 8.3,
      }),
      createTime: nowIso(),
    },
    {
      id: 1004,
      ticketId: 101,
      eventType: 'thought',
      agentName: 'DB-Investigator',
      payloadJson: JSON.stringify({
        step: 1,
        thought:
          '已通过双切面洋葱第 3 层动态技能遮蔽锁定 DB 域只读工具 [getHikariPoolMetrics, queryActiveSlowSql]。先采集靶场连接池水位与慢 SQL 现场证据。',
      }),
      createTime: nowIso(),
    },
    {
      id: 1005,
      ticketId: 101,
      eventType: 'tool_call',
      agentName: 'DB-Investigator',
      payloadJson: JSON.stringify({ step: 1, toolName: 'getHikariPoolMetrics', arguments: '{}' }),
      createTime: nowIso(),
    },
    {
      id: 1006,
      ticketId: 101,
      eventType: 'tool_result',
      agentName: 'DB-Investigator',
      payloadJson: JSON.stringify({
        step: 1,
        evidenceId: 'EV-1',
        toolName: 'getHikariPoolMetrics',
        result: dbEvidence[0].result,
      }),
      createTime: nowIso(),
    },
    {
      id: 1007,
      ticketId: 101,
      eventType: 'tool_call',
      agentName: 'DB-Investigator',
      payloadJson: JSON.stringify({
        step: 1,
        toolName: 'queryActiveSlowSql',
        arguments: '{"minDurationSec":1}',
      }),
      createTime: nowIso(),
    },
    {
      id: 1008,
      ticketId: 101,
      eventType: 'tool_result',
      agentName: 'DB-Investigator',
      payloadJson: JSON.stringify({
        step: 1,
        evidenceId: 'EV-2',
        toolName: 'queryActiveSlowSql',
        result: dbEvidence[1].result,
      }),
      createTime: nowIso(),
    },
    {
      id: 1009,
      ticketId: 101,
      eventType: 'rca_report',
      agentName: 'RcaSynthesizer',
      payloadJson: JSON.stringify({
        summary: ticket1.rcaSummary,
        evidenceCount: 2,
        stepsExecuted: 2,
        promptTokens: 618,
        completionTokens: 174,
      }),
      createTime: nowIso(),
    },
    {
      id: 1010,
      ticketId: 101,
      eventType: 'hitl_card',
      agentName: 'HitlGateInterceptor',
      payloadJson: JSON.stringify({
        actionId: '1868492038471925761',
        toolName: 'killSlowQuery',
        riskLevel: 'CRITICAL',
        lockedParams: { processId: 40812, targetDb: 'opspilot_sim', whitelistTag: 'opspilot-sim-slow-sql' },
        notice: '高危参数已通过雪花 ID 固化于 MySQL ops_ticket_action，前端仅可提交 APPROVE / REJECT',
      }),
      createTime: nowIso(),
    },
  ];

  const events102: OpsTicketEvent[] = [
    {
      id: 2001,
      ticketId: 102,
      eventType: 'state_change',
      agentName: 'StateMachine',
      payloadJson: JSON.stringify({ from: null, to: 'PENDING', reason: '收到告警并建单' }),
      createTime: nowIso(),
    },
    {
      id: 2002,
      ticketId: 102,
      eventType: 'thought',
      agentName: 'APP-Investigator',
      payloadJson: JSON.stringify({
        step: 1,
        thought: '混合分诊路由器将 UNKNOWN 告警自动判为 APP 域，开始拉取错误日志与 JVM 线程池水位。',
      }),
      createTime: nowIso(),
    },
    {
      id: 2003,
      ticketId: 102,
      eventType: 'tool_result',
      agentName: 'APP-Investigator',
      payloadJson: JSON.stringify({
        step: 1,
        evidenceId: 'EV-1',
        toolName: 'tailAppErrorLogs',
        result: appEvidence[0].result,
      }),
      createTime: nowIso(),
    },
    {
      id: 2004,
      ticketId: 102,
      eventType: 'tool_result',
      agentName: 'APP-Investigator',
      payloadJson: JSON.stringify({
        step: 1,
        evidenceId: 'EV-2',
        toolName: 'getJvmThreadPoolMetrics',
        result: appEvidence[1].result,
      }),
      createTime: nowIso(),
    },
    {
      id: 2005,
      ticketId: 102,
      eventType: 'rca_report',
      agentName: 'RcaSynthesizer',
      payloadJson: JSON.stringify({
        summary: ticket2.rcaSummary,
        evidenceCount: 2,
        stepsExecuted: 2,
        promptTokens: 540,
        completionTokens: 142,
      }),
      createTime: nowIso(),
    },
    {
      id: 2006,
      ticketId: 102,
      eventType: 'done',
      agentName: 'System',
      payloadJson: JSON.stringify({ ticketId: 102, done: true, activeFingerprintReleased: true }),
      createTime: nowIso(),
    },
  ];

  const events103: OpsTicketEvent[] = [
    {
      id: 2501,
      ticketId: 103,
      eventType: 'state_change',
      agentName: 'HybridTriageRouter',
      payloadJson: JSON.stringify({
        from: 'PENDING',
        to: 'INVESTIGATING',
        reason: '词边界规则识别跨域复合故障 [REDIS, MQ]，并行拉起 REDIS-Investigator 与 MQ-Investigator DAG',
      }),
      createTime: nowIso(),
    },
    {
      id: 2502,
      ticketId: 103,
      eventType: 'rag_hit',
      agentName: 'HybridRagRetriever',
      payloadJson: JSON.stringify({
        query: 'Redis 大Key 慢查询 RocketMQ 消费积压',
        topHitTitle: 'SOP-COMPOUND-20: Redis 大 Key 阻塞引发下游 MQ 消费积压联合排查手册',
        rrfScore: 0.0321,
        latencyMs: 8.1,
      }),
      createTime: nowIso(),
    },
    {
      id: 2503,
      ticketId: 103,
      eventType: 'tool_result',
      agentName: 'REDIS-Investigator',
      payloadJson: JSON.stringify({
        step: 1,
        evidenceId: 'EV-1',
        toolName: 'scanBigKeys',
        result: redisMqEvidence[0].result,
      }),
      createTime: nowIso(),
    },
    {
      id: 2504,
      ticketId: 103,
      eventType: 'tool_result',
      agentName: 'MQ-Investigator',
      payloadJson: JSON.stringify({
        step: 1,
        evidenceId: 'EV-2',
        toolName: 'getMqConsumerLag',
        result: redisMqEvidence[1].result,
      }),
      createTime: nowIso(),
    },
    {
      id: 2505,
      ticketId: 103,
      eventType: 'rca_report',
      agentName: 'RcaSynthesizer',
      payloadJson: JSON.stringify({ summary: ticket3.rcaSummary, evidenceCount: 2, stepsExecuted: 2 }),
      createTime: nowIso(),
    },
    {
      id: 2506,
      ticketId: 103,
      eventType: 'done',
      agentName: 'System',
      payloadJson: JSON.stringify({ ticketId: 103, done: true, activeFingerprintReleased: true }),
      createTime: nowIso(),
    },
  ];

  return {
    simulatorStatus: {
      simulator: {
        dbFaultActive: true,
        appNpeEnabled: false,
        appPoolSaturated: false,
        redisFaultActive: false,
        mqConsumerPaused: false,
        mqConsumerLag: 0,
        mqDlqCount: 0,
        degradeSwitches: { '/api/simulator/order': false },
        appRejectedCount: 17,
        bufferedErrorLogs: 12,
      },
      dbPool: {
        poolName: 'opspilot-sim-target-pool',
        activeConnections: 5,
        idleConnections: 0,
        totalConnections: 5,
        threadsAwaitingConnection: 14,
        maxPoolSize: 5,
      },
      appThreadPool: {
        poolName: 'sim-biz-',
        activeCount: 1,
        poolSize: 2,
        maxPoolSize: 4,
        queueSize: 0,
        queueCapacity: 20,
        rejectedCount: 17,
      },
      activeSlowSqlCount: 5,
      redisBigKeyCount: 0,
      mqLag: {
        topic: 'SIM_ORDER_EVENT_TOPIC',
        consumerGroup: 'SIM_ORDER_CONSUMER_GROUP',
        paused: false,
        consumerLag: 0,
        producedCount: 5000,
        consumedCount: 5000,
        dlqCount: 0,
      },
    },
    cacheStats: {
      bloomBlockedCount: 148,
      nullCacheHitCount: 3,
      cacheHitCount: 412,
      dbFallbackCount: 19,
    },
    governanceStatus: {
      rateLimiter: {
        maxCapacity: 10,
        activePermits: 3,
        queuedRequests: 0,
        p0Granted: 24,
        p1Granted: 11,
        p2Granted: 6,
        agedPromotedCount: 2,
        rejectedCount: 0,
        p1AgingMs: 15000,
        p2AgingMs: 30000,
      },
      circuitBreaker: {
        state: 'CLOSED',
        windowSamples: 8,
        windowFailureRate: 0.125,
        consecutiveFailures: 0,
        totalTrips: 1,
        lastTripReason: '',
        ttftTimeoutMs: 5000,
        openCooldownMs: 30000,
      },
    },
    tickets: [ticket1, ticket2, ticket3],
    eventsByTicket: {
      101: events101,
      102: events102,
      103: events103,
    },
    actionsByTicket: {
      101: [
        {
          id: '1868492038471925761',
          ticketId: 101,
          toolName: 'killSlowQuery',
          toolParamsJson: JSON.stringify({
            processId: 40812,
            targetDb: 'opspilot_sim',
            whitelistTag: 'opspilot-sim-slow-sql',
          }),
          riskLevel: 'CRITICAL',
          approvalStatus: 'WAITING',
          approver: null,
          rejectReason: null,
          executeResult: null,
          expireTime: plusMinutesIso(15),
          createTime: nowIso(),
          updateTime: nowIso(),
        },
      ],
    },
  };
}
