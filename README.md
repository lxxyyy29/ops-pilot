# OpsPilot · 企业级智能工单与故障排障多智能体平台

> 基于 **JDK 17 / Spring Boot 3.3.5 / MySQL 8.0 / PostgreSQL 16 (`pgvector`) / Redis 7 / RocketMQ 5.3 / React 18 + TypeScript + Vite** 从 0 到 1 落地的生产级 AIOps 多智能体排障与通用项目深度故障锁定平台。
> 摒弃“套壳聊天 / 只给泛泛思路” Demo，将 **通用多语言项目零侵入故障锁定 + 高并发一致性治理 + 物理资源隔离 + 双切面确定性 AI 护栏 + 零信任 HITL 自愈与自动回归验证** 完整闭环。
>
> 📖 **新手请先看：[通俗使用说明](docs/使用说明.md)** ｜ **[5 分钟快速接入与 MCP 配置](docs/五分钟接入.md)**（控制台右上角也内置了可随时点开的「使用说明」弹窗）

---

## 一、六大核心架构铁律

1. **确定性优先于 Prompt（Deterministic First）**：工具可见性遮蔽、防越权、证据完整性校验（拦截无证据猜测与伪造 `[EV-x]`）、高危拦截、16k Token 硬预算与步数上限全部由 Java 双切面五层洋葱拦截链与数据库约束兜底。
2. **通用多语言项目深度故障锁定（Universal Fault Localization）**：
   - **能力分级接入**：支持本地白名单目录一键自动发现（解析 `docker-compose*.yml`、应用配置、日志与包前缀），也支持远端服务配置 **HTTP 日志拉取接口 + 只读 Git 浅克隆沙箱**（无本地盘亦可精准下钻到代码行；未配置时平滑降级走拓扑与指标探活）。
   - **四层深度下钻 + 4 语言去噪堆栈解析**：沿 `dependsOn` 依赖图区分「一级根因节点」与「连带受影响节点」→ 核查 Docker 容器 `ExitCode / OOMKilled` → 插件化 4 语言堆栈解析器（**Java 深度 + Python / Node.js / Go**）过滤构建与框架噪音锁定最底层根异常与 `文件:行号` → 只读截取脱敏后的 **前后 25 行源码/配置上下文**（硬拒绝 `.env* / *.key / *.pem`，统一密钥脱敏与防 SSRF 白名单）。
   - **结构化「故障锁定结论卡（`RcaVerdict`）」**：固化锁定层级（`INFRA_CONTAINER / CONFIG / CODE_LINE / RESOURCE / EXTERNAL_DEP / INCONCLUSIVE`）、置信度、一级根因、连带影响、脱敏代码定位与最小修复动作，在排障演练台顶部高亮呈现并支持点击 `[EV-x]` 展开原始证据。
3. **三入口统一触发与活跃指纹收敛**：支持 **控制台一键深度锁定**、**携带 `projectKey` 的标准告警 Webhook**、以及 **按项目可开关的后台定时巡检**；全部复用 `Redis Lua + RocketMQ Half Message 事务建单 + MySQL uk_active_fingerprint` 活跃指纹收敛，同一持续故障只建 1 单不刷屏。
4. **双形态零信任 HITL 自愈 + `VerifierAgent` 回归验证**：高危修复动作（靶场四域修复 + 通用项目 **本机白名单 Docker `start/restart`** & **远端预登记白名单自愈 Webhook**）在服务端用雪花 ID 固化至 `ops_ticket_action`；前端仅可提交 `APPROVE / REJECT`，改包篡改容器/URL、跨项目或跨工单越权 100% 拦截；代码/配置类问题严禁自动改盘。审批执行后由 `VerifierAgent` 重新探活确认翻绿闭环 `RESOLVED`，未恢复最多受限重查 1 次后转 `MANUAL_REQUIRED`。
5. **控制面 / 探针面 / 数据面四连接池物理隔离**：内置可控四域故障靶场（DB / APP / REDIS / MQ）与平台控制面彻底隔离——靶场连接池 100% 打满时，控制面读写 RT 依然 `< 20ms`。
6. **高可用治理与优雅降级不雪崩**：`Redis Lua 分级水位预留（P0 100% / P1 70% / P2 40%）+ 老化防饥饿限流`、`LlmCircuitBreaker`（含首包 TTFT 超时探测）+ `DeterministicRuleFallbackEngine` 在熔断/限流/密钥不可用时自动降级 `DEGRADED_DONE` 并产出完整结构化 `RcaVerdict` + `ZombieTicketWatchdog` 心跳巡检。

---

## 二、6 模块严格单向依赖拓扑 + 独立前端控制台

