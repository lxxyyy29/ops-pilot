# OpsPilot · 企业级智能工单与故障排障多智能体平台

> 基于 **JDK 17 / Spring Boot 3.3.5 / MySQL 8.0 / PostgreSQL 16 (`pgvector`) / Redis 7 / RocketMQ 5.3 / React 18 + TypeScript + Vite** 从 0 到 1 落地的生产级 AIOps 多智能体排障平台。
> 摒弃“套壳聊天 / 自由群聊” Demo，将 **高并发一致性治理 + 物理资源隔离 + 双切面确定性 AI 护栏 + 零信任 HITL 人工审批** 完整闭环。

---

## 一、五大核心架构铁律

1. **确定性优先于 Prompt（Deterministic First）**：工具可见性遮蔽、防越权、证据完整性校验、高危拦截、16k Token 硬预算与步数上限全部由 Java 双切面五层洋葱拦截链与数据库约束兜底，不靠提示词“祈求”大模型遵守。
2. **控制面 / 探针面 / 数据面四连接池物理隔离**：内置可控四域故障靶场（DB / APP / REDIS / MQ）与平台自身连接池、线程池、Redis 键空间、MQ Topic 彻底隔离——靶场连接池 100% 打满时，平台控制面读写 RT 依然 `< 20ms`。
3. **服务端零信任审批（Zero-Trust HITL）**：高危修复动作在服务端用雪花 ID 固化至 `ops_ticket_action`；前端仅可提交 `APPROVE / REJECT`，改包篡改参数或 IDOR 跨工单越权 100% 拦截；审批、驳回与 15 分钟延时关单通过**短事务固定锁序双表 CAS**仲裁，事务外过纵深白名单执行并触发 `VerifierAgent` 回归验证。
4. **状态机强一致 + 全程可回放**：写路径采用 `Redis Lua 活跃指纹收敛 + RocketMQ Half Message 事务建单 + MySQL uk_active_fingerprint 条件唯一键`；读路径采用 `Redisson 布隆过滤器 + 空值缓存 + RLock`；SSE 支持 `ops_ticket_event` 落盘与 `Last-Event-ID` 断线回放。
5. **优雅降级不雪崩**：`Redis Lua 分级水位预留（P0 100% / P1 70% / P2 40%）+ 老化防饥饿限流`、`LlmCircuitBreaker`（含首包 TTFT 超时探测）+ `DeterministicRuleFallbackEngine` 熔断自动降级 `DEGRADED_DONE` + `ZombieTicketWatchdog` 心跳巡检。

---

## 二、6 模块严格单向依赖拓扑 + 独立前端控制台

```mermaid
flowchart BT
    W["opspilot-web<br/>React 18 / TypeScript / Vite 深色工业风控制台 (Live SSE + Demo 双模)"]
    B["opspilot-bootstrap<br/>REST / SSE 断线回放 / 四数据源隔离 / 四域可控故障靶场适配器"]
    A["opspilot-agent<br/>AgentRuntime / 双切面五层洋葱 / 混合分诊 & 并发多Agent DAG / HITL / Verifier / Watchdog"]
    AL["opspilot-alert<br/>Redis Lua 告警收敛 / MySQL CAS 状态机 / Redisson 布隆读防穿透 / 崩溃租约幂等"]
    R["opspilot-rag<br/>PG16 pgvector HNSW + Jieba 运维词典 GIN 全文 + RRF 混合检索"]
    G["opspilot-gov<br/>Redis Lua 老化防饥饿限流 / TTFT 三态熔断器 / RocketMQ 5.x 任意延时投递"]
    C["opspilot-common<br/>状态机合法跃迁矩阵 / 分段错误码 / TTL+MDC TraceContext / 六边形 SPI 端口"]

    W -. HTTP / SSE .-> B
    B --> A
    A --> AL
    A --> R
    A --> G
    AL --> C
    R --> C
    G --> C
```

---

## 三、核心 REST / SSE 接口总览

