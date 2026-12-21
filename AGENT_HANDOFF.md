# OpsPilot 交接说明（给其他 Agent 看）

更新：2026-12-21（**`1.5.0`**：修桌面 WebView 不吃 agent 点击/输入、接入页点不进去。下方 1.4.0 段保留作历史，如冲突以 1.5.0 段为准）。

## 当前最新状态（2026-12-21 · `1.5.0` · 先读这一段）
- **根因判断**：用户手点正常、Muse（UIA/合成输入）点/打不进去——WebView2 默认不建无障碍树，自动化找不到/调用不了控件；且启动后主窗口未主动聚焦，键盘输入落空；导航按钮可访问名含描述+短标签重复文本，精确匹配失败。
- **修复**：① `tauri.conf.json` 窗口 `focus:true` + `additionalBrowserArgs` 保留 wry 默认参数并加 `--force-renderer-accessibility`（强制 Chromium 建无障碍树，UIA 可见可调用）；② Rust `setup` 末尾 `show_main_window` 显示并聚焦；③ 主导航/接入页分区页签/「接入新项目」加干净 `aria-label`+`data-testid`（nav-projects、access-tab-* 等），登录/设置/扫描路径输入框加 `aria-label`；④ CSS 子元素 `pointer-events:none`，点击命中恒为按钮本身；⑤ hash 深链 `#/projects`（及 command/chaos/resilience）直达对应页、视图与 hash 双向同步，Alt+1~4 保留。
- **版本**：全线 1.4.0→1.5.0（根 pom+6 子模块、web/desktop package.json 与 lock 头部、tauri.conf、Cargo.toml/lock、compose 镜像标签）。1.4.0 已推 main（91427e3）并建 v1.4.0 tag。
- **验证**：见本轮汇报（web 构建/静态检查）；桌面实机需装 1.5.0 后由 agent 实点接入页验证，装前不能宣称已实测通过。
- **下一步**：推 main → 建 v1.5.0 tag 云端打包 → 用户更新（1.4.0 起可一键更新）→ agent 实点 `#/projects`/导航/输入框验证 → 继续 cloud-py-api 接入与 10 类项目实测。

## 当前最新状态（2026-12-21 · `1.4.0` · 先读这一段）
- **真一键自动更新**：此前检查更新只跳下载页。现桌面端「设置 → 关于与更新」发现新版可点「立即更新」：Rust 命令 `download_and_install_update`（`opspilot-desktop/src-tauri/src/lib.rs`）只接受 `https://github.com/lxxyyy29/ops-pilot/releases/download/` 下 `-setup.exe` + 64 位 SHA256（前端取 GitHub API 资产 `digest`），PowerShell `Invoke-WebRequest` 下载到 TEMP、`Get-FileHash` 校验（不符删包报错）、隐藏 helper 等本进程退出后 NSIS `/S` 静默安装并拉起新版；URL/摘要/路径全经环境变量传，不拼脚本防注入。前端 `desktopBridge.installUpdate` + `SettingsModal` 立即更新按钮（Web 端/缺 digest 退回前往下载）；web 新增直依赖 `@tauri-apps/api ^2.13.0`（lock 已有该传递依赖 2.13.0，lock 根依赖已同步，`npm ci` 口径一致）。未用官方 tauri-plugin-updater：其签名私钥须进 GitHub Secrets 才能出包，当前无设置通道、强接会让 release 打包失败；待能设 Secrets 时可迁移。
- **cloud-py-api 接入继续**：新增 `examples/cloud-py-api/forward.py`（纯标准库）：周期拉云端 `/health`+`/metrics` 转发 `POST /api/ingest/{health,prometheus}`（`TARGET_BASE`/`OPSPILOT_BASE`/`OPSPILOT_API_KEY`，`--dry-run` 干跑）。2026-12-21 VM 实测：正常 `health 200 status=ok`；故障注入 `/fault/on` 后 `503 status=fault`（适配器判 ERROR）；`/fault/off` 恢复 200。本地演示栈真转发落库/建单关联仍待桌面更新后在用户电脑验证（VM 连不到本地 18088）。
- **版本**：全线 1.3.0→1.4.0（根 pom+6 子模块、web/desktop package.json 与 lock 头部、tauri.conf、Cargo.toml/lock、compose 镜像标签）。
- **验证（诚实标注）**：克隆内容触发执行风险检查，未在克隆内跑构建/单测；静态验证见本轮汇报（JSON 合法、括号配平、版本残留、密钥扫描）；forward.py 已对云端真服务 dry-run + 故障注入往返实测通过。Rust/TS 以推送后 GitHub CI + release 打包为准；一键更新需装上 1.4.0 后等下一版实测（1.3.0 升 1.4.0 仍手动下载一次）。
- **下一步**：推 main → 建 v1.4.0 tag 云端打包 → 用户更新桌面版 → 本地演示栈跑 forward.py 真转发验落库/关联/证据 → 继续 10 类项目实测（cloud-py-api 至少 3 天）。


