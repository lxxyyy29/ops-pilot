# Spec：通用项目接入与深度故障锁定（Universal Fault Localization）

> **对齐状态**：已通过 `/grill-me` 完成全部 5 个核心架构分支对齐（2026-12-16）。

## Problem Statement（问题）

当前 OpsPilot 在“内置四域故障靶场”中已经具备“指标探针定位具体资源对象 → 零信任 HITL 审批修复 → VerifierAgent 回归验证”的闭环能力，但在对接**真实外部项目**时存在三个核心短板：

1. **硬编码绑定单一项目**：目前的外部接入逻辑写死了本地 Ragent 的 9 个端口、日志路径与 4 篇 SOP，换一个项目（例如 12306、Python/Node/Go 服务或云端测试项目）就必须改 Java 源码，无法通用接入。
2. **只给排障思路，未能真正锁定故障根因**：当前外部巡检仅做端口存活探测 + 末尾关键字行扫描，再用静态模板拼装“离线清单 + SOP 标题”，绕过了多智能体推理大脑：
   - 多个组件同时不可达时，无法沿依赖关系区分**一级根因节点**与**被连带拖垮的下游节点**；
   - 无法分辨容器离线是因为**人工停机（ExitCode 0）**、**内存溢出被杀（OOMKilled / ExitCode 137）**还是**启动报错退出（ExitCode 1）**；
   - 无法从混杂 Maven/框架噪音的日志中抽取出最底层的 **`Caused by:` 根异常与业务代码 `文件:行号`**，也无法反查对应的脱敏源码片段或配置项。
3. **与核心六边形架构割裂成“两张皮”**：外部项目诊断目前绕开了 `InvestigationOrchestrator`、双切面五层洋葱拦截链、`EvidenceLedger`、零信任 HITL 审批与 `VerifierAgent`，既无法复用证据防线防幻觉，也无法在确认根因后通过安全审批完成一键恢复与复查。

---

## Solution（方案）

将“写死的 Ragent 监控页”升级为 **「通用项目接入与深度故障锁定中心」**，让绝大多数本地或远端项目（Java/Spring Boot、Python、Node.js、Go、Docker Compose 微服务）只需登记一份**通用项目档案**即可零侵入接入，并彻底复用 OpsPilot 多智能体大脑、告警收敛与零信任自愈闭环：

1. **能力分级接入（本地深度全开 + 远端完整支持）**：
   - 本地项目填根目录即可一键自动发现 `docker-compose*.yml`、应用配置、日志文件与业务包前缀；
   - 远端/云服务器项目支持填 **远端日志 HTTP 拉取接口** 与 **只读 Git 仓库地址**（平台按白名单浅克隆到隔离只读沙箱目录），无本地盘也能下钻到异常栈与具体源码行；未配置本地/Git 源时自动平滑降级走网络拓扑与标准指标探测。
   - 原有 Ragent 降格为系统启动时自动预置的第一个默认项目档案（`ragent-local`）。
2. **三入口统一触发与防刷屏收敛**：
   - **手动一键深度巡检**：在控制台随时对指定项目发起诊断；
   - **标准化告警 Webhook**：外部项目/Prometheus/Alertmanager 携带 `projectKey` 推送至统一告警入口自动建单锁定；
   - **后台定时巡检**：按项目配置开关与巡检周期自动探测，发现异常后携带确定性指纹走既有 `Redis Lua + MySQL uk_active_fingerprint` 活跃指纹收敛，同一故障持续期间仅建 1 张工单，绝不刷屏。