```mermaid
flowchart BT
    W["opspilot-web<br/>React 18 / TypeScript / Vite 深色驾驶舱 (Live SSE + Demo 双模 + 结论卡)"]
    B["opspilot-bootstrap<br/>REST / SSE 断线回放 / 通用项目接入&深度探针&自愈适配器 / 定时巡检 / 四域靶场"]
    A["opspilot-agent<br/>AgentRuntime / 双切面五层洋葱 / 混合分诊 & 外部项目锁定 / HITL / Verifier / Watchdog"]
    AL["opspilot-alert<br/>Redis Lua 告警收敛 / MySQL CAS 状态机 / Redisson 布隆读防穿透 / 崩溃租约幂等"]
    R["opspilot-rag<br/>PG16 pgvector HNSW + Jieba 运维词典 GIN 全文 + RRF 混合检索"]
    G["opspilot-gov<br/>Redis Lua 老化防饥饿限流 / TTFT 三态熔断器 / RocketMQ 5.x 任意延时投递"]
    C["opspilot-common<br/>状态机合法跃迁矩阵 / RcaVerdict 契约 / TraceContext / 六边形 SPI 端口"]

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
| `/api/projects` & `/api/projects/{id}` | `GET / POST / PUT / DELETE` | 通用接入项目档案 CRUD（路径白名单 / 防 SSRF / 容器名校验，启动预置 `ragent-local`） |
| `/api/projects/discover` | `POST` | 扫描本地白名单目录自动提取拓扑、依赖边、日志源、语言与业务包前缀 |
| `/api/projects/{id}/status` & `/deep-status` | `GET` | 并发拓扑探活 + 依赖根因归约 + Docker 退出码/OOM + 4 语言去噪根异常 + Git 变更 |
| `/api/projects/{id}/source` | `GET` | 只读截取目标源码/配置脱敏最小窗口（目标行 ±25 行，硬拦截 `.env`/密钥文件） |
| `/api/projects/{id}/diagnose` | `POST` | 一键发起通用项目深度故障锁定，建单入 `InvestigationOrchestrator` 产出 `RcaVerdict` |
| `/api/alerts/ingest` | `POST` | 标准告警 Webhook（兼容可选 `projectKey` 绑定接入项目；Redis Lua + RocketMQ 事务建单收敛） |
| `/api/tickets` / `/api/tickets/{ticketNo}` | `GET` | 工单列表 / 详情（含 `targetProjectId` 与 `rcaVerdictJson`；Redisson 布隆 + 空值缓存防穿透） |
| `/api/tickets/{id}/stream` | `GET` | SSE 实时多 Agent 排障流（支持 `Last-Event-ID` 断线补发、15s 心跳、终态释放） |
| `/api/tickets/{id}/actions` & `/{actionId}/decision` | `GET / POST` | 查询固化审批单 / 零信任提交 `APPROVE` 或 `REJECT` 并触发白名单修复（Docker/Webhook/靶场）与 `VerifierAgent` 复查 |
| `/api/kb/docs` & `/api/kb/search` | `POST / GET` | Markdown SOP 入库（SHA-256 去重）/ PG16 中文双路混合检索调试 |
| `/api/simulator/fault/{DB\|APP\|REDIS\|MQ}/trigger` & `/recover` | `POST` | 一键点燃或恢复内置四域可控故障靶场（`ALL` 一键全恢复） |
| `/api/evidence/tickets/{ticketNo}` | `GET` | 只读结构化证据包（结论卡 + 事件链 + 快照 + 已关联 `signals`，不含原文与指纹，`VIEWER+`） |
| `/api/ingest/{source}` / `/sources` / `/signals` / `/backfill` | `POST / GET` | 语言无关通用信号接入（`jsonlog / otlp(logs+traces) / prometheus / health / docker`）、列表查询与幂等回填 |
| `/api/admin/api-keys` & `/audit` | `GET / POST / PUT / DELETE` | 签发可撤销 API Key（明文一次、库存 SHA-256）、启停、用量统计与调用审计（仅 `ADMIN`） |
| `/api/governance/status` | `GET` | 实时查看限流水位/老化提权统计与三态熔断器状态 |

> **只读 MCP 适配层（`tools/opspilot-mcp/server.py`）**：纯标准库 stdio JSON-RPC，使用 `OPSPILOT_API_KEY`（推荐 `VIEWER` Key）或 `OPSPILOT_TOKEN`，暴露 `get_evidence / list_tickets / get_signals` 三个严格只读工具给外部 AI agent；详见 [docs/五分钟接入.md](docs/五分钟接入.md) 与 [AGENT_HANDOFF.md](AGENT_HANDOFF.md)。

---

## 四、真实量化评测与自动化验收面（全部可一键复现）

详见自动化生成的实测报告：[docs/benchmark-report.md](docs/benchmark-report.md)

| 评测与验收维度 | 实测结果 | 对应验收测试 |
| :--- | :--- | :--- |
| **PG16 中文混合 RAG (20 场景)** | `Hybrid RRF Recall@5 = 20/20 (100.0%)`，`MRR@5 = 0.975`，平均检索耗时 `8.3 ms` | `AIOps20ScenarioOfflineBenchmarkTest` |
| **混合分诊路由器 (单域+复合)** | `20/20 (100.0%)` 精确命中（含词边界防护） | `AIOps20ScenarioOfflineBenchmarkTest` |
| **洋葱证据防线防幻觉** | 无证据 / 伪造 `[EV-99]` 对抗 **100% 拦截，0.0% 幻觉漏出** | `AIOps20ScenarioOfflineBenchmarkTest` / `ExternalProjectOrchestratorVerdictTest` |
| **通用项目自动发现与安全沙箱** | 4 语言堆栈去噪（Java/Python/Node/Go）、远端 HTTP 日志、Git 浅克隆沙箱、`.env` 黑名单与密钥脱敏 **100% 通过** | `TargetProjectDiscoveryAndReducerTest` / `ProjectDeepProbeAndSandboxTest` |
| **三入口触发与定时巡检收敛** | 手动诊断、带 `projectKey` Webhook、后台定时巡检同指纹收敛防刷屏及熔断降级 `RcaVerdict` 全绿 | `ProjectThreeTriggersIntegrationTest` |
| **双形态零信任 HITL 与回归验证** | 20 线程并发仲裁仅 **1 次胜出**；Docker 启停与远端 Webhook 篡改/跨项目/IDOR **0 次放行**；`VerifierAgent` 翻绿闭环 | `HitlZeroTrustAndVerifierIntegrationTest` / `ProjectHitlRemediationAndVerifierIntegrationTest` |
| **告警风暴收敛与读防穿透** | 100 并发同指纹仅建 1 单（`alert_count=100`）；100 次非法扫描布隆 100% 拦截 | `AlertStormAndBloomCacheTest` |
| **限流防饥饿与 TTFT 三态熔断** | 满载压测 P0 放行率 `≥ 95%` 且 P2 老化后 `0` 饿死；熔断自动降级 `DEGRADED_DONE` | `GovernanceRateLimitAndCircuitBreakerTest` |

---

## 五、快速启动与验收（双形态）

### 方式 A · 个人用户：免 Docker 桌面单机版（推荐开箱即用）
1. 下载 Windows 安装包并安装（`OpsPilot_*_x64-setup.exe`），**打开即用、免登录自动进入工作台**——无需安装 Docker、Java、Git 或配置 `.env`，也不用输入任何账号密码。
2. 客户端内置裁剪后端与精简 JRE 17，首次启动自动拉起本地服务（仅绑 `127.0.0.1` 随机空闲端口 `18089~18109`）；桌面端自动生成随机本机凭据，经 Windows DPAPI 加密存于 `secrets.dat` 后注入后端内存并自动换取会话，公开默认弱口令（`admin123/sre123/viewer123`）在单机版已彻底禁用。
3. **数据与备份**：数据与日志存放在 `%LOCALAPPDATA%\OpsPilot\{data,logs}`（卸载软件**不会**删除用户数据；备份只需复制 `data\opspilot.mv.db`）。
4. **LLM Key 填法**：右上角「设置 → AI 模型设置（本地加密）」，Key 经 Windows DPAPI 加密存于 `%LOCALAPPDATA%\OpsPilot\secrets.dat`，仅注入后端进程内存；未填写时排查自动用规则兜底。
5. **巡检口径**：桌面单机版**只在软件运行期间自动巡检**（关窗到托盘继续运行，退出软件即停止）；需要 7×24 小时无人值守巡检、PG16 pgvector RAG 或团队协作请用下方 Docker 版。
6. **可选从 MySQL 导入**：管理员登录后在「设置 → 从已有 MySQL 导入（可选）」填写源库连接，源库只读不动，12 表行数与抽样 JSON 哈希核对通过后重启生效（失败自动回滚并保留原库备份）。

### 方式 B · 服务器 / 团队：Docker Compose 版（7×24 巡检与全中间件）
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
   *(前端内置 Live / 互动演示双模切换，无需启动后端亦可预览完整排障流、项目接入、故障锁定结论卡与 HITL 审批闭环)*
5. **全栈容器一键启动（含前端多阶段构建 + Nginx 网关）**：
   ```powershell
   docker compose up -d --build
   ```
   浏览器访问 `http://127.0.0.1`（演示档 `http://127.0.0.1:18088`）。**Docker / 团队版保留 RBAC 登录**：默认本地体验账号定义于 `.env.example` / `application.yml`——`admin / admin123`（全部权限）、`oncall-sre / sre123`（诊断与人工审批）、`viewer / viewer123`（只读）——**上线或局域网/公网暴露前必须在 `.env` 修改全部默认密码与 `OPSPILOT_JWT_SECRET` / `OPSPILOT_WEBHOOK_SECRET`**。详细说明见 `README-PHASE1.md`，桌面端打包见 `opspilot-desktop/README.md`，云端部署/信号接入/端口口径（18088 演示栈 · 80 标准栈 · 8080 仅本机直跑）见 `docs/云端部署.md`。