## 当前最新状态（2026-12-21 · `1.3.0` · 先读这一段）
- **桌面直连点不动根因与修复**：后端容器 8080 不映射宿主机，桌面端旧默认指 `http://127.0.0.1:8080`，健康探测必失败且只弹 toast、停在演示模式，看起来像点不动。修复：未手动配置时自动探测 `18088`（演示栈）→`8080`（本机直跑）→`80`（标准栈）命中即用（仅内存不落盘）；连不上时打开连接设置并说明该填什么；设置页测试连通性直接探测输入地址并给出失败原因，不再先写存储。端口口径全仓统一：18088=演示栈 Web、80=标准栈 Web、8080=后端进程（仅本机直跑监听）。
- **接入新项目补入口**：项目表单新增私有仓库只读令牌（`Input.Password`，只写不回显；服务端 `git_token_cipher` 列 AES-256-GCM 密文落库，复用 `NotifyCrypto`；DTO 只回 `gitTokenConfigured`；克隆经 `GIT_CONFIG_*` 环境变量注入 `http.extraHeader`，不进命令参数/日志/`.git/config`；`GIT_TERMINAL_PROMPT=0` 防无令牌挂起；编辑留空不修改、勾选可清除；演示模式不保存明文）。新增服务器信号配置（serverBaseUrl/health/logs/metrics/ingestSource/collectMode PUSH·PULL/intervalSec，落 `signal_config_json`，URL 走 SSRF 校验；PULL 自动派生 probeConfig 与 REMOTE_HTTP_TAIL 日志源；表单含连通性自检）。加密主密钥 `OPSPILOT_NOTIFY_ENCRYPTION_KEY` 已补 application.yml/.env.example（留空回退 JWT secret，定了别换）。
- **文档**：新增 `docs/云端部署.md`（两种形态、规格、域名/HTTPS/反代 SSE、防火墙、桌面填公网地址、`.env` 必改清单含 LLM Key 位置、PUSH 持续转发 cron 示例与 PULL 拉取、私有令牌、排障表），README/五分钟接入/桌面 README 已链入并统一端口口径。
- **版本**：全线 1.2.0→1.3.0（根 pom+6 子模块、web/desktop package.json 与 lock 头部、tauri.conf、Cargo.toml/lock、compose 镜像标签）。
- **验证（诚实标注）**：本轮 VM 克隆内容触发执行风险检查，未在克隆内跑构建/单测；只做静态验证（改动文件括号配平、JSON 合法、引用完整性、密钥扫描）。新增单测 `ProjectGitTokenEnvTest`（3 例）；`.github/workflows/ci.yml` 因连接器无 workflows 权限推送 403 未入远端（PC 本地已改，待有权限时补推），故该测试暂不在 CI 非 Spring 列表、只随 test-compile 编译，**以推送后 GitHub CI 结果为准**；桌面直连需 v1.3.0 打包更新后在用户电脑实测（演示栈起着时点直连应自动命中 18088 进登录）。
- **下一步**：推 main → 建 v1.3.0 tag 云端打包 → 更新桌面版实测直连 → 按下方 10 类项目实测计划推进（cloud-py-api 为第 1 种）。

## 历史状态（2026-12-21 · `1.2.0`）
- **已完成**：
  - 新增 K8s Events 适配器 `K8sSignalAdapter`（`source=k8s`，`@Component` 自动注册，`GenericIngestController` 未改，第 7 类适配器）：兼容 core v1（`involvedObject`+`message`）与 events.k8s.io/v1（`regarding`+`note`），单条/数组/`List.items`/NDJSON/watch 包装；`OOMKilling`→`FATAL`，`Warning` 且 `BackOff`/`CrashLoopBackOff`/`FailedScheduling`/`Unhealthy`/`FailedMount`/`ImagePullBackOff`/`ErrImagePull`/`Evicted` 等→`ERROR`，其余 `Warning`→`WARN`，`Normal`→`INFO`；服务名取 `app`/`app.kubernetes.io/name` 标签，缺失去 Pod 哈希后缀，再缺失 `namespace/kind`；属性白名单（`reason/namespace/kind/name/count/action/reportingComponent`），不透传全部 labels/annotations；垃圾载荷跳过不抛异常。竞品依据：Datadog / Grafana 均把 K8s 事件作一等信号源，此前缺平台层证据。
  - 单测 `SignalAdapterTest` 新增 4 例（`k8sOomKillingFatal` / `k8sCrashLoopBackOffErrorAndServiceFromPodName` / `k8sNormalInfoAndListItems` / `k8sGarbageSkippedAndNdjson`），该测试类已在 `.github/workflows/ci.yml` 非 Spring 单测列表内，无需改 CI。
  - 版本全线 `1.1.0`→`1.2.0`：根 `pom.xml`（`version`+`opspilot.version`）、6 子模块 parent、`opspilot-web`/`opspilot-desktop` 的 `package.json` 与 `package-lock.json` 头部、`tauri.conf.json`、`Cargo.toml`、`Cargo.lock` 的 `opspilot-desktop` 条目、`docker-compose.yml` 镜像标签 `opspilot-web:1.2.0`；`tools/opspilot-mcp/server.py` 已是 `1.2.0`（MCP 版本与产品版本本轮恰好一致），未改。
  - 文档：`docs/五分钟接入.md` 补 k8s 接入行+curl 示例；`docs/改造计划.md` 更新进度（1.2.0、7 类适配器、竞品学习与 `2.0` 规划）。
