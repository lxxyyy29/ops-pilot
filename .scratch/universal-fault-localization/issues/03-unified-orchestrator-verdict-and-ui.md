# 03: 接入多智能体编排大脑与结构化「故障锁定结论卡」

**What to build:**
将外部项目一键诊断彻底并入 OpsPilot 核心多智能体编排器（`InvestigationOrchestrator`），取代原有硬编码静态模板拼接。用户对任意已接入项目点击「一键深度锁定根因」后，系统创建关联 `target_project_id` 的真实 `OpsTicket`，通过 SSE 实时推送每一步深度下钻证据（`[EV-1..EV-N]`），由大模型（或熔断时的规则降级引擎）产出结构化的 `RcaVerdict`（锁定层级、置信度、一级根因对象、连带影响、源码/配置定位与最小修复动作），并在排障演练台顶部以高亮「故障锁定结论卡」清晰呈现。

**Blocked by:** 02

**Status:** ready-for-agent

- [ ] 提供 `POST /api/projects/{id}/diagnose` 接口，创建真实 `OpsTicket`（写入 `target_project_id`）并交由 `InvestigationOrchestrator` 执行，而非静态拼接报告
- [ ] 编排链路受完整双切面五层洋葱拦截链与 `[EV-x]` 证据防线约束：伪造或缺失证据编号的结论会被拦截重试，绝不放行无证据幻觉
- [ ] 诊断完成时持久化结构化 `rca_verdict_json`（包含 `lockLevel`、`confidence`、`primaryRootCause`、`cascadingImpacts`、`codeOrConfigLocation`、`recommendedAction`）
- [ ] 当 LLM 处于熔断（`OPEN`）或未配置密钥时，确定性规则引擎基于已采集的拓扑归约、容器退出码与根异常栈证据优雅降级产出 `DEGRADED_DONE` 与结构化 `RcaVerdict`
- [ ] 前端排障演练台顶部新增「故障锁定结论卡」，一眼展示锁定层级、一级根因、连带影响、可点击关联的 `[EV-x]` 证据及脱敏源码/配置位置，且与实时 SSE 推流无缝衔接（终态不重复重连）
- [ ] 新增端到端集成测试，验证任意接入项目从触发诊断到产出结构化 `RcaVerdict`（含正常 AI 路径与熔断降级路径）全链路通过