3. **跨语言通用深度下钻探针 + 严密安全沙箱**：
   - 统一抽象 **日志采集源（本地文件 / Docker 容器日志 / 远端 HTTP 日志接口）** 与 **源码源（本地白名单路径 / 远端 Git 浅克隆沙箱）**；
   - **SPI 插件化多语言堆栈解析器**：第一期支持 **Java/Spring Boot 深度解析**（嵌套 `Caused by:` + 业务包首帧 + 过滤 Maven/Spring 噪音）与 **Python / Node.js / Go 通用堆栈与 `文件:行号` 提取**；
   - **最小精准上下文 + 强制脱敏**：喂给大模型仅包含根异常栈 + 报错位置前后 25 行源码 + 相关配置段；硬拒绝 `.env* / *.key / *.pem`；密钥/Token/认证头统一掩码；远端 URL 走防 SSRF 白名单。
4. **统一回归多智能体大脑与结构化「故障锁定结论卡」**：
   - 外部项目诊断正式建单并进入 `InvestigationOrchestrator`，走双切面五层洋葱拦截链与 `[EV-x]` 证据防线（LLM 熔断时平滑降级 `DEGRADED_DONE`），持久化并在前端时间线顶部高亮展示结构化 `RcaVerdict`（锁定层级、置信度、一级根因对象、连带影响、脱敏代码/配置定位、最小闭环动作）。
5. **双形态零信任 HITL 自愈与自动回归验证**：
   - 支持 **本机 Docker 容器 `start / restart`** 与 **远端项目预登记白名单自愈 Webhook** 两种基础设施恢复动作；
   - 所有执行参数固化于 `ops_target_project` 与 `ops_ticket_action`，前端仅可提交 `APPROVE / REJECT`，服务端校验通过后执行并交由 `VerifierAgent` 复查翻绿；代码/配置类问题严格只输出精确行号修改建议，绝不自动改盘。

---

## User Stories（用户故事）

1. 作为开发者，我想要在控制台输入本地项目目录一键「自动发现」，或填写远端服务的 URL、日志 HTTP 接口与只读 Git 仓库地址完成接入，以便把 Ragent、12306、云端微服务都纳入同一套 OpsPilot 管理。
2. 作为开发者，我想要在控制台管理多个已接入项目（新增、编辑、切换、删除、开关定时巡检），并开箱即见预置的 Ragent 档案。
3. 作为值班 SRE，我想要通过手动一键巡检、外部告警 Webhook（带 `projectKey`）或后台定时巡检三种方式自动触发深度排障，且同一持续故障自动合并收敛为 1 张工单，不被告警刷屏。
4. 作为值班 SRE，我想要在多组件同时离线时，平台沿 `dependsOn` 依赖图自动标出「一级根因节点」与「连带受损节点」，并明确展示离线容器是手动停机（ExitCode 0）、OOM 被杀（ExitCode 137）还是启动报错退出（ExitCode 1）。
5. 作为全栈/后端开发者，无论接入的是 Java（如 Ragent 主服务）、Python（如 LightRAG）、Node.js 还是 Go 项目，我都想要平台自动过滤构建与框架噪音，直接锁定最底层根异常和业务代码的 `文件:行号`，并附上脱敏后的前后 25 行源码与相关配置段。
6. 作为安全合规负责人，我想要源码与日志取证严格遵守路径白名单、远端 URL 防 SSRF 白名单、`.env`/密钥文件黑名单与统一正则脱敏，且仅送最小必要上下文给外部大模型，防止目录穿越与机密泄露。
7. 作为值班 SRE，我想要在排障演练台顶部一眼看到结构化的「故障锁定结论卡」（锁定层级、一级根因、连带影响、证据 `[EV-x]`、精准修复建议），不再在长段文字里人工翻找答案。
8. 作为值班 SRE，当根因锁定为离线容器或可自愈的远端服务故障时，我想要在工单内收到零信任 HITL 审批卡片，点击「批准执行」后服务端按档案白名单拉起容器或调用预登记自愈 Webhook，并由 `VerifierAgent` 自动复查节点翻绿。
9. 作为值班 SRE，当外部大模型熔断（`OPEN`）或未配置 API Key 时，通用项目诊断依然能通过确定性规则引擎产出带 `[EV-x]` 证据和结构化 `RcaVerdict` 的降级报告（`DEGRADED_DONE`）。