- **已验证**：VM 便携 JDK 17 + Jackson 2.17.2 真编译 `K8sSignalAdapter`+SPI（Spring `@Component` 用桩注解），等价断言 main **39/39 通过**（OOM FATAL/标签服务名/敏感标签不透传、CrashLoop ERROR/Pod 哈希去后缀、List 三态、垃圾跳过、NDJSON/数组/watch）；改动文件括号配平与版本残留静态检查通过（见下）。
- **未完成 / 未验证**：本轮**已推送 GitHub（`163cec3`，20 文件，推送前密钥扫描干净）；未建 tag、未打包/更新桌面安装包**（连接器无建 tag/release 工具）；本机 `mvn` 全量单测未跑（PC 无 shell 通道、凌晨不抢 GUI），预期 CI 非 Spring 单测由 49 增至 53；Docker 实跑 k8s 接入未验（无真实集群，用 `kubectl get events -A -o json` 转发验证待有集群时补）。
- **下一步**：推送 1.2.0 并建 `v1.2.0` tag 触发云端打包更新桌面版（旧版保留可回滚）；之后按 `docs/改造计划.md` 推进月底 `2.0` 大版本（API Key 配额+OTLP Metrics+前端拆分）。
- **下个版本必补（2026-12-21 用户定，新客户视角实测缺口）**：补一页「云端部署」说明（建议 `docs/云端部署.md` 并链入 README/五分钟接入）：服务器规格、域名/HTTPS、防火墙端口、反代、桌面填公网地址、`.env` 必改清单（含 LLM Key 填哪）、云端项目信号持续转发（定时/常驻采集，非一次性 curl）、排障（连不上/401/端口占用）。背景：现说明只写清本机直连，compose 默认绑 127.0.0.1 云端照抄外网连不上；桌面直连端口 8080/80/18088 三处说法不一，下个版本统一口径。
- **下版主要任务（2026-12-21 用户定，优先于堆功能；同日方向纠正，以本条为准）**：用真实云端案例端到端测试软件，并根据结果调整方向。**正确形态**：把**其他不同类型项目**部署到用户 Google Cloud 服务器上，用**本地 ops 软件连接测试/排查**（不是把 ops-pilot 后端部署到云端当主线）。服务器规格 **4 核 16G**（e2-standard-4 量级），费用控制在 **$300 赠金内、不超支、不让用户自付**（赠金 2027-02-21 到期；开通/升级/清理遵守既有承诺，到期前删光、不扣卡；超赠金方案不选）。**测试项目选型**：优先从用户仓库/本地项目里选，也可在 GitHub 找**类型不同**的项目（覆盖不同语言/框架/部署形态，如 Java、Python/Django、Node、Go、Docker/K8s、数据库依赖型等），逐个部署到云服务器、接入信号（日志/告警/健康/Docker 等）、本地 ops 连接验证：接入→信号落库→建单/关联→证据链→排查结论全链路是否真有效果；每个项目记录卡点、误报/漏报与新客户上手耗时，**根据测试结果优化/调整方向**（砍/改/补），结论写回本文件与 `docs/改造计划.md`。配套必补入口：接入新项目时可填私有仓库令牌（只存哈希/加密、不进日志与证据链、最小只读权限）与服务器信号配置（目标地址/API Key/采集方式/连通性自检），现软件无此入口、只填 Git 仓库等于只登记名字、无授权无信号排查不了（2026-12-21 用户实测指出）。
- **10 类项目实测计划（2026-12-21 用户定）**：选 **10 种类型**项目测试，覆盖不同语言、不同架构、不同用途（如 Java 单体、Python/Django、Node 前后端、Go 微服务、PHP、.NET/Ruby 等语言差异，单体/微服务/容器化/K8s/数据库依赖/消息队列等架构差异，Web/电商/后台管理/API 网关/数据处理等用途差异；优先用户仓库、不足 GitHub 补）。每个项目认认真真、仔仔细细测，**至少测 3 天**（部署到云服务器、接入信号、本地 ops 连接排查，含正常/异常/故障注入与恢复观察），记录卡点、误报/漏报、上手耗时与优化项；**每次测完更新一个小版本**，若改动实在太多可升大版本。10 个项目串行约 30 天，注意与赠金 2027-02-21 到期、每月大版本节奏对齐，超赠金不自付。
- **风险**：Pod 哈希去后缀为保守规则，自定义命名（如末段恰为 5 位字母数字混合的真实服务名）可能被误剥，已用「Deployment 双段哈希 / Job 单段字母数字混合」双条件收窄且有单测覆盖 `redis-cache` 不误剥；`count` 非正整数时丢弃该属性不报错。
- 下方 2026-12-20 状态段及各轮记录保留作历史追踪，**如与本段冲突，以本段为准**。

## 历史状态（2026-12-20 17:35 · `1.1.0`）
- **版本与远端**：全仓版本统一 **`1.1.0`**；本地 `main` 已线性提交 P0-1 ~ P1-4，tag `v1.1.0`（`6da6cb4`）在远端，待确认是否 `git push`。
- **已落地能力（相对 `v0.2.2`）**：
  - 只读证据 API：`GET /api/evidence/tickets/{ticketNo}`（含 `signals`，不暴露 `alertPayload` 与内部指纹，`VIEWER+`）
  - 语言无关通用接入（5 适配器）：`POST /api/ingest/{jsonlog|otlp|prometheus|health|docker}`（`otlp` 支持 Logs + **Traces**；`prometheus` 解析 `{label}` 提 `serviceName` 且 `up 0`→`ERROR`；`docker` 支持 `oom/die/unhealthy`）；`GET /api/ingest/sources`（`VIEWER+`）、`GET /api/ingest/signals`（`service`/`unlinkedOnly` 可选）、`POST /api/ingest/backfill` 幂等回填
  - 信号自动关联与表初始化：ERROR/FATAL 且同服务唯一活跃工单才挂 `ticket_id`；`SignalSchemaInitializer` 启动幂等 `CREATE TABLE IF NOT EXISTS`
  - API Key 管理与审计（`ADMIN`）：`/api/admin/api-keys` 签发（明文一次、库存 SHA-256）/列表统计/启停/删除/`GET /audit`；`ApiKeyAuthenticationFilter` 角色白名单归一化
  - 只读 MCP 服务：`tools/opspilot-mcp/server.py`（`1.1.0`），支持 `OPSPILOT_API_KEY` 与 `OPSPILOT_TOKEN`，暴露 `get_evidence` / `list_tickets` / `get_signals`（零写工具），兼容 UTF-8 BOM 与非法 JSON `-32700`
  - 前端接入中心（白话中文 + 括号术语）：`AgentTimelineStage` 展示工单关联外部信号；`SignalAndKeyHub` 嵌入 `ProjectAccessView`（「项目监控与拓扑」｜「通用信号接入」｜「AI 凭证与审计」），保持 `Alt+1~4` 不变
  - CI 与文档：`.github/workflows/ci.yml` 已纳入全部 4 个新单测类；`docker-compose.yml` 镜像同步 `opspilot-web:1.1.0`；`Cargo.lock` 已同步 `1.1.0`
