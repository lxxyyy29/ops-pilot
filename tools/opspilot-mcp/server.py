#!/usr/bin/env python3
"""OpsPilot MCP 适配层 v1.2.0（P1-4：外部 AI 的排障子 agent）。

纯标准库，支持双传输：
  - 默认 stdio JSON-RPC 2.0：python tools/opspilot-mcp/server.py
  - 可选 HTTP JSON-RPC：python tools/opspilot-mcp/server.py --http --host 127.0.0.1 --port 8765
    （端点 POST /mcp，建议设置 OPSPILOT_MCP_HTTP_TOKEN 启用 Bearer 校验）

环境变量：
  - OPSPILOT_BASE               后端地址（默认 http://127.0.0.1:8080）
  - OPSPILOT_API_KEY            推荐：API Key（X-OpsPilot-Api-Key，VIEWER 只读或 ONCALL_SRE 触发排查）
  - OPSPILOT_TOKEN              兼容：JWT（Authorization: Bearer）
  - OPSPILOT_MCP_ALLOW_TRIGGER  设为 true 时额外暴露受控工具 start_investigation（仍零审批/零自愈/零改盘）
  - OPSPILOT_MCP_HTTP_TOKEN     HTTP 模式可选入站 Bearer 鉴权令牌

安全边界：默认严格只读（7 工具），即使开启 trigger 也只允许建单/发起排查，
严禁提供任何审批 HITL、执行修复、修改配置或删除数据的工具。
"""
import argparse
import hmac
import json
import os
import sys
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, HTTPServer

SERVER_VERSION = "1.2.0"
BASE = os.environ.get("OPSPILOT_BASE", "http://127.0.0.1:8080").rstrip("/")
API_KEY = os.environ.get("OPSPILOT_API_KEY", "").strip()
TOKEN = os.environ.get("OPSPILOT_TOKEN", "").strip()
ALLOW_TRIGGER = os.environ.get("OPSPILOT_MCP_ALLOW_TRIGGER", "false").strip().lower() in ("1", "true", "yes")
HTTP_TOKEN = os.environ.get("OPSPILOT_MCP_HTTP_TOKEN", "").strip()

READ_ONLY_TOOLS = [
    {
        "name": "get_evidence",
        "description": "按工单号获取结构化故障证据包（结论卡+事件链+证据快照+关联信号 signals+故障前30分钟疑似变更 recentChanges），只读、不暴露告警原文与指纹",
        "inputSchema": {
            "type": "object",
            "properties": {
                "ticket_no": {"type": "string", "description": "工单编号，如 OPS-DEMO-001"}
            },
            "required": ["ticket_no"],
        },
    },
    {
        "name": "get_rca_verdict",
        "description": "只读精简版故障锁定结论卡（lockLevel / confidence / primaryRootCause / cascadingImpacts / codeOrConfigLocation / recommendedAction / recentChanges），节省上下文",
        "inputSchema": {
            "type": "object",
            "properties": {
                "ticket_no": {"type": "string", "description": "工单编号，如 OPS-DEMO-001"}
            },
            "required": ["ticket_no"],
        },
    },
    {
        "name": "get_recent_changes",
        "description": "查询指定工单同服务在故障前时间窗内的代码提交 / CI 发布变更（默认 30 分钟，范围 5-1440 分钟），只读",
        "inputSchema": {
            "type": "object",
            "properties": {
                "ticket_no": {"type": "string", "description": "工单编号"},
                "window_minutes": {"type": "integer", "description": "回看分钟数，默认 30（5-1440）"},
            },
            "required": ["ticket_no"],
        },
    },
    {
        "name": "search_runbook",
        "description": "在 PostgreSQL 16 (pgvector + 中文分词 GIN) SOP 知识库中混合检索排障手册（RRF 融合），只读",
        "inputSchema": {
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "故障症状或关键词，如 'HikariCP 连接池耗尽'"},
                "domain": {"type": "string", "description": "可选：DB / REDIS / MQ / APP / UNKNOWN"},
                "top_k": {"type": "integer", "description": "可选：返回条数（1-10），默认 5"},
            },
            "required": ["query"],
        },
    },
    {
        "name": "generate_postmortem",
        "description": "按工单号生成过证据防线校验的复盘报告（Postmortem JSON + Markdown，拦截伪造 [EV-x] 并标出待确认项），只读",
        "inputSchema": {
            "type": "object",
            "properties": {
                "ticket_no": {"type": "string", "description": "工单编号"}
            },
            "required": ["ticket_no"],
        },
    },
    {
        "name": "list_tickets",
        "description": "列出最近排障工单，可按状态/严重度过滤，只读",
        "inputSchema": {
            "type": "object",
            "properties": {
                "status": {"type": "string", "description": "可选：如 PENDING_APPROVAL / RESOLVED / DEGRADED_DONE"},
                "severity": {"type": "string", "description": "可选：P0 / P1 / P2"},
                "limit": {"type": "integer", "description": "可选：返回条数上限"},
            },
        },
    },
    {
        "name": "get_signals",
        "description": "查询最近接入的通用信号（change/jsonlog/otlp/prometheus/health/docker），可按服务名或未关联状态过滤，只读",
        "inputSchema": {
            "type": "object",
            "properties": {
                "service": {"type": "string", "description": "可选：服务名"},
                "unlinked_only": {"type": "boolean", "description": "可选：仅查看尚未关联工单的信号"},
                "limit": {"type": "integer", "description": "可选：返回条数上限（1-200）"},
            },
        },
    },
]

