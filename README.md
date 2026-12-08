# OpsPilot

企业级智能工单与故障排障多智能体平台（Java 17 / Spring Boot 3.3 / MySQL 8 / PostgreSQL `pgvector` / Redis 7 / RocketMQ 5）。

## 模块结构（严格单向依赖）

- `opspilot-common`：统一枚举（含合法状态跃迁矩阵）、错误码、`Result`、`TraceContext(TTL)`，预留六边形 SPI 端口（Phase 1 补齐）
- `opspilot-alert`：告警风暴收敛、工单领域模型、MySQL CAS 状态机、工单查询布隆防穿透
- `opspilot-rag`：SOP 文档 PG 事务入库、Java 中文运维分词与 `pgvector` + `tsvector` RRF 混合检索
- `opspilot-gov`：Redis+Lua 优先级预留+老化防饥饿限流、三态熔断器、RocketMQ 延时消息封装
- `opspilot-agent`：`AgentRuntime` SPI、双切面五层洋葱中间件、多 Agent DAG 编排、HITL 零信任审批与僵尸巡检
- `opspilot-bootstrap`：启动入口、REST/SSE 断线回放、三数据源物理隔离、内置故障靶场（Fault Simulator）

## 快速启动

1. 复制环境变量模板并填入个人密钥（`.env` 已在 `.gitignore` 中排除，严禁入库）：
   ```powershell
   Copy-Item .env.example .env
   ```
2. 启动 4 大基础中间件（已配置本机轻量内存限额）：
   ```powershell
   docker compose up -d
   ```
3. 编译并运行测试：
   ```powershell
   mvn test
   ```