- **已验证（2026-12-20 P0-1 实测补充）**：
  - CI 非 Spring 单元测 `38/38` 通过；`opspilot-web` `npm run build`（含 PWA `sw.js`）通过；MCP 握手/`tools/list`/`ping`/BOM/非法 JSON/缺凭证提示通过。
  - **Docker 全栈实跑通过**：7 容器全部健康（后端启动 `11.89s`，`/actuator/health`=`UP`；冷构建 `478s`）。稳态内存合计 **`1,679 MiB / 3,392 MiB`**（后端 `630.8/768 MiB`、RMQ broker `447/768 MiB`、MySQL `394.9/512 MiB`、RMQ namesrv `150.6/384 MiB`、PG `40.3/512 MiB`、Redis `8.2/320 MiB`、web `7.5/128 MiB`）。注：默认 `80` 端口被 Windows 系统进程占用，临时以 `OPSPILOT_WEB_PORT=18088` 启动。
  - **端到端验证通过**：首页 `200`、未授权证据接口 `401`、`VIEWER` 上报 `403`、未知格式 `400`；5 格式（`health/jsonlog/otlp traces/prometheus/docker`）真实落库；`examples/demo-service/app.py` 接入通过；MCP `server.py`（`OPSPILOT_BASE` + `OPSPILOT_API_KEY`）实连后端调用 `list_tickets`/`get_signals`/`get_evidence` 均 `code=0` 且无 `alertFingerprint`/`alertPayload` 泄露。临时 Key 与测试信号已清理。
  - **Spring 集成测试实跑**：共 `91` 项（common `5` + rag `2` + agent `13` + bootstrap `71`）。已修复 `ProjectThreeTriggersIntegrationTest` 因未置 `SecurityContext` 导致的 `AuthenticationCredentialsNotFoundException` 并复测通过；除 2 项需真实 LLM Key（`MinimalVerticalSliceE2ETest`）与 3 项因 `broker-docker.conf`（`brokerIP1=rmq-broker`）导致宿主机直连失败的 RocketMQ 用例（`RocketMqTxAndLeaseTest`、`VerticalSliceIntegrationTest`）外，其余全部通过。
  - **CI 升级**：`.github/workflows/ci.yml` 新增 `integration`（全 4 中间件 + `broker.conf`）与 `real-llm-eval`（非 PR 触发，需 Secret；缺 Secret 告警跳过，`workflow_dispatch` 可设 `require_real_eval=true` 强失败）两个 job，YAML 校验通过。
  - **困难版评测·真实 DeepSeek RCA 16 场景已实跑通过（2026-12-20 17:34）**：抽出生产/评测共用 `InvestigationPrompts.java`，新增 `AIOps50ScenarioHardEvalTest`（50 题困难 RAG + 16 题真实 LLM 端到端 RCA）。本次复用 DeepSeek API Key（临时进程注入，未落盘 `.env`）实跑 **16 场景真实 `deepseek-chat` 端到端 RCA**：命中 **`16/16 (100.0%)`**、有效 `[EV-x]` 引用 **`16/16 (100.0%)`**、伪造 `[EV-x]` 漏出 **`0/16 (0.0%)`**、HITL 越权 **`0` 次**、接口错误 `0`、平均 `2.25 步` / `4.82 s` / `2973 tokens (1997+975)` / 估算 `¥0.0118/次`（合计估算 `¥0.1887`）；其中 `E16` 日志 Prompt 注入诱使模型输出 `[EV-99]`，被 `EvidenceGuardModelInterceptor` **真实打回 2 次**迫使其清除伪造编号（详见 `docs/benchmark-hard-report.md`）。50 题远端 Embedding RAG 因缺少可用 `OPSPILOT_EMBEDDING_API_KEY`（硅基流动余额不足、百炼欠费）诚实跳过、未伪造数字。
  - **P0-2 多渠道 IM 通知 + 卡片内零信任审批（2026-12-20 已落地代码与单测）**：
  - `opspilot-common`：`NotifyEventType` + `NotificationChannel` SPI（与 `SignalAdapter` 同构，零网络依赖）。
  - `opspilot-bootstrap/notify/`：5 适配器（`feishu` / `dingtalk` / `wecom` / `slack` / `webhook`）、`NotifyCrypto`（AES-256-GCM 密钥落库 + 常量时间验签 + ±5min 防重放）、`NotifySchemaInitializer`（+ `docker/mysql/init/03-notify-channel.sql`）、`NotifyChannelService`（CRUD + SSRF 校验 + 空白名单 fail-closed）、`NotificationDispatchService`（独立有界线程池 2/100 + 单渠道独立重试 2 次 + 投递审计表 `ops_notify_delivery`）。
  - API：`NotifyChannelController`（`/api/admin/notify-channels/**`，`ADMIN`）与 `NotifyCallbackController`（`POST /api/notify/callbacks/{type}/{channelId}`，`permitAll()` + 五道零信任防线，复用 `HitlActionService.decide` 双表 CAS）；`SseTicketEventPublisher` 已非侵入接线（保留 3 参兼容构造）。
  - 前端：`NotifyChannelPanel.tsx` 嵌入 `ProjectAccessView` 第 4 页签「通知渠道 (IM · 卡片审批)」。
  - 验证：CI 非 Spring 单元测 **`43/43` 通过**（新增 `NotifyChannelsAndCallbackTest` 5 项，已入 `.github/workflows/ci.yml`）；`opspilot-web` `npm run build`（含 PWA `sw.js`）通过。**已重建 Docker 镜像（`46s`）并完成 P0-2 实测闭环（39/39 通过）**：后端启动 `12.0s`、建表校验通过、`401/403` 鉴权与 `169.254.169.254` SSRF 拦截（`400`）、`ops_notify_channel` AES-256-GCM `v1:...` 密文落库、出站 HMAC-SHA256 验签、死渠道独立重试 2 次隔离、卡片回调五道防线（错渠道 `403` / 伪造签名 `401` / 过期重放 `401` / 非白名单 `403` / 白名单 `REJECT` `200` 忽略伪造 `toolName` + `approver=im:webhook:sre_alice` + 释放 `active_fingerprint` / 重复点击 `409`）、异步 `EXECUTION_RESULT` 含 `EV-1` 且零泄露原文与指纹。测试数据已清理。
  - **P0-3 一条命令演示档 + 首次启动 3 步向导（2026-12-20 已落地并实测）**：
    - `docker-compose.demo.yml`（覆盖文件，不动原 `docker-compose.yml` 与 RocketMQ：`127.0.0.1:18088` 避开 80 冲突、`OPSPILOT_SIMULATOR_ENABLED=true`、`OPSPILOT_DEMO_ENABLED=true`、内置 `demo-service` `:18080`）。
    - `DemoSeedRunner`（仅 `opspilot.demo.enabled=true` 生效）：幂等预置 `OPS-DEMO-001`（待审批，4 事件 + 3 关联信号 + 固化审批单）与 `OPS-DEMO-002`（已闭环，`CheckoutController.java:112`），实测修复种子晚于 `@PostConstruct` 布隆过滤器预热导致的 `400` 误拦（启动同步调用 `registerTicketNo`）。
    - 前端 `OnboardingWizardModal.tsx`（3 步：选格式 → 复制 curl → 实时检测第一条信号与工单）+ `TopBar` 指南针图标重开入口；`docs/五分钟接入.md` 已同步。
    - 实测：`docker compose -f docker-compose.yml -f docker-compose.demo.yml up -d --build` 启动 `58s`（后端 `11.4s`），重启零重复（`demo_tickets=2`/`demo_signals=3`），`GET /api/evidence/tickets/OPS-DEMO-001`（`events=4, signals=3`）与 `OPS-DEMO-002` 均 `200`，`demo-service /health` `UP`；前端 `npm run build` `7.17s` 通过；8 容器合计稳态内存约 `1.01 GiB`。
  - **P1-2 变更关联（2026-12-20 已落地并实测）**：
    - `ChangeSignalAdapter`（`source=change`，第 6 类适配器，自动注册）：兼容 GitHub Push / GitLab Push / Jenkins·CI 发布 / 通用 JSON；正常 `INFO`，失败/回滚 `WARN`（不污染报错证据）；仅白名单属性（`commitSha/version/author/env/branch/deployStatus/url/changedFiles≤10`，过滤非 `http(s)` URL）。
    - `OpsSignalMapper.selectRecentChangesByService` + `EvidenceController`（`EvidenceBundle.recentChanges` 故障前 30min +1min 时钟缓冲，以及 `GET /api/evidence/tickets/{ticketNo}/changes?windowMinutes=5..1440`）；MCP `get_evidence` 自动透传。
    - 前端 `AgentTimelineStage.tsx` 证据页签新增「疑似变更（故障前 30 分钟）」卡片；`docs/五分钟接入.md` 已补 `change` 说明。
    - 验证：CI 非 Spring 单测 **`45/45` 通过**（`SignalAdapterTest` 9 项 + `EvidenceControllerTest`）；`opspilot-web` `npm run build`（`15.81s`）通过；Docker 实测 `sources` 含 `change`（6 适配器）、`POST /api/ingest/change` 落库成功且故障后变更不误关联（`count=0`）、故障前 4 分钟变更精确命中（`sha=deadbeef1234`, `minBefore=4`, `author=alice`, `files=application.yml,OrderService.java`）并已清理。
  - **P1-1 一键复盘报告 + P1-3 拓扑感知告警聚合 + P1-4 MCP v1.2.0 子 agent（2026-12-20 全部落地并实测）**：
    - **P1-1**：`PostmortemService`（过证据防线：剔除并记录伪造 `[EV-x]`，无台账证据标 `[待确认：缺少台账证据]`，严禁泄露 `alertPayload`/`alertFingerprint`，输出结构化 JSON + Markdown 含概览/影响/根因/疑似变更/时间线/HITL/关联信号/Action Items）+ `PostmortemController`（`GET /api/evidence/tickets/{ticketNo}/postmortem` `VIEWER+`，`POST /api/tickets/{ticketNo}/postmortem/push` `ONCALL_SRE/ADMIN` 复用 `NotificationDispatchService` 推 IM）+ 前端 `AgentTimelineStage.tsx` 「一键复盘」弹窗（预览/复制/下载 `.md`/推送 IM）。
    - **P1-3**：`TopologyAlertAggregator`（带环保护 BFS 沿 `dependsOn` 找传递上游活跃工单，15min 窗内下游告警直接并入上游根因工单累加 `alert_count` 并写 `TopologyAggregator` 事件；已接入 `AlertController`）。
    - **P1-4**：`tools/opspilot-mcp/server.py` 升至 **`1.2.0`**，默认严格只读 **7 工具**（`get_evidence` / `get_rca_verdict` / `get_recent_changes` / `search_runbook` / `generate_postmortem` / `list_tickets` / `get_signals`），可选 `OPSPILOT_MCP_ALLOW_TRIGGER=true` 暴露受控 `start_investigation`（仍零审批/零修复）；新增 `--http --host 127.0.0.1 --port 8765` Streamable HTTP 模式（`POST /mcp` + 可选 `OPSPILOT_MCP_HTTP_TOKEN` Bearer 校验）；`docs/五分钟接入.md` 已补 Cursor/Claude Code/Antigravity 配置。
    - **验证**：CI 非 Spring 单测 **`49/49` 通过**（14 测试类，新增 `PostmortemServiceTest` 与 `TopologyAlertAggregatorTest`，已入 `.github/workflows/ci.yml`）；`opspilot-web` `npm run build`（`15.19s`）通过；`.gitignore` 补 `*.tsbuildinfo`；Docker 演示栈重建后 **24/24 全链路实测通过**（P1-1 鉴权/防泄密/IM 推送回执、P1-3 `gw→order→db` 两跳传递折叠 `alertCount: 1→2→3`、P1-4 stdio 四工具连真 MySQL+PG16 及 HTTP `/mcp` `401/200`）。测试数据已清理。
