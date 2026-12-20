# OpsPilot 全部改造变更清单（含 v1.0.0 / v1.1.0 通用接入与 AI 证据层）

## v1.1.0 通用信号接入、AI 凭证审计与接入中心（2026-12-20，`6da6cb4`）
- **通用接入 5 适配器**：新增 `DockerSignalAdapter`（`oom`→`FATAL`、`die` 非零 / `unhealthy`→`ERROR`）；`OtlpJsonSignalAdapter` 补齐 Traces（`resourceSpans`）；`PrometheusTextSignalAdapter` 解析 `{label}` 提取 `serviceName`（`up 0`→`ERROR`）。
- **历史回填与幂等建表**：新增 `POST /api/ingest/backfill`（唯一活跃工单保守补挂）、`GET /api/ingest/sources`、`GET /api/ingest/signals` 支持 `service` 可选与 `unlinkedOnly`；`GenericIngestController` 非法格式改为 HTTP 400；新增 `SignalSchemaInitializer` 幂等建表。
- **API Key 管理与审计**：新增 `ApiKeyService` + `ApiKeyAdminController`（`/api/admin/api-keys` 签发/启停/删除/调用统计/`audit`）；`ApiKeyAuthenticationFilter` 补齐角色白名单归一化。
- **MCP 只读增强**：`tools/opspilot-mcp/server.py` 升至 `1.1.0`，支持 `OPSPILOT_API_KEY`、新增 `get_signals`、兼容 UTF-8 BOM 与非法 JSON `-32700`。
- **前端接入中心与证据页**：`AgentTimelineStage` 展示工单关联外部信号；新增 `SignalAndKeyHub` 嵌入 `ProjectAccessView` 三页签（「项目监控与拓扑」｜「通用信号接入」｜「AI 凭证与审计」）。
- **工程与发布**：全仓版本（Maven/Web/Desktop/Cargo/Cargo.lock/Compose）统一 `1.1.0`；`.github/workflows/ci.yml` 纳入 4 个新单测类（CI 非 Spring 单测 `38/38` 通过，前端 `npm run build` 通过）；推送 `v1.1.0` tag 触发云端 Windows 安装包构建。

## v1.0.0 只读证据 API、通用接入框架与 MCP 初版（2026-12-19，`3753ad4`）
- 新增 `GET /api/evidence/tickets/{ticketNo}` 只读证据 API、`tools/opspilot-mcp/server.py` 初版、`UniversalSignal` + `SignalAdapter` SPI（`jsonlog/otlp/prometheus/health`）、`ops_signal/ops_api_key/ops_api_audit` 表结构与 `ApiKeyAuthenticationFilter`、信号-工单保守关联、`examples/demo-service` 与改造/验收/接入文档。

---

## 后端改造（`opspilot-bootstrap`）
- `pom.xml`：新增 `spring-boot-starter-security`、`jjwt-api/impl/jackson 0.12.6`。
- `config/JacksonConfig.java`：全局将 `Long` / `long` 雪花 ID 序列化为字符串。
- `config/SecurityConfig.java`：无状态 JWT 过滤链、`VIEWER` / `ONCALL_SRE` / `ADMIN` RBAC 权限矩阵、环境变量化 `CorsConfigurationSource`。
- `security/JwtTokenService.java` & `JwtAuthenticationFilter.java`：HS256 签发/验签与 `SecurityContext` 注入。
- `security/WebhookSignatureVerifier.java`：HMAC-SHA256 `X-OpsPilot-Signature` 恒定时间校验。
- `controller/AuthController.java`：`POST /api/auth/login`、`GET /api/auth/me`。
- `controller/HitlApprovalController.java`：审批人改由 `Authentication` 获取，不再信任 `X-Operator`。
- `controller/AlertController.java`：`POST /api/alerts/ingest` 接入 HMAC 签名校验。
- `controller/SimulatorController.java`：高危写入限定 `ADMIN` 且受 `opspilot.simulator.enabled` 控制。
- `controller/TargetProjectController.java` / `KnowledgeBaseController.java` / `GovernanceController.java`：补齐方法级 `@PreAuthorize`。
- `resources/application.yml` / `application-docker.yml` / `application-prod.yml`：移除 3 条硬编码 Windows 路径。
- `src/test/java/com/opspilot/security/JwtTokenServiceTest.java` & `WebhookSignatureVerifierTest.java`：补齐安全模块 JUnit 5 单测。

