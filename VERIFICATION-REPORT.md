# OpsPilot 验证报告（2026-12-17，本机实测）

本报告只记录本次在真实仓库 `C:\workspace\ops-pilot` 上实际执行过的验证命令与结果；未能实跑的项目单独列出原因，不再使用“静态括号计数式”离线校验充数。

## 一、本机环境

- Windows 11，JDK 17（`C:\Program Files\Java\jdk-17`），Maven 3.9.9，Node/npm（Vite 6.4.6），Git（`D:\Git\cmd`）。
- 本机未运行 MySQL(13306) / PostgreSQL(15432) / Redis(16379) / RocketMQ(9876)；Docker CLI 存在但 Docker daemon 未启动；未安装 Rust/Cargo 工具链。
- 注：运行 Maven 前需保证 `C:\Windows\System32` 位于 `PATH` 前部，否则 surefire fork 调用 `chcp` 失败；运行 git 相关单测需 `D:\Git\cmd` 在 `PATH` 中。

## 二、实际执行的验证

| 项目 | 命令 | 结果 |
| :--- | :--- | :--- |
| 后端编译（含测试源码） | `mvn -B -pl opspilot-bootstrap -am test-compile` | **BUILD SUCCESS**（39 main + 24 test sources） |
| 后端打包（与 `opspilot-bootstrap/Dockerfile` 同款命令） | `mvn -B -pl opspilot-bootstrap -am clean package -DskipTests` | **BUILD SUCCESS**，产出 `opspilot-bootstrap-0.1.0-SNAPSHOT.jar` 94.5 MB（Spring Boot 可执行 jar） |
| 免中间件单元测试（7 个类） | `mvn -B -pl opspilot-bootstrap test -Dtest=ExecutorIsolationTest,TargetProjectDiscoveryAndReducerTest,ProjectDeepProbeAndSandboxTest,ProjectRemediationAdapterTest,JwtTokenServiceTest,WebhookSignatureVerifierTest,JacksonConfigTest` | **17 / 17 通过**（含新增 `JacksonConfigTest`；`ProjectDeepProbeAndSandboxTest` 需 `git` 在 PATH 中，缺 git 时 1 条用例失败属环境因素） |
| 前端依赖安装 | `cd opspilot-web; npm install --no-audit --no-fund` | 成功（新增 280 包，`package-lock.json` 已更新，支持 `npm ci`） |
| 前端生产构建 | `npm run build` | **成功**：主包 `index` 183.84 kB (gzip 56.06)，`vendor-antd` 787.27 kB (gzip 245.66)，`vendor-react` 143.42 kB，`vendor-misc` 38.59 kB，`vendor-icons` 20.69 kB；PWA generateSW 预缓存 23 项 1468 KiB，生成 `dist/sw.js` |
| 配置文件语法 | SnakeYAML 解析 `docker-compose.yml`、`application*.yml`；`ConvertFrom-Json` 校验 `tauri.conf.json`、`capabilities/default.json`、两份 `package.json` | 全部通过 |
| 个人路径/隐私扫描 | 全仓库（排除 `node_modules/target/dist/.git`）检索 `<user>`、`<workspace>`、`<docs>`、`C:\Users\` | **0 命中** |

### 关键单测覆盖点

- `JwtTokenServiceTest`（4）：签发/验签、篡改拒绝、过期拒绝、角色声明。
- `WebhookSignatureVerifierTest`（3）：合法 HMAC 通过、篡改/错误签名拒绝、缺签名拒绝。
- `JacksonConfigTest`（1，新增）：安全整数范围（±9007199254740991）仍序列化为 JSON number；19 位雪花 ID 与 `Long.MAX_VALUE` 序列化为 string；null 仍为 null。
- `ProjectDeepProbeAndSandboxTest`（4）：敏感文件黑名单（`.env`、`tls.key`）、路径穿越拦截、±25 行窗口截断与脱敏、受控 HTTP 日志拉取脱敏、本地 Git 提交读取。
- `ProjectRemediationAdapterTest`（1）、`TargetProjectDiscoveryAndReducerTest`（3）、`ExecutorIsolationTest`（1）。

## 三、本次修复后已完成的静态/逻辑核对

- `AlertController.ingest`：HMAC 校验通过 **或** 当前登录身份为 `ROLE_ONCALL_SRE` / `ROLE_ADMIN` 时放行；匿名无签名仍 403。
- `GlobalExceptionHandler`：`AccessDeniedException` → HTTP 403 + `TOOL_PERMISSION_DENIED`；兜底异常返回通用 `INTERNAL_ERROR` 文案。
- `docker-compose.yml`：`opspilot-web` 改为仓库根上下文构建 `opspilot-web/Dockerfile`，删除宿主 `dist` 与 nginx 配置挂载；4 个数据面服务端口均绑定 `127.0.0.1`；`rmq-broker` 挂载 `docker/rocketmq/broker-docker.conf`（`brokerIP1 = rmq-broker`）；后端注入 `OPSPILOT_GIT_SANDBOX_DIR=/var/lib/opspilot/git-sandbox` 与 `OPSPILOT_ALLOWED_ROOTS`。
- `opspilot-desktop/src-tauri/tauri.conf.json`：`frontendDist` 修正为 `../../opspilot-web/dist`（原 `../opspilot-web/dist` 会指向不存在的 `opspilot-desktop/opspilot-web/dist`）；`bundle.icon` 含 `32x32.png`、`128x128.png`、`128x128@2x.png`、`icon.ico`（16/24/32/48/64/128/256 多尺寸）。
- `.dockerignore`：排除 `.git`、`**/node_modules`、`**/dist`、`**/target`、`.env*`（保留 `.env.example`）等，避免构建上下文过大或泄密。
- `.env.example`：CORS 追加 `http://localhost`、`http://tauri.localhost`、`tauri://localhost`；`OPSPILOT_GIT_SANDBOX_DIR` 注释说明本机默认与容器覆盖方式。

## 四、本机未能实跑的项目（需在你的环境补验）

1. **依赖中间件的 Spring 集成测试**（`@SpringBootTest` 系列：`HitlZeroTrustAndVerifierIntegrationTest`、`MinimalVerticalSliceE2ETest`、`VerticalSliceIntegrationTest`、`ProjectThreeTriggersIntegrationTest`、`AlertStormAndBloomCacheTest`、`GovernanceRateLimitAndCircuitBreakerTest` 等）：本机未启动 MySQL/PG/Redis/RocketMQ。已做源码级适配（MockMvc 补 `X-OpsPilot-Signature` 头、改用 `ObjectMapper` 生成原始请求体、注入 `JwtTokenService` 签发 VIEWER/ONCALL_SRE JWT、新增「伪造 X-Operator 无 JWT → 401」「VIEWER 审批 → 403」断言），但需在中间件就绪后执行 `mvn test` 确认全绿。
   ```powershell
   docker compose up -d mysql postgres redis rmq-namesrv rmq-broker
   mvn test
   ```
2. **Docker 镜像构建与 `docker compose up`**：Docker daemon 未启动，未实跑 `docker compose build`。
3. **Tauri 桌面端 `cargo`/`tauri build`**：未安装 Rust 工具链，仅校验配置 JSON 与图标文件存在性。