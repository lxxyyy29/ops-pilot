# OpsPilot 全部改造变更清单（Phase 1 Web/PWA + Phase 2 Tauri 2.0）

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