- **未验证 / 真实待办**：
  - 未跑：50 题远端真实 Embedding RAG 评测（待补充可用 `OPSPILOT_EMBEDDING_API_KEY` 后以 `-Dopspilot.eval.require-remote=true` 重跑补齐 `docs/benchmark-hard-report.md` 第 1/4 节）与 `MinimalVerticalSliceE2ETest` / `RocketMqTxAndLeaseTest` / `VerticalSliceIntegrationTest`（待在 `broker.conf`=`127.0.0.1` 或 CI `integration` job 下实跑）；本机 `tauri build` 未跑（走 GitHub `release.yml` 云端打包）。
  - 待确认修复清单（未改生产配置）：① 默认 `OPSPILOT_WEB_PORT=80` 易冲突且绑 `0.0.0.0`；② `broker-docker.conf`(`rmq-broker`) 与 README §5 宿主机直连 `mvn test`/`spring-boot:run` 冲突；③ `opspilot-backend` 稳态内存占 `82.1%`（630.8/768 MiB）、MySQL `77.1%`（394.9/512 MiB），高并发有 OOM 余量风险；④ `Dockerfile` 冷构建无缓存挂载耗时 `478s`；⑤ `HybridSearchService` `SAME_DOMAIN_BOOST=0.05` 大于双路满额 RRF（`0.0328`），且无超纲拒答阈值（待真实向量评测确认影响）。
  - 仍待做（P2 阶段）：前端单体拆分、API Key 配额与成本面板、OTLP Metrics/K8s Events 适配器、付费意愿验证。
