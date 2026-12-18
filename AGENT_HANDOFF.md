# OpsPilot 交接说明（给其他 Agent 看）

更新：2026-12-19 01:29 定时迭代（信号-工单关联）后。未提交、未推送 GitHub（等用户决定）。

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

## 还剩局限 / 下一步
历史信号回填关联未做；OTLP 只做 logs（traces/metrics 未做）；Docker/K8s 事件适配器未做；API Key 管理 UI/配额未做；找 3 个团队试用验证付费意愿后再决定计费。下一步建议：Docker 事件适配器（source=docker，容器 die/OOM→ERROR）或历史信号回填，二选一小步。

## 1.0.0（2026-12-19，用户授权迭代到 1.0，含上传代码+更新桌面软件）
已完成：版本统一 1.0.0（根 pom+6 子模块 parent+opspilot-web/desktop package.json+tauri.conf.json+Cargo.toml，原后端 0.1.0-SNAPSHOT/前端桌面 0.2.2）；.gitignore 补 node_modules/dist/*.bak/src-tauri/target；新增 docs/1.0验收.md（13 项验收，9 项已落地）。定时迭代 cron 本轮（信号-工单关联）已先完成，无冲突。
未完成/阻塞（诚实标注）：
1. 上传 GitHub lxxyyy29/ops-pilot 未做：GitHub 连接器 not_connected，需用户 OAuth 授权+安装 App 选仓库（https://agent.meta.ai/connectors/connect/github），或本机 git push。推送前须查 .env/密钥未入清单（.gitignore 已覆盖）。
2. 桌面软件未构建更新：PC 无 shell 通道跑不了 tauri build；本机 `cd opspilot-desktop; npm run build`，产物 src-tauri/target/release，旧版保留回滚，桌面快捷方式 D:\\Desktop\\OpsPilot.lnk 指向已安装版 C:\\Users\\19795\\AppData\\Local\\OpsPilot\\opspilot-desktop.exe，构建后覆盖该 exe 前先备份旧版。另：package-lock 两处版本已同步 1.0.0；无 Cargo.lock（构建不可复现，1.1 生成）；docs/SecurityConfig.java.bak-20261219 已被 *.bak-* 忽略，发布前可移出。
3. Java 单测/docker 实跑未验证（无 shell/VM 无 Java），命令见 docs/1.0验收.md。
判断：1.0 优化方向已明确（验收清单），未操控电脑调反重力/Gemini——用户正在用电脑通话，GUI 抢占不划算；拿不准的方向性问题再调。

## 禁区
不泄露密钥（.env 不入库）；代码/配置类问题严禁自动改盘；高危修复必须 HITL 审批。上传代码已获用户授权（2026-12-19），但连接器未连接前不要绕道用聊天里的令牌。
