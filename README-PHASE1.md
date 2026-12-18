# OpsPilot Phase 1（Web / PWA MVP）接入与运行指南

本文件说明 Phase 1 安全加固 + PWA + 容器网关改造在仓库中的实际落地方式。所有代码已直接合入仓库目录，不再是独立覆盖包。

## 一、改造包含什么

- **后端安全层（`opspilot-bootstrap`）**：无状态 JWT 登录（`POST /api/auth/login`、`GET /api/auth/me`）、`VIEWER < ONCALL_SRE < ADMIN` RBAC 权限矩阵、`CorsConfigurationSource` 环境变量化、告警 Webhook `X-OpsPilot-Signature` HMAC-SHA256 校验、HITL 审批人从 JWT 解析（不再信任 `X-Operator`）、Long 精准序列化（安全整数保持 number，19 位雪花 ID 输出 string）。
- **前端（`opspilot-web`）**：登录弹窗、连接设置弹窗、`fetchEventSource` 替代原生 `EventSource`（携带 `Authorization` 与 `Last-Event-ID`）、PWA Manifest + Service Worker（`/api/`、`/actuator/` 走 `NetworkOnly`）、Vite 分包（vendor-antd / vendor-react / vendor-icons / vendor-misc）。
- **网关与编排**：`opspilot-bootstrap/Dockerfile` 与 `opspilot-web/Dockerfile` 多阶段构建、`docker/nginx/nginx.conf`（SPA 回退、API 反代、SSE 关闭缓冲）、根目录 `.dockerignore`、`docker/rocketmq/broker-docker.conf`（容器内 `brokerIP1 = rmq-broker`）。
- **桌面端（`opspilot-desktop`）**：Tauri 2.0 工程，系统托盘、单实例、关闭最小化到托盘、原生通知、窗口状态记忆、外链在系统浏览器打开、全局快捷键 `Ctrl+Shift+O` 呼出/隐藏主窗口；应用内提供命令面板（`Ctrl/⌘+K`）、工单排障报告 Markdown 导出、检查更新与系统通知提醒；详见 `opspilot-desktop/README.md`。

## 二、Windows 本地启动（PowerShell）

1. 准备环境变量（`.env` 已被 `.gitignore` 忽略，严禁提交）：
   ```powershell
   Copy-Item .env.example .env
   ```
   至少替换 `OPSPILOT_JWT_SECRET`（≥ 32 字节随机串）、`OPSPILOT_WEBHOOK_SECRET` 及三个角色密码（`OPSPILOT_ADMIN_PASSWORD` / `OPSPILOT_SRE_PASSWORD` / `OPSPILOT_VIEWER_PASSWORD`）。

2. **方式 A：全栈一键容器启动**（前端由 `opspilot-web/Dockerfile` 在容器内 `npm ci && npm run build`，无需宿主机预构建 dist）：
   ```powershell
   docker compose up -d --build
   ```
   - 浏览器访问 `http://127.0.0.1`（端口可用 `OPSPILOT_WEB_PORT` 调整）。
   - 数据面端口（MySQL `13306`、PG `15432`、Redis `16379`、RocketMQ `9876/10909/10911/10912`）均已绑定 `127.0.0.1`，仅本机可访问。
   - 后端默认 profile 为 `docker`，沙箱目录固定为容器卷 `/var/lib/opspilot/git-sandbox`，项目白名单根目录由 `OPSPILOT_ALLOWED_ROOTS` 控制（默认 `/workspace/targets`）；按需把宿主机靶场项目目录挂载进容器并同步调整该变量。

3. **方式 B：本机开发模式**
   ```powershell
   docker compose up -d mysql postgres redis rmq-namesrv rmq-broker
   mvn -pl opspilot-bootstrap spring-boot:run
   cd opspilot-web; npm install; npm run dev
   ```
   前端默认 `http://127.0.0.1:5173`，后端 `http://127.0.0.1:8080`。本机模式沙箱目录默认 `./.git-sandbox`，可通过 `OPSPILOT_GIT_SANDBOX_DIR`、`OPSPILOT_ALLOWED_ROOTS` 覆盖；`OPSPILOT_RAGENT_DIR` 默认留空（不启用 ragent 目标项目，不再硬编码个人路径）。

4. **桌面端打包**（需另行安装 Rust 与 VS Build Tools，详见 `opspilot-desktop/README.md`）：
   ```powershell
   cd opspilot-desktop; npm install; npm run build
   ```

## 三、安全与验收入口

- **演示模式**：未配置后端时前端自动进入互动演示，无需登录。
- **直连后端**：点击右上角「登录」，用 `oncall-sre` 可查看工单、订阅 SSE 并审批 HITL；`viewer` 仅只读；`admin` 可操作靶场（需 `OPSPILOT_SIMULATOR_ENABLED=true`）与熔断器重置。
- **告警注入 `POST /api/alerts/ingest`**：匿名请求必须携带合法 `X-OpsPilot-Signature`（对原始请求体做 HMAC-SHA256）；已登录的 `ONCALL_SRE` / `ADMIN` 控制台调用可免签直通；`VIEWER` 或伪造签名返回 403/401。
- **权限不足语义**：方法级 `@PreAuthorize` 拒绝统一由 `GlobalExceptionHandler` 转为 HTTP 403 + `TOOL_PERMISSION_DENIED`，未登录为 401；未预期异常不再泄漏内部堆栈/消息。
- **CORS 默认来源**：`http://127.0.0.1:5173,http://localhost:5173,http://tauri.localhost,tauri://localhost`，可用 `OPSPILOT_CORS_ALLOWED_ORIGINS` 覆盖。
- **PWA**：DevTools → Application → Manifest 可见「OpsPilot · 智能排障驾驶舱」安装入口；Service Worker 中 `/api/` 与 `/actuator/` 为 `NetworkOnly`。