## 前端改造（`opspilot-web`）
- `package.json`：新增 `@microsoft/fetch-event-source`、`vite-plugin-pwa`。
- `vite.config.ts`：配置 PWA Manifest 与 Service Worker（静态 `CacheFirst`，`/api/` `/actuator/` `text/event-stream` 走 `NetworkOnly`）。
- `index.html`：补齐 `theme-color`、`apple-touch-icon` 与 PWA meta。
- `src/vite-env.d.ts` & `src/main.tsx`：接入 `virtual:pwa-register` 自动更新注册。
- `src/api/opspilotApi.ts`：JWT 自动注入与 401 回调、`login/fetchMe/logout`、`Base URL` 持久化与 `buildApiUrl`。
- `src/api/sseClient.ts`：以 `fetchEventSource` 替代原生 `EventSource`，支持 `Authorization: Bearer`、`Last-Event-ID` 断线回放与 `buildApiUrl`。
- `src/components/LoginModal.tsx` & `src/components/SettingsModal.tsx` & `src/components/TopBar.tsx`：登录弹窗、连接设置弹窗、顶栏身份与设置入口。
- `src/App.tsx`：全面切换为 `subscribeTicketSse`，接入登录/设置弹窗及 Live 模式角色权限守卫。
- `public/favicon.svg`、`public/pwa-192x192.png`、`public/pwa-512x512.png`：深色驾驶舱雷达风格图标资产。

## 部署与网关
- `opspilot-bootstrap/Dockerfile`：多阶段构建，基于 `eclipse-temurin:17-jre-alpine` 非 root 运行。
- `docker/nginx/nginx.conf`：静态托管、API 反代与 SSE 路由防缓冲（`proxy_buffering off`、`X-Accel-Buffering: no`、`proxy_read_timeout 3600s`）。
- `docker-compose.yml` & `.env.example`：完整编排与环境变量模板。

## 桌面端脚手架（`opspilot-desktop`）
- Tauri 2.0 工程：`package.json`、`src-tauri/Cargo.toml`、`build.rs`、`tauri.conf.json`、`capabilities/default.json`、`src/main.rs`、`src/lib.rs`、`icons/icon.png`、`README.md`。

## 评审后修复记录（2026-12-17，合入真实仓库后）

### P0 阻塞项
- 联调修复测试源码编译：`ProjectRemediationAdapterTest` 改用 `java.io.tmpdir`；测试与主代码的路径/属性默认值统一。
- Spring Security 与既有测试适配：`ProjectThreeTriggersIntegrationTest`、`MinimalVerticalSliceE2ETest`、`VerticalSliceIntegrationTest` 的 `POST /api/alerts/ingest` 补齐 `X-OpsPilot-Signature` HMAC 头；`HitlZeroTrustAndVerifierIntegrationTest` 注入 `JwtTokenService`，VIEWER 只读 + ONCALL_SRE 审批，并新增「伪造 X-Operator 无 JWT → 401」「VIEWER 审批 → 403」断言。
- 直连模式告警注入不再被 HMAC 拦死：`AlertController.ingest` 允许「合法 HMAC 签名」**或**「已登录 `ROLE_ONCALL_SRE`/`ROLE_ADMIN`」；匿名请求仍强制验签。
- `GlobalExceptionHandler`：新增 `AccessDeniedException` → 403 + `TOOL_PERMISSION_DENIED`；兜底异常改为返回通用 `INTERNAL_ERROR`，不回传内部异常消息。
- `docker-compose.yml`：`rmq-broker` 改用 `docker/rocketmq/broker-docker.conf`（`brokerIP1 = rmq-broker`），修复 backend 通过 NameServer 拿到 `127.0.0.1:10911` 连不通的问题。