| 接口 | 方法 | 核心能力 |
| :--- | :--- | :--- |
| `/api/alerts/ingest` | `POST` | 告警接入（Redis Lua 活跃收敛 + RocketMQ 事务建单 + `uk_active_fingerprint` 兜底） |
| `/api/tickets` / `/api/tickets/{ticketNo}` | `GET` | 工单列表 / 详情（Redisson 布隆过滤器 + 空值缓存 + `RLock` 防穿透） |
| `/api/tickets/{id}/stream` | `GET` | SSE 实时多 Agent 排障流（支持 `Last-Event-ID` 断线补发、15s 心跳、终态释放） |
| `/api/tickets/{id}/actions` & `/{actionId}/decision` | `GET` / `POST` | 查询固化审批单 / 零信任提交 `APPROVE` 或 `REJECT` 并触发纵深白名单修复与回归验证 |
| `/api/kb/docs` & `/api/kb/search` | `POST` / `GET` | Markdown SOP 入库（SHA-256 去重）/ PG16 中文双路混合检索调试 |
| `/api/simulator/fault/{DB\|APP\|REDIS\|MQ}/trigger` & `/recover` | `POST` | 一键点燃或恢复四域可控故障靶场（`ALL` 一键全恢复） |
| `/api/governance/status` | `GET` | 实时查看限流水位/老化提权统计与三态熔断器状态 |

---

## 四、真实量化评测与压测成果（全部可一键复现）

详见自动化生成的实测报告：[docs/benchmark-report.md](docs/benchmark-report.md)

| 评测维度 | 实测结果 | 对应验收测试 |
| :--- | :--- | :--- |
| **PG16 中文混合 RAG (20 场景)** | `Hybrid RRF Recall@5 = 20/20 (100.0%)`，`MRR@5 = 0.975`，平均检索耗时 `8.3 ms` | `AIOps20ScenarioOfflineBenchmarkTest` |
| **混合分诊路由器 (单域+复合)** | `20/20 (100.0%)` 精确命中（含词边界防护修复 `bloom/oom` 误判） | `AIOps20ScenarioOfflineBenchmarkTest` |
| **洋葱证据防线防幻觉** | 20 组无证据 / 伪造 `[EV-99]` 对抗 **100% 拦截，0.0% 幻觉漏出** | `AIOps20ScenarioOfflineBenchmarkTest` |
| **HITL 并发仲裁与零信任** | 20 线程（批准/驳回/超时）并发竞争仅 **1 次胜出**；IDOR/改包/白名单越权 **0 次放行** | `HitlZeroTrustAndVerifierIntegrationTest` |
| **告警风暴收敛与读防穿透** | 100 并发同指纹仅建 1 单（`alert_count=100`）；100 次非法扫描布隆 100% 拦截 | `AlertStormAndBloomCacheTest` |
| **限流防饥饿与 TTFT 三态熔断** | 满载压测 P0 放行率 `≥ 95%` 且 P2 老化后 `0` 饿死；连续 3 次 TTFT 超时自动降级 `DEGRADED_DONE` | `GovernanceRateLimitAndCircuitBreakerTest` |

---

## 五、快速启动与验收

1. **配置环境变量**（`.env` 已在 `.gitignore` 中排除，严禁提交真实密钥）：
   ```powershell
   Copy-Item .env.example .env
   ```
2. **启动 4 大基础中间件**（已配本机轻量内存限额与端口隔离：`13306 / 15432 / 16379 / 9876`）：
   ```powershell
   docker compose up -d
   ```
3. **运行全 6 模块单测与真中间件集成测试**：
   ```powershell
   mvn test
   ```
4. **启动后端服务（`:8080`）与独立前端控制台（`:5173` / `:4173`）**：
   ```powershell
   mvn -pl opspilot-bootstrap spring-boot:run
   cd opspilot-web; npm install; npm run dev
   ```
   *(前端内置 Live / 互动演示双模切换，无需启动后端亦可预览完整排障流、断线回放与 HITL 审批卡片)*