---

## Implementation Decisions（实现决策）

### 1. 架构决策：彻底消除“两张皮”，统一并入六边形核心引擎

- **新 SPI 端口（位于公共契约层）**：
  - `ProjectProbePort`：统一封装通用项目的 6 类只读下钻探针（拓扑与依赖归约、容器运行态与日志、统一多源日志与 4 语言异常栈提取、本地/Git 沙箱源码与配置快照、Git 近期变更、可选 Actuator/指标）；
  - `ProjectRemediationPort`：统一封装受白名单约束的基础设施恢复动作（本机 Docker `start / restart`、远端预登记自愈 Webhook 调用）。
- **多语言堆栈解析 SPI（`StackTraceParser`）**：
  - 按语言可插拔注册，第一期内置 4 个实现：`JavaStackTraceParser`（深度支持嵌套 `Caused by:`、业务包前缀匹配与 Maven/Spring 帧降噪）、`PythonStackTraceParser`（`Traceback` 最末帧与根异常）、`NodeStackTraceParser`（V8 `at fn (file:line:col)`，过滤 `node_modules`）、`GoStackTraceParser`（`panic:` / goroutine 栈与 `file.go:line`），外加通用 `GenericErrorBlockParser` 兜底。
- **复用核心编排与拦截链**：通用探针工具注册进 `ReadOnlyToolkitRegistry`，恢复工具注册进 `RemediationToolRegistry`，所有诊断工单进入 `InvestigationOrchestrator`，全量复用双切面五层洋葱拦截链、`EvidenceLedger`、限流熔断降级、零信任 HITL 双表 CAS 与 `VerifierAgent`。

### 2. 数据模型与 Schema 变更（MySQL 控制面库）

1. **新增表 `ops_target_project`**（通用接入项目档案）：
   - `id`（主键）、`project_key`（唯一标识，如 `ragent-local`、`12306-local`）、`display_name`、`project_type`（`JAVA_SPRING` / `PYTHON` / `NODE` / `GO` / `DOCKER_COMPOSE` / `GENERIC`）
   - 源码配置：`source_mode`（`NONE` / `LOCAL_PATH` / `REMOTE_GIT`）、`repo_root`（本地白名单路径）、`git_repo_url`、`git_branch`、`base_package`（业务包/源码目录前缀）
   - 拓扑与运行态：`topology_json`（服务节点、端口/HTTP 健康 URL、容器名、`dependsOn` 有向依赖边）
   - 日志与探针：`log_sources_json`（支持 `LOCAL_FILE`、`DOCKER_CONTAINER`、`REMOTE_HTTP_TAIL` 三种类型及认证头引用名）、`probe_config_json`（可选 Actuator / 指标端点）
   - 定时巡检与自愈：`patrol_enabled`（默认 `false`）、`patrol_interval_sec`（默认 `60`）、`remediation_webhooks_json`（白名单自愈 Webhook 列表：动作名、目标组件、URL、方法、固定体模板）
   - 通用字段：`enabled`、`create_time`、`update_time`
2. **扩展表 `ops_ticket`**（向后兼容历史数据）：
   - `target_project_id`（`BIGINT NULL`，内置四域靶场工单保持 `NULL`）
   - `rca_verdict_json`（`TEXT NULL`，存储结构化「故障锁定结论卡」）

### 3. 结构化「故障锁定结论（RcaVerdict）」契约