TRIGGER_TOOL = {
    "name": "start_investigation",
    "description": "【受控写操作·仅需 ONCALL_SRE/ADMIN 凭证】对指定接入项目发起一次只读深度故障锁定排查（只建单/收敛/取证，绝不自动执行任何修复或审批）",
    "inputSchema": {
        "type": "object",
        "properties": {
            "project_id": {"type": "integer", "description": "接入项目 ID"},
            "severity": {"type": "string", "description": "可选：P0 / P1 / P2，默认 P1"},
            "reason": {"type": "string", "description": "触发原因说明"},
        },
        "required": ["project_id"],
    },
}


def get_tools():
    return READ_ONLY_TOOLS + ([TRIGGER_TOOL] if ALLOW_TRIGGER else [])


def auth_headers(has_json_body=False):
    headers = {"Accept": "application/json"}
    if has_json_body:
        headers["Content-Type"] = "application/json"
    if API_KEY:
        headers["X-OpsPilot-Api-Key"] = API_KEY
    elif TOKEN:
        headers["Authorization"] = f"Bearer {TOKEN}"
    else:
        raise ValueError("未配置 OPSPILOT_API_KEY 或 OPSPILOT_TOKEN（建议签发只读 VIEWER API Key）")
    return headers


def call_api(path, method="GET", body=None):
    data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, headers=auth_headers(data is not None), method=method)
    with urllib.request.urlopen(req, timeout=30) as r:
        return r.read().decode("utf-8")


def _require_ticket_no(args):
    ticket_no = str(args.get("ticket_no") or "").strip()
    if not ticket_no:
        raise ValueError("ticket_no 不能为空")
    return ticket_no