### P1 重要项
- `.env.example` 与 compose 沙箱目录冲突：注释 `.env.example` 中的 `OPSPILOT_GIT_SANDBOX_DIR` 并说明；compose 中后端环境强制 `OPSPILOT_GIT_SANDBOX_DIR=/var/lib/opspilot/git-sandbox`（挂载命名卷），`OPSPILOT_ALLOWED_ROOTS` 默认 `/workspace/targets`。
- 个人路径脱敏：`ProjectSecurityValidator`、`ProjectProbeAdapter`、`TargetProjectService` 的 `@Value` 默认值改为空 / `./.git-sandbox`；`application*.yml` 与前端 demo 路径改为 `D:\workspace\...` 占位示例。
- 桌面端：补齐 Tauri 必需的 `32x32.png`、`128x128.png`、`128x128@2x.png`、多尺寸 `icon.ico`；`tauri.conf.json` 的 `frontendDist` 修正为 `../../opspilot-web/dist`；`lib.rs` 移除未用 `reqwest` 与 `check_backend_health`；`opspilot-desktop/README.md` 重写。
- CORS：后端默认来源与 `.env.example` 追加 `http://tauri.localhost`、`tauri://localhost`（Tauri WebView 来源）。
- `opspilot-web` 容器化：新增 `opspilot-web/Dockerfile`（node:22-alpine 构建 → nginx:1.27-alpine），compose 改为仓库根上下文构建，去掉宿主 `dist`/nginx 挂载；数据面端口（MySQL/PG/Redis/RocketMQ）统一绑定 `127.0.0.1`；新增根 `.dockerignore`。

### P2 改进项
- `JacksonConfig` 改为精准序列化：安全整数范围（±9007199254740991）输出 JSON number，超范围雪花 ID 输出 string；新增 `JacksonConfigTest` 单测。
- 前端 `App.tsx`：直连模式注入故障告警前增加 `ONCALL_SRE`/`ADMIN` 角色守卫；`opspilotApi.ts` 在 Tauri 运行时默认后端地址 `http://127.0.0.1:8080`。
- `vite.config.ts`：`manualChunks` 拆分 `vendor-antd` / `vendor-react` / `vendor-icons` / `vendor-misc`，主包降至 184 kB。

### 验证结论
见 `VERIFICATION-REPORT.md`：后端 `test-compile` 与 `package -DskipTests` 成功，17 个免中间件单测全过，`opspilot-web` `npm install && npm run build` 成功；依赖中间件的 Spring 集成测试、Docker 构建与 Tauri 打包需在就绪环境补验。

## v0.2.0 桌面体验增强（2026-12-18）

### 前端（`opspilot-web`）
- **命令面板（Ctrl/⌘ + K）**：`CommandPalette.tsx`，支持关键词搜索页面 / 操作 / 工单，↑↓ 选择、Enter 执行、Esc 关闭；TopBar 增加触发按钮。
- **全局快捷键**：`Alt + 1~4` 切换四个主导航页面；`Ctrl/⌘ + K` 呼出或关闭命令面板。
- **原生系统通知**：`desktopBridge.ts`，桌面端走 Tauri 原生通知、浏览器走 Web Notification；直连模式下 HITL 待确认、根因报告生成、排障完成及新工单进入队列时提醒，设置中可开关（持久化）并主动申请权限。
- **导出排障报告**：`utils/report.ts`，一键把当前工单的 RCA 结论、排障时间线与 HITL 审批记录导出为 Markdown 文件（排障台头部「导出报告」按钮 / 命令面板）。
- **检查更新与关于**：设置弹窗新增「关于与更新」区块（当前版本、桌面端 / Web 端标识、查询 GitHub Releases 最新版并跳转下载、打开 GitHub 仓库、复制本地后端启动命令）。
- **设置弹窗增强**：新增「系统通知」开关、「快捷键速查」；新增 `Theme` 配套样式（`.ops-kbd`、`.ops-palette-*`、`.ops-settings-*`）。
- **后端健康轮询**：演示模式下每 20 秒低频探测后端 `/actuator/health`，首次检测到本地后端上线时提示可切换直连（页面隐藏时暂停探测）。

### 桌面端（`opspilot-desktop`）
- 新增 `tauri-plugin-window-state`：记住窗口位置、尺寸与最大化状态。
- 新增 `tauri-plugin-opener`：GitHub / Release 等外链改用系统默认浏览器打开（capability 增加 `opener:default`）。
- 新增 `tauri-plugin-global-shortcut`：全局快捷键 `Ctrl + Shift + O` 呼出 / 隐藏主窗口（被占用时静默忽略）。
- 版本号同步至 `0.2.0`（`package.json`、`Cargo.toml`、`tauri.conf.json`、web `package.json`）。

### CI 与发布
- 新增 `.github/workflows/ci.yml`：后端编译 + 免中间件单测、前端类型检查与构建、Windows 上 Tauri Rust `cargo check`。
- 推送标签 `v0.2.0` 触发 `Release Desktop` 自动构建并发布 Windows 安装包（`.exe` / `.msi`）。

## v0.2.2 容器假死检测与故障归因精度增强（2026-12-18）