```json
{
  "lockLevel": "INFRA_CONTAINER | CONFIG | CODE_LINE | RESOURCE | EXTERNAL_DEP | INCONCLUSIVE",
  "confidence": "HIGH | MEDIUM | LOW",
  "primaryRootCause": {
    "target": "ragent-postgres (:5432) 或 OrderService.java:142 或 spring.datasource.url",
    "summary": "一句话明确结论，必须引用 [EV-x]",
    "evidenceIds": ["EV-1", "EV-2"]
  },
  "cascadingImpacts": [
    "Ragent 主服务 (:9090) 因上游 PostgreSQL (:5432) 不可达导致启动期数据源初始化失败"
  ],
  "codeOrConfigLocation": {
    "language": "JAVA | PYTHON | NODE | GO | CONFIG",
    "file": "相对项目根路径（可空）",
    "line": 142,
    "snippet": "脱敏后的前后 25 行只读上下文（可空）"
  },
  "recommendedAction": {
    "type": "HITL_CONTAINER_START | HITL_REMOTE_WEBHOOK | CODE_FIX | CONFIG_FIX | MANUAL_CHECK",
    "summary": "最小可执行处置建议"
  }
}
```

### 4. 安全边界与防误判护栏（硬约束）

- **本地路径与 Git 沙箱**：
  - 服务端配置 `opspilot.workspace.allowed-roots`（允许读的本地项目白名单根目录）与 `opspilot.workspace.git-sandbox-dir`（远端 Git 浅克隆隔离目录）；
  - 任意文件读取前强制规范化真实路径校验，禁止 `..` 与软链接逃逸；远端 Git 仅允许 `https://` 或白名单协议，执行 `git clone --depth 1` / `git fetch --depth 1`（严格参数数组 + 超时限制 + 磁盘上限）。
- **远端 HTTP 防 SSRF 护栏**：
  - 远端日志拉取接口与自愈 Webhook 仅允许 `http` / `https`，禁止云元数据敏感地址（如 `169.254.169.254`）与未在项目档案白名单中登记的任意主机；认证凭证通过服务端环境变量键名引用，绝不明文落库或回传前端。
- **最小上下文与统一强制脱敏**：
  - 硬拒绝读取 `.env`、`.env.*`、`*.key`、`*.pem`、`*.p12`、`id_rsa`、`*secret*`；
  - 源码读取严格截取报错行前后各 25 行（总窗口 ≤ 51 行），日志读取限定尾部窗口（如 256KB）；
  - 所有文本进入 `EvidenceLedger` 前统一过脱敏过滤器，将 `password`、`secret`、`api-key`、`token`、`Authorization`、JDBC/Redis 连接串凭证全部替换为 `***REDACTED***`。
- **Docker CLI 防注入与白名单**：
  - 全部通过参数数组执行，严禁 shell 拼接；容器名必须匹配安全正则且登记在当前项目 `topology_json` 内；强制超时与输出字节截断。
- **确定性拓扑根因归约与三入口指纹收敛**：
  - 沿 `dependsOn` 依赖图自动判定：离线组件中“所有下游依赖均在线或无依赖”者优先标为 `rootCauseCandidate`，其上游连带离线节点归入 `cascadingImpacts`；
  - 定时巡检发现异常时生成确定性指纹 `patrol:{projectKey}:{sortedRootCauseIds}`，复用既有告警收敛引擎（Redis Lua + MySQL `uk_active_fingerprint`），确保持续故障只建 1 单、恢复前不重复触发。

### 5. API 契约概览

- `GET /api/projects`：查询已接入项目列表（含预置 `ragent-local`）
- `POST /api/projects/discover`：扫描本地白名单目录自动提取拓扑、依赖、日志、语言与包前缀草案
- `POST /api/projects` / `PUT /api/projects/{id}` / `DELETE /api/projects/{id}`：项目档案增删改（校验路径、URL 与容器白名单）
- `GET /api/projects/{id}/status`：并发探测拓扑 + 依赖根因归约 + 容器运行态摘要 + 去噪后的结构化根异常预览
- `POST /api/projects/{id}/diagnose`：手动触发深度诊断并建单进入 `InvestigationOrchestrator`
- `POST /api/alerts/ingest`（扩展兼容）：支持可选字段 `projectKey`，命中已接入项目时自动绑定 `target_project_id` 并路由至通用深度诊断

