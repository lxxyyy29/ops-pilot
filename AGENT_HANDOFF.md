# OpsPilot 交接说明（给其他 Agent 看）

更新：2026-12-20 14:45（**`v1.1.0` 已推送 `origin/main`：`6da6cb4`，tag `v1.1.0` 已建**）。

## 当前最新状态（2026-12-20 14:45 · 先读这一段）
- **版本与远端**：全仓版本统一 **`1.1.0`**；`origin/main` = `6da6cb4`（线性基于 `v1.0.0` `3753ad4`），tag `v1.1.0` 已推（触发 GitHub Actions CI + `Release Desktop` Windows 打包）。
- **已落地能力（相对 `v0.2.2`）**：
  - 只读证据 API：`GET /api/evidence/tickets/{ticketNo}`（含 `signals`，不暴露 `alertPayload` 与内部指纹，`VIEWER+`）
  - 语言无关通用接入（5 适配器）：`POST /api/ingest/{jsonlog|otlp|prometheus|health|docker}`（`otlp` 支持 Logs + **Traces**；`prometheus` 解析 `{label}` 提 `serviceName` 且 `up 0`→`ERROR`；`docker` 支持 `oom/die/unhealthy`）；`GET /api/ingest/sources`（`VIEWER+`）、`GET /api/ingest/signals`（`service`/`unlinkedOnly` 可选）、`POST /api/ingest/backfill` 幂等回填
  - 信号自动关联与表初始化：ERROR/FATAL 且同服务唯一活跃工单才挂 `ticket_id`；`SignalSchemaInitializer` 启动幂等 `CREATE TABLE IF NOT EXISTS`
  - API Key 管理与审计（`ADMIN`）：`/api/admin/api-keys` 签发（明文一次、库存 SHA-256）/列表统计/启停/删除/`GET /audit`；`ApiKeyAuthenticationFilter` 角色白名单归一化
  - 只读 MCP 服务：`tools/opspilot-mcp/server.py`（`1.1.0`），支持 `OPSPILOT_API_KEY` 与 `OPSPILOT_TOKEN`，暴露 `get_evidence` / `list_tickets` / `get_signals`（零写工具），兼容 UTF-8 BOM 与非法 JSON `-32700`
  - 前端接入中心（白话中文 + 括号术语）：`AgentTimelineStage` 展示工单关联外部信号；`SignalAndKeyHub` 嵌入 `ProjectAccessView`（「项目监控与拓扑」｜「通用信号接入」｜「AI 凭证与审计」），保持 `Alt+1~4` 不变
  - CI 与文档：`.github/workflows/ci.yml` 已纳入全部 4 个新单测类；`docker-compose.yml` 镜像同步 `opspilot-web:1.1.0`；`Cargo.lock` 已同步 `1.1.0`
- **已验证**：CI 非 Spring 单元测 `38/38` 通过；`opspilot-web` `npm run build`（含 PWA `sw.js`）通过；MCP 握手/`tools/list`/`ping`/BOM/非法 JSON/缺凭证提示通过。
- **未验证 / 真实待办**：
  - 未跑：Docker Desktop 未启动 → Spring 集成测试与 `docker compose up -d --build` 实跑未验证；本机 `tauri build` 未跑（走 GitHub `release.yml` 云端打包）。
  - 仍待做：OTLP Metrics 适配器、K8s Events 适配器、API Key 配额/限流策略、付费意愿验证（找 3 个团队试用）；确认 GitHub Actions `v1.1.0` 流水线与 Release 安装包状态。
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