def handle(msg):
    if not isinstance(msg, dict):
        return {"jsonrpc": "2.0", "id": None, "error": {"code": -32600, "message": "invalid request"}}
    method, mid = msg.get("method"), msg.get("id")
    if method == "initialize":
        return {
            "jsonrpc": "2.0",
            "id": mid,
            "result": {
                "protocolVersion": "2024-11-05",
                "capabilities": {"tools": {}},
                "serverInfo": {"name": "opspilot-evidence", "version": SERVER_VERSION},
            },
        }
    if method == "notifications/initialized":
        return None
    if method == "ping":
        return {"jsonrpc": "2.0", "id": mid, "result": {}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": mid, "result": {"tools": get_tools()}}
    if method == "tools/call":
        p = msg.get("params") or {}
        name, args = p.get("name"), p.get("arguments") or {}
        try:
            if name == "get_evidence":
                tn = _require_ticket_no(args)
                text = call_api("/api/evidence/tickets/" + urllib.parse.quote(tn, safe=""))
            elif name == "get_rca_verdict":
                tn = _require_ticket_no(args)
                raw = json.loads(call_api("/api/evidence/tickets/" + urllib.parse.quote(tn, safe="")))
                d = raw.get("data") or {}
                slim = {
                    "ticketNo": d.get("ticketNo"),
                    "serviceName": d.get("serviceName"),
                    "status": d.get("status"),
                    "severity": d.get("severity"),
                    "rcaSummary": d.get("rcaSummary"),
                    "rcaVerdict": d.get("rcaVerdict"),
                    "recentChanges": d.get("recentChanges") or [],
                }
                text = json.dumps({"code": raw.get("code", 0), "data": slim}, ensure_ascii=False)
            elif name == "get_recent_changes":
                tn = _require_ticket_no(args)
                win = int(args.get("window_minutes") or 30)
                win = max(5, min(win, 1440))
                text = call_api(
                    "/api/evidence/tickets/" + urllib.parse.quote(tn, safe="") + f"/changes?windowMinutes={win}"
                )
            elif name == "search_runbook":
                query = str(args.get("query") or "").strip()
                if not query:
                    raise ValueError("query 不能为空")
                params = {"query": query, "topK": max(1, min(int(args.get("top_k") or 5), 10))}
                if args.get("domain"):
                    params["domain"] = str(args["domain"]).strip().upper()
                text = call_api("/api/kb/search?" + urllib.parse.urlencode(params))
            elif name == "generate_postmortem":
                tn = _require_ticket_no(args)
                text = call_api("/api/evidence/tickets/" + urllib.parse.quote(tn, safe="") + "/postmortem")
            elif name == "list_tickets":
                params = {
                    k: args[k]
                    for k in ("status", "severity", "limit")
                    if args.get(k) is not None and args.get(k) != ""
                }
                q = urllib.parse.urlencode(params)
                text = call_api("/api/tickets" + ("?" + q if q else ""))
            elif name == "get_signals":
                params = {}
                if args.get("service"):
                    params["service"] = str(args["service"])
                if args.get("unlinked_only") is not None:
                    params["unlinkedOnly"] = "true" if args["unlinked_only"] else "false"
                if args.get("limit") is not None:
                    params["limit"] = int(args["limit"])
                q = urllib.parse.urlencode(params)
                text = call_api("/api/ingest/signals" + ("?" + q if q else ""))
            elif name == "start_investigation":
                if not ALLOW_TRIGGER:
                    raise ValueError("start_investigation 未启用（需设置 OPSPILOT_MCP_ALLOW_TRIGGER=true 并使用 ONCALL_SRE 凭证）")
                pid = int(args.get("project_id") or 0)
                if pid <= 0:
                    raise ValueError("project_id 必须为正整数")
                payload = {
                    "severity": str(args.get("severity") or "P1").upper(),
                    "reason": str(args.get("reason") or "Triggered via MCP sub-agent"),
                    "sync": True,
                    "allowDegradedFallback": True,
                }
                text = call_api(f"/api/projects/{pid}/diagnose", method="POST", body=payload)
            else:
                raise ValueError(f"unknown tool {name}")
            return {"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": text}]}}
        except Exception as e:
            return {
                "jsonrpc": "2.0",
                "id": mid,
                "result": {
                    "isError": True,
                    "content": [{"type": "text", "text": f"OpsPilot 调用失败: {e}"}],
                },
            }
    if mid is not None:
        return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": "method not found"}}
    return None


def serve_stdio():
    for line in sys.stdin:
        line = line.lstrip("\ufeff").strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError as e:
            resp = {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": f"parse error: {e}"}}
        else:
            resp = handle(msg)
        if resp is not None:
            sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
            sys.stdout.flush()


class McpHttpHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path == "/health":
            self._send_json(200, {"status": "UP", "version": SERVER_VERSION, "allowTrigger": ALLOW_TRIGGER})
            return
        self._send_json(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/mcp":
            self._send_json(404, {"error": "use POST /mcp"})
            return
        if HTTP_TOKEN:
            got = self.headers.get("Authorization", "")
            expected = f"Bearer {HTTP_TOKEN}"
            if not hmac.compare_digest(got.encode("utf-8"), expected.encode("utf-8")):
                self._send_json(401, {"jsonrpc": "2.0", "id": None, "error": {"code": -32001, "message": "unauthorized"}})
                return
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length).decode("utf-8", errors="replace").lstrip("\ufeff").strip()
        try:
            msg = json.loads(raw)
        except json.JSONDecodeError as e:
            self._send_json(400, {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": f"parse error: {e}"}})
            return
        resp = handle(msg)
        if resp is None:
            self.send_response(202)
            self.end_headers()
            return
        self._send_json(200, resp)

    def _send_json(self, code, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def main():
    parser = argparse.ArgumentParser(description="OpsPilot MCP Server")
    parser.add_argument("--http", action="store_true", help="启动 Streamable HTTP 模式 (POST /mcp)")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    if args.http:
        print(f"OpsPilot MCP v{SERVER_VERSION} listening on http://{args.host}:{args.port}/mcp (allowTrigger={ALLOW_TRIGGER})", flush=True)
        HTTPServer((args.host, args.port), McpHttpHandler).serve_forever()
    else:
        serve_stdio()


if __name__ == "__main__":
    main()