### 后端诊断修复（12306 故障注入测试驱动）
- **Docker paused 容器假死检测**：新增绑定容器批量状态核验（`docker inspect`），拓扑节点绑定容器处于 `paused / exited / dead / created / restarting / removing` 时直接标记不可用，不再被 `docker-proxy` 的 TCP 假连通欺骗；paused 容器明确提示「进程被冻结，端口连通不代表服务可用」。
- **容器退出态诊断增强**：`State.Paused` 识别为 `PAUSED (docker pause)`，`running` 语义修正为有效可用；裁决结论针对 paused 容器输出 `docker pause` 说明与 `MANUAL_CHECK` + `docker unpause` 建议，不再误写成「人工停止/正常退出（ExitCode=0）」。
- **HTTP 健康探测语义修正**：健康探测超时 1200ms → 2500ms；`HttpTimeoutException` 单独输出「请求超时（>2500ms，服务可能假死或健康检查阻塞）」；HTTP 503 输出「服务在线但健康检查返回 HTTP 503（依赖处于 DOWN）」，不再误报为连接失败。
- **运行态指标可达性修正**：Actuator 收到任意 HTTP 响应（包括 503）均视为 `actuatorReachable=true`，状态解析为 `DOWN`，探测超时提升至 5000ms。
- **历史日志异常防污染**：Java 堆栈帧过滤新增 `org.redisson.`、`reactor.`、`io.projectreactor.`；拓扑/容器级裁决仅引用能与项目源码窗口对齐的根异常，无法对齐时摘要不引用且 `codeOrConfigLocation=null`，避免历史 Redis/NPE 异常被错绑到进程崩溃或 HTTP 500 工单。
- **前端容器状态标签**：容器状态新增 `PAUSED` 展示「容器已暂停 (Paused · 冻结)」，危险态徽标。

### 验证与发布
- 新增/补充单测覆盖容器状态解析、paused 裁决、第三方栈帧过滤与历史异常抑制；前端 `npm run build` 通过。
- 版本号同步至 `0.2.2`（`opspilot-web/package.json`、`opspilot-desktop/package.json`、`Cargo.toml`、`tauri.conf.json`）。
- 推送标签 `v0.2.2` 触发 `Release Desktop` 自动构建并发布 Windows 安装包（`.exe` / `.msi`）。

## v0.2.1 故障诊断精度与桌面端修复（2026-12-18）

### 后端诊断修复
- **拓扑根因容器精确绑定**：`ProjectTopologyEvidence` 新增 `containerNamesByNodeId`，只允许把一级根因节点绑定的容器作为根因容器证据，避免把长期 Exited 的 `ragent-redis` 错绑到 MCP / Ragent 主服务 / Ollama 故障。
- **ExitCode=137 不再一律判 OOM**：仅 `OOMKilled=true` 才判定为 OOM；其余 137 标记为 `SIGKILL (ExitCode 137, OOM_UNCONFIRMED)`，并在结论与建议中说明需核对是否人工停止 / `docker stop` 超时。
- **健康态诊断拦截**：新增错误码 `PROJECT_HEALTHY(10007)`，项目拓扑 HEALTHY 时手动诊断直接返回 400，不再生成假工单。
- **日志源升级**：默认档案与旧档案自动迁移为当前运行日志 `backend-run.log / backend-run.err.log / mcp-run.log / mcp-run.err.log`，不再读取过期历史日志；预置 `ragent-redis` 节点修正为宿主机 Redis 进程提示。
- **依赖受损级联标记**：在线节点若依赖链中存在离线节点（如 Neo4j 宕机时的 LightRAG），标为 `CASCADING_IMPACT` 并携带 `blockedBy`，RCA 连带影响与前端状态标签同步展示「在线 · 依赖受损」。
- **终态重复诊断合并**：同一故障指纹在 10 分钟窗口内命中近期终态工单时复用原工单并返回 `deduplicated=true`。

### 前端与桌面端
- 项目监控页新增「运行态指标（Actuator / Prometheus）」面板，未配置时展示明确配置引导；拓扑表/卡片区分「正常在线」与「在线 · 依赖受损」。
- 版本号同步至 `0.2.1`（`opspilot-web/package.json`、`opspilot-desktop/package.json`、`Cargo.toml`、`tauri.conf.json`）。
- 推送标签 `v0.2.1` 触发 `Release Desktop` 自动构建并发布 Windows 安装包（`.exe` / `.msi`）。