### 6. 前端交互决策

- 左侧导航原「接入项目：Ragent」升级为 **「项目接入与诊断」**：
  - 顶部项目切换栏 + 「接入新项目」弹窗（支持「本地目录一键自动发现」与「远端服务 / 日志 URL / Git 仓库 / 自愈 Webhook / 定时巡检」配置表单）；
  - 主区展示组件拓扑网格（徽章区分「疑似一级根因」与「连带受影响」、容器 `ExitCode/OOM` 状态）与去噪后的多语言根异常块预览；
  - 排障演练台时间线顶部新增 **「故障锁定结论卡」**（展示锁定层级、置信度、一级根因、连带影响、脱敏前后 25 行代码/配置定位、`[EV-x]` 证据跳转及 HITL 审批卡片）。

---

## Testing Decisions（测试决策）

- **测试原则**：只测外部可观测行为与安全边界，不耦合内部实现细节；核心状态机、收敛与 HITL 走真容器集成测试，文件系统、Docker CLI、远端 HTTP 与 Git 浅克隆使用临时目录与本地受控测试桩（Mock/Embedded HTTP）验证。
- **核心验收测试面**：
  1. **档案管理与自动发现**：目录自动发现（含 `docker-compose` 与 `application.yml`）、项目 CRUD、路径白名单越权拦截、URL 防 SSRF 拦截；
  2. **多源探针与 4 语言堆栈解析**：Java 嵌套 `Caused by:` + Maven 噪音过滤 + GBK/UTF-16 解码；Python / Node.js / Go 堆栈 `文件:行号` 精确提取；远端 HTTP 日志拉取与 Git 浅克隆沙箱源码读取；`.env` 黑名单与密钥脱敏 100% 生效；
  3. **三入口触发与编排降级**：手动诊断、带 `projectKey` 的 Webhook 建单、定时巡检活跃指纹防刷屏收敛；正常 AI 路径与 LLM 熔断降级路径均产出带 `[EV-x]` 的结构化 `RcaVerdict`；
  4. **双形态零信任 HITL 自愈与回归验证**：本机 Docker 启停与远端白名单 Webhook 均受零信任审批拦截（篡改目标容器/URL 或跨工单越权 100% 拒绝）；审批执行后由 `VerifierAgent` 复查翻绿闭环 `RESOLVED`。
- **仓库已有同类测试参考（Prior Art）**：
  - 端到端垂直切片测试、告警风暴收敛测试、零信任 HITL 与 `VerifierAgent` 集成测试、限流熔断规则降级测试、20 场景离线评测测试。

---

## Out of Scope（不做什么）

1. **不做 Kubernetes 集群原生对接**（K8s Pod / Event / Deployment Watch 与 Rollout）。
2. **不做分布式链路追踪后端查询**（SkyWalking / Jaeger / Tempo）。
3. **不做自动修改目标项目源码或自动提交 Git PR**——代码/配置类问题严格只输出精确行号修改建议，绝不写盘修改目标仓库。
4. **不做跨主机 SSH 远程登录执行任意 Shell 命令**——远端自愈仅限预登记白名单 HTTP Webhook。
5. **不做多租户 RBAC 权限体系**——沿用现有 `X-Operator` 审计头与服务端白名单机制。

---

## Further Notes（其他备注）

- **与内置四域靶场共存关系**：内置四域靶场（DB / APP / REDIS / MQ）与混沌实验室完整保留，专注高并发一致性与资源瓶颈压测演练；通用项目接入中心专注真实外部多语言项目（本地或远端）的零侵入深度故障锁定，两者共享同一套多智能体编排、洋葱护栏、HITL 与 SSE 引擎。
- **Git 归档提示**：`.scratch/` 目录当前未在 `.gitignore` 中排除；如需仅留本地协作文档，可按需加入 `.gitignore`，否则随仓库归档便于跨会话追溯。
