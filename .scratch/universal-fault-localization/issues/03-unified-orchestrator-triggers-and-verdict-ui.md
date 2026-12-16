# 03: 三入口触发收敛、接入多智能体大脑与「故障锁定结论卡」

**What to build:**
打通外部项目的三大触发入口（控制台一键深度巡检、带 `projectKey` 的标准告警 Webhook、按项目可开关的后台定时巡检与活跃指纹防刷屏收敛），全部统一建单并交由 `InvestigationOrchestrator` 驱动深度下钻取证与证据防线校验，产出并持久化结构化 `RcaVerdict`（正常 AI 与熔断降级 `DEGRADED_DONE` 均支持），并在排障演练台顶部以高亮「故障锁定结论卡」清晰展示根因位置与证据锚点。

**Blocked by:** 02

**Status:** ready-for-agent

- [ ] 提供 `POST /api/projects/{id}/diagnose` 接口，并在 `POST /api/alerts/ingest` 中兼容可选 `projectKey` 字段，统一创建关联 `target_project_id` 的真实 `OpsTicket` 并交由 `InvestigationOrchestrator` 执行
- [ ] 实现后台定时巡检调度器：仅对开启 `patrol_enabled` 且到期的项目执行轻探针，发现故障时生成确定性指纹 `patrol:{projectKey}:{rootCauseHash}` 走既有 Redis Lua + MySQL `uk_active_fingerprint` 收敛，同一持续故障只建 1 张工单不刷屏
- [ ] 外部项目诊断全程受双切面五层洋葱拦截链与 `[EV-x]` 证据防线约束，完成时持久化结构化 `rca_verdict_json`（含 `lockLevel`、`confidence`、`primaryRootCause`、`cascadingImpacts`、`codeOrConfigLocation`、`recommendedAction`）
- [ ] 当 LLM 处于熔断（`OPEN`）或未配置密钥时，确定性规则引擎基于拓扑归约、容器退出码与 4 语言根异常证据优雅降级产出 `DEGRADED_DONE` 与结构化 `RcaVerdict`
- [ ] 前端排障演练台顶部新增「故障锁定结论卡」，清晰呈现锁定层级、置信度、一级根因、连带影响、脱敏前后 25 行代码/配置定位及可展开 `[EV-x]` 证据，并与实时 SSE 推流无缝衔接
- [ ] 新增集成测试验证三入口建单、定时巡检同指纹收敛防刷屏、AI 正常路径与熔断降级路径均产出结构化 `RcaVerdict`
