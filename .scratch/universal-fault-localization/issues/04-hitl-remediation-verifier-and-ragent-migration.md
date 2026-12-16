# 04: 本机容器与远端白名单 Webhook 零信任 HITL 自愈 + 回归验证

**What to build:**
补齐通用项目故障锁定的自愈闭环：当根因锁定为离线容器或可自愈的远端服务故障时，AI 发起高危修复提案并在 `ops_ticket_action` 固化目标项目与动作参数，工单挂起至 `PENDING_APPROVAL`；值班人在排障演练台点击「批准执行」后，服务端严格按档案白名单执行本机 Docker `start/restart` 或调用预登记的远端自愈 Webhook（代码/配置类问题严禁自动改盘），随后触发 `VerifierAgent` 自动重新探活确认节点翻绿并闭环工单为 `RESOLVED`。同时清理历史硬编码 `RagentMonitorService` 冗余代码并更新项目文档。

**Blocked by:** 03

**Status:** ready-for-agent

- [ ] 定义并实现 `ProjectRemediationPort`（支持本机白名单 Docker `start/restart` 与远端项目预登记白名单自愈 Webhook），注册为高危修复工具并受 HITL 高危闸门拦截
- [ ] 延续服务端零信任审批机制：前端仅可提交 `APPROVE / REJECT` 与备注，改包篡改容器名/Webhook URL、跨项目或跨工单越权审批 100% 拦截；代码/配置类根因严禁自动改盘
- [ ] 审批执行完成后进入 `VERIFYING`，由 `VerifierAgent` 复查目标项目拓扑与健康状态：目标组件恢复在线则 CAS 闭环 `RESOLVED`；未恢复则按既有策略最多重查 1 次后转 `MANUAL_REQUIRED`
- [ ] 移除历史硬编码 Ragent 专属诊断模板逻辑（如需兼容旧 URL 仅保留向 `ragent-local` 档案的薄代理），保持代码库高内聚
- [ ] 同步更新仓库 `README.md` 说明通用多语言项目接入、三入口触发与深度故障锁定闭环能力
- [ ] 新增集成测试覆盖 Docker 启停与远端 Webhook 桩的 HITL 挂起、并发审批仲裁、越权篡改拦截与 `VerifierAgent` 自动复查闭环，全仓 `mvn test` 与前端构建全绿