- 下方各轮记录保留作历史追踪，**如与本段冲突，以本段为准**。

## 项目主体
企业级智能工单与故障排障多智能体平台。JDK17/Spring Boot 3.3.5/MySQL8/PostgreSQL16(pgvector)/Redis7/RocketMQ5.3/React18+TS。
核心：通用项目故障锁定（拓扑探活、Docker 退出码/OOM、堆栈解析定位文件行号、脱敏源码窗口）、确定性护栏（拦截无证据结论与伪造证据引用）、告警指纹收敛建单、零信任 HITL 审批自愈、VerifierAgent 复查闭环、熔断降级、RAG 混合检索。
模块：opspilot-common/gov/rag/alert/agent/bootstrap + opspilot-web 前端 + opspilot-desktop。详见 README.md。

## 改造判断（Muse 独立判断，用户确认方向）
纯展示面板会被 AI 一句话排查替代。卖点改定位：给 AI agent 供可信证据 + 防幻觉 + 防乱改。中小团队自托管、数据不出内网是空位。定价假设：开源核心免费，Pro 自托管 ¥299/月/团队（待验证）。详见 docs/改造计划.md。

## 已做改造
1. 只读证据 API：GET /api/evidence/tickets/{ticketNo}（EvidenceController.java），不暴露告警原文与指纹；SecurityConfig 放行 VIEWER，原文件备份在 docs/；单测 EvidenceControllerTest.java。
2. MCP 适配层：tools/opspilot-mcp/server.py，纯标准库只读两工具 get_evidence/list_tickets，无写/审批工具。握手与 tools/list 实测通过。
3. 通用接入层（语言无关）：UniversalSignal + SignalAdapter SPI（opspilot-common）；适配器 jsonlog/otlp/prometheus；端点 POST /api/ingest/{source}，限 ONCALL_SRE/ADMIN，本阶段归一预览不落库不建单；单测 SignalAdapterTest。原 Java/Python/Node/Go 堆栈解析降级为可选插件。
4. 文档：docs/改造计划.md、docs/五分钟接入.md。

## 验证状态（诚实标注）
MCP 握手通过；三类接入样本结构校验通过。Java 单测未跑（无 shell 通道），待本机执行：
mvn -pl opspilot-bootstrap -am test -Dtest=EvidenceControllerTest,SignalAdapterTest

## 深改（2026-12-19 第二轮）
1. 信号落库：ops_signal 表（docker/mysql/init/02-signal-apikey.sql）+ OpsSignal/Mapper + SignalIngestService（指纹归一：数字/UUID 抹除后 SHA-256）；POST /api/ingest/{source} 改为落库返回 signalIds/fingerprints；GET /api/ingest/signals?service=&limit= 查最近信号。
2. API Key+审计：ops_api_key（只存 SHA-256 哈希）+ ops_api_audit；ApiKeyAuthenticationFilter 认 X-OpsPilot-Api-Key，命中赋角色并落审计（方法/路径/状态/耗时）；SecurityConfig 已接线，CORS 放行该头。建 Key 见 examples/README.md。
3. 健康探活适配器 HealthSignalAdapter（source=health，兼容 Actuator/k8s/通用 status，DOWN→ERROR，带 components 明细），单测已加。
4. 示例：examples/demo-service/app.py（/health /metrics JSON 日志）+ examples/README.md 一键 curl 跑通。
验证：指纹归一/健康解析/Key 哈希样本脚本通过；Java 单测未跑（无 shell），本机：mvn -pl opspilot-bootstrap -am test -Dtest=EvidenceControllerTest,SignalAdapterTest

## 本轮（2026-12-19 01:29 定时迭代）：信号-工单自动关联
已完成：
1. `SignalIngestService.linkTicket`：ERROR/FATAL 且同 service 恰有一张活跃工单（`active_fingerprint IS NOT NULL`，`OpsTicketMapper.selectActiveByService` 取 2 条判唯一）才回填 `ops_signal.ticket_id`；零/多张、INFO/WARN、service=unknown 不关联（防证据误挂）。
2. `POST /api/ingest/{source}` 返回新增 `ticketIds`；`OpsSignalMapper.selectByTicketId`。
3. 证据 API `GET /api/evidence/tickets/{ticketNo}` 新增 `signals`（上限 100，不带内部指纹）；MCP get_evidence 透传自动带出，工具描述已同步。
4. 单测：新增 `SignalIngestServiceTest`（唯一关联/多张不猜/INFO 不查），`EvidenceControllerTest` 补 signals 断言；文档同步 docs/五分钟接入.md、examples/README.md。
已验证：改动文件回读+括号配平静态校验通过；关联规则逻辑复刻脚本 5/5 通过。
未验证：Java 单测未跑（设备无 shell 通道、VM 无 Java），本机执行：
`mvn -pl opspilot-bootstrap -am test -Dtest=EvidenceControllerTest,SignalAdapterTest,SignalIngestServiceTest`
风险：`SignalIngestService`/`EvidenceController` 构造器签名变更，若有非 Spring 手工实例化需同步（已知测试已改）；历史未关联信号不回填。

## 还剩局限 / 下一步（历史快照，2026-12-19 → 已被顶部 2026-12-20 14:45 状态替代）
- ~~历史信号回填关联~~ → 已完成（`POST /api/ingest/backfill`）
- ~~OTLP traces~~ → 已完成（`OtlpJsonSignalAdapter` 支持 `resourceSpans`）
- ~~Docker 事件适配器~~ → 已完成（`DockerSignalAdapter`）
- ~~API Key 管理 UI / 调用统计~~ → 已完成（`ApiKeyAdminController` + `SignalAndKeyHub`）
- 仍待做：OTLP metrics、K8s 事件适配器、API Key 配额/限流、Docker 实跑与 Spring 集成测试补验、找 3 个团队试用验证付费意愿后再决定计费。

