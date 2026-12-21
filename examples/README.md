# 示例一键跑通

1. 起中间件与后端（根 README 快速启动）。
2. 建 API Key（推荐方式）：用 `ADMIN` 登录控制台，进入「我的项目监控与接入中心 → AI 凭证与审计」一键生成 `VIEWER`（只读查证据/MCP）或 `ONCALL_SRE`（上报信号）凭证；明文只展示一次，库中仅存 SHA-256。
   （也兼容手动 SQL：`INSERT INTO ops_api_key(key_name,key_hash,key_prefix,role) VALUES('demo',SHA2('你的明文Key',256),'opk_demo','ONCALL_SRE');`）
3. 发信号（任选其一，可用格式：`jsonlog` / `otlp` / `prometheus` / `health` / `docker`）：
```bash
curl -X POST http://127.0.0.1:8080/api/ingest/health -H 'X-OpsPilot-Api-Key: 你的明文Key' -H 'Content-Type: application/json' -d '{"status":"DOWN","service":"demo"}'
curl -X POST http://127.0.0.1:8080/api/ingest/jsonlog -H 'X-OpsPilot-Api-Key: 你的明文Key' -d '{"level":"ERROR","service":"demo","msg":"db timeout"}'
curl -X POST http://127.0.0.1:8080/api/ingest/docker -H 'X-OpsPilot-Api-Key: 你的明文Key' -d '{"container":"demo-1","action":"die","exitCode":"137"}'
curl 'http://127.0.0.1:8080/api/ingest/signals?service=demo&limit=10' -H 'X-OpsPilot-Api-Key: 你的明文Key'
curl -X POST 'http://127.0.0.1:8080/api/ingest/backfill?limit=100' -H 'X-OpsPilot-Api-Key: 你的明文Key'
```
4. 示例服务：`python examples/demo-service/app.py`，访问 /health /metrics。
5. 云端实测转发（第 1 种项目 cloud-py-api，Python 标准库 HTTP API）：
```bash
# 干跑：只看将上报的 health/metrics，不连 OpsPilot
TARGET_BASE=http://<云服务器IP>:8080 python3 examples/cloud-py-api/forward.py --once --dry-run
# 真转发到本地演示栈（Key 需 ONCALL_SRE）：故障注入 /fault/on 后 health 变 ERROR 信号
TARGET_BASE=http://<云服务器IP>:8080 OPSPILOT_BASE=http://127.0.0.1:18088 OPSPILOT_API_KEY=opk_xxx python3 examples/cloud-py-api/forward.py --interval 30
```
6. 证据 API：`GET /api/evidence/tickets/{ticketNo}`（VIEWER 或 API Key），含已关联信号 `signals`。
   关联规则：ERROR/FATAL 信号落库时，同 `service` 恰有一张活跃工单才自动关联（接入返回 `ticketIds`）；多张活跃工单不猜、留空，避免证据误挂。