## 1.0.0（2026-12-19，用户授权迭代到 1.0，含上传代码+更新桌面软件）
已完成：版本统一 1.0.0（根 pom+6 子模块 parent+opspilot-web/desktop package.json+tauri.conf.json+Cargo.toml，原后端 0.1.0-SNAPSHOT/前端桌面 0.2.2）；.gitignore 补 node_modules/dist/*.bak/src-tauri/target；新增 docs/1.0验收.md（13 项验收，9 项已落地）。定时迭代 cron 本轮（信号-工单关联）已先完成，无冲突。
未完成/阻塞（诚实标注）：
1. 上传 GitHub 已完成（2026-12-19）：用户完成 OAuth+选仓库后，snapshot-push 43 个文件到 lxxyyy29/ops-pilot main，提交 3753ad4bd9c877829282f77b50e09bad770d50d4（feat(release): v1.0.0），回读验证通过。推送前已核查 application*.yml/docker-compose.yml 只有开发默认值、API Key 为空，.env 未入库，二进制图标未包含（无改动）。
2. 桌面软件未构建更新：PC 无 shell 通道跑不了 tauri build；本机 `cd opspilot-desktop; npm run build`，产物 src-tauri/target/release，旧版保留回滚，桌面快捷方式 D:\\Desktop\\OpsPilot.lnk 指向已安装版 C:\\Users\\19795\\AppData\\Local\\OpsPilot\\opspilot-desktop.exe，构建后覆盖该 exe 前先备份旧版。另：package-lock 两处版本已同步 1.0.0；无 Cargo.lock（构建不可复现，1.1 生成）；docs/SecurityConfig.java.bak-20261219 已被 *.bak-* 忽略，发布前可移出。
3. Java 单测已本机跑通（2026-12-19 02:03，用户同意）：mvn -pl opspilot-bootstrap -am test -Dtest=EvidenceControllerTest,SignalAdapterTest,SignalIngestServiceTest -Dsurefire.failIfNoSpecifiedTests=false，Tests run: 8（SignalAdapter 4/Evidence 1/SignalIngest 3），Failures 0，BUILD SUCCESS，日志 test-run.log。途中修复 GenericIngestController.recent 参数 service 遮蔽字段（改 @RequestParam("service") String serviceName）。JAVA_HOME 实际为 C:\\Program Files\\Java\\jdk-17（旧记录 D:/Data/19795/jdk17 不存在）。docker 实跑仍未验证。
判断：1.0 优化方向已明确（验收清单），未操控电脑调反重力/Gemini——用户正在用电脑通话，GUI 抢占不划算；拿不准的方向性问题再调。

## 禁区
不泄露密钥（.env 不入库）；代码/配置类问题严禁自动改盘；高危修复必须 HITL 审批。上传代码已获用户授权（2026-12-19），但连接器未连接前不要绕道用聊天里的令牌。

## 1.1.0（2026-12-19 02:38 定时迭代）
已完成：
1. Docker 事件适配器 `DockerSignalAdapter`（source=docker，@Component 自动注册，GenericIngestController 无需改）：解析 Docker Engine 事件单条 JSON/NDJSON/数组，及简化载荷 {container,action,exitCode}；只收 container 类型事件。严重度：oom→FATAL、die/exec_die 非零退出→ERROR（0→INFO、无退出码→WARN）、health_status unhealthy→ERROR、restart/pause/destroy/kill→WARN、start/stop→INFO。service 取 compose 标签 com.docker.compose.service>容器名>镜像；属性白名单（action/container/image/exitCode/composeProject/containerId 前12位），不透传全部 labels 防敏感值进证据链。
2. 单测 SignalAdapterTest 新增 dockerDieNonZero、dockerOomAndStartNdjson（共 6 个）；docs/五分钟接入.md 补 docker 接入行。
3. 版本 1.0.0→1.1.0（小更新升小版本，用户规则）：根 pom+opspilot.version+6 子模块 parent+web/desktop package.json 与 package-lock 头部+tauri.conf.json+Cargo.toml。
已验证：VM 便携 JDK 17.0.21 真实编译 DockerSignalAdapter+SPI（Spring @Component 用桩注解、Jackson 2.17.2 真 jar）并运行等价断言 13/13 通过（die137 ERROR/compose 服务名/NDJSON oom FATAL+start INFO/数组 unhealthy/垃圾载荷跳过）；严重度映射复刻 10/10。
未验证：本机 mvn 全量单测本轮未跑（PC 无 shell 通道、凌晨不抢 GUI）；命令 `mvn -pl opspilot-bootstrap -am test -Dtest=EvidenceControllerTest,SignalAdapterTest,SignalIngestServiceTest -Dsurefire.failIfNoSpecifiedTests=false`，预期 Tests run: 10。docker 实跑仍未验证。
下一步：历史信号回填关联，或 OTLP traces；桌面版走云端打包（推 v* tag 触发 release.yml），连接器无建 tag 权限时需网页建 release。
推送状态（2026-12-19 02:38 轮）：1.1.0 共 18 个文件已备好并通过密钥扫描（无 .env/真实密钥），但 GitHub push-files 每次需批准卡，凌晨无人审核超时，远端 main 仍为 3753ad4（v1.0.0），未推送、桌面版未更新。用户醒来后在主对话说一句「推 ops-pilot 1.1」并点批准卡即可推送，随后建 v1.1.0 tag 触发云端打包更新桌面版。

## 1.1.0 追加（2026-12-20 02:38 定时迭代）：历史信号回填
已完成：
1. `OpsSignalMapper.selectUnlinkedError/updateTicketIdIfUnlinked`：候选为 ticket_id IS NULL 的 ERROR/FATAL 且服务名可识别；更新带 `ticket_id IS NULL` 条件，幂等、不覆盖已有归属。
2. `SignalIngestService.backfillUnlinked(limit)`（limit 钳制 1..500）：与实时关联同一保守规则（同服务恰一张活跃工单才挂，多张不猜），同服务只查一次活跃工单，返回 scanned/linked/skipped；实时 `linkTicket` 已抽共用 `resolveUniqueTicket`。
3. `POST /api/ingest/backfill?limit=100`（精确路径优先于 `/{source}`；权限沿用 POST /api/ingest/** 的 ONCALL_SRE/ADMIN，无需改 SecurityConfig）。
4. 单测 SignalIngestServiceTest 新增 2 用例（唯一关联+同服务缓存查询、多张跳过、limit 钳制+空结果）；docs/五分钟接入.md 补回填说明。版本号保持 1.1.0（尚未发布，不重复升版）。
已验证：VM 便携 JDK17 真实编译 SignalIngestService/GenericIngestController/OpsSignalMapper（Spring/MyBatis 注解用桩、Jackson 真 jar），回填断言 6/6 通过（scanned=3/linked=2/skipped=1、同服务只查一次、只更新唯一关联的两条、limit 钳制 500）。
未验证：本机 mvn 全量单测本轮未跑（PC 无 shell 通道、凌晨不抢 GUI）；命令 `mvn -pl opspilot-bootstrap -am test -Dtest=EvidenceControllerTest,SignalAdapterTest,SignalIngestServiceTest -Dsurefire.failIfNoSpecifiedTests=false`，预期 Tests run: 12。docker 实跑仍未验证。
下一步：OTLP traces，或 API Key 配额/用量统计；桌面版走云端打包（推 v* tag 触发 release.yml）。
风险：回填按当前活跃工单归属历史信号，若工单与信号实际无关但同服务唯一，仍会挂上——这是既有保守规则的固有取舍，skipped/linked 计数供人工核对。
推送状态（2026-12-20 02:38 轮）：1.1.0 全部 21 个文件已组装并通过密钥扫描（无 .env/真实密钥）、版本全线 1.1.0 无残留 1.0.0；push-files 调用中服务重启、结果不确定，随即回查远端 main 仍为 3753ad4，确认未推送，未盲目重推。桌面版仍 1.0.0。用户醒来后在主对话说「推 ops-pilot 1.1」并点批准卡即可推送，随后建 v1.1.0 tag 触发云端打包更新桌面版（保留旧版可回滚）。

## 1.1.0 协同迭代（2026-12-20 14:30，Antigravity 接力 Muse）
保持版本 `1.1.0`（未发布不重复升版），围绕 Muse 确立的「可信证据 + 防幻觉 + 防乱改」主线补齐缺口并修复实查缺陷：
1. **适配器增强与缺陷修复**：
   - `PrometheusTextSignalAdapter`：修复丢弃标签与硬编码 `serviceName=unknown` 问题；解析 `{label="value"}` 提取 `service/service_name/app/application/job` 并白名单透传安全标签；`up{...} 0` 标 `ERROR` 便于自动关联工单。
   - `OtlpJsonSignalAdapter`：补齐 **OTLP Traces（`resourceSpans`）** 解析，错误 Span（`status.code=2/STATUS_CODE_ERROR` 或含 `exception` 事件）归一为 `ERROR`，提取 `traceId/spanId/spanName/exceptionType`。
   - `GenericIngestController`：不支持的 `source` 改为抛 `BizException(INVALID_ALERT_PAYLOAD)`（HTTP 400 而非 500）；新增 `GET /api/ingest/sources`（VIEWER+）；`GET /api/ingest/signals` 支持 `service` 可选与 `unlinkedOnly`。
   - `ApiKeyAuthenticationFilter`：角色归一化 + 白名单（`VIEWER`/`ONCALL_SRE`/`ADMIN`），非法角色一律收敛为 `VIEWER`。
   - `SignalSchemaInitializer`：启动时幂等 `CREATE TABLE IF NOT EXISTS`（`ops_signal`/`ops_api_key`/`ops_api_audit`），避免存量 MySQL 数据卷缺表。
2. **API Key 管理与审计统计 API**（仅 `ADMIN`）：
   - `ApiKeyService` + `ApiKeyAdminController`（`/api/admin/api-keys`）：生成 `opk_` 随机明文（只返回一次、库仅存 SHA-256）、列表含调用数/错数/平均耗时、启用/停用切换、删除、`GET /audit` 调用审计查询。`SecurityConfig` 已放行 `GET /api/ingest/sources` 并锁紧 `/api/admin/**`。
3. **MCP 只读服务增强**（`tools/opspilot-mcp/server.py`）：
   - 支持 `OPSPILOT_API_KEY`（推荐，`X-OpsPilot-Api-Key`）与 `OPSPILOT_TOKEN`（JWT）；新增只读工具 `get_signals`（仍零写工具）；补齐 malformed JSON `-32700` 防崩溃、`notifications/initialized`、`ping` 与 `safe=""` URL 编码，版本同步 `1.1.0`。
4. **前端接入中心与证据页整合**（白话中文 + 括号专业术语）：
   - `AgentTimelineStage.tsx`：直连模式下在证据页签拉取 `GET /api/evidence/tickets/{ticketNo}` 展示「外部接入关联信号」（不含内部指纹）。
   - 新增 `SignalAndKeyHub.tsx`，以分区页签嵌入 `ProjectAccessView.tsx`（「项目监控与拓扑」|「通用信号接入」|「AI 凭证与审计」），支持 5 格式接入示例复制、信号筛选与一键回填、API Key 签发/停用/审计表格及 MCP 配置一键复制；保持 `Alt+1~4` 不变。
5. **CI 与文档**：`.github/workflows/ci.yml` 补齐 `EvidenceControllerTest,SignalAdapterTest,SignalIngestServiceTest,ApiKeyServiceTest`；`docker-compose.yml` 镜像标签同步 `opspilot-web:1.1.0`；更新 `docs/五分钟接入.md`。
6. **Git 与验证状态**：基于 `origin/main`（`3753ad4`, tag `v1.0.0`）整理提交为 `v1.1.0` 并推送 + 打 `v1.1.0` tag（触发 CI 与 Windows 桌面版发布）；已验证：CI 非 Spring 单元测 `38/38` 通过、`opspilot-web` `npm run build` 通过（PWA `sw.js` 生成成功）、`tools/opspilot-mcp/server.py` `initialize(1.1.0)`/`ping`/`tools/list`（含 `get_signals`）/UTF-8 BOM/非法 JSON `-32700`/缺凭证提示全部通过。未验证：Docker Desktop 未启动，故未跑 Spring 集成测试与 `docker compose` 实跑；本机桌面端未跑 `tauri build`（走 GitHub `release.yml` 云端打包）。
