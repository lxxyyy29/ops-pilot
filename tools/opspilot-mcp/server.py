#!/usr/bin/env python3
"""OpsPilot MCP 适配层（严格只读）：给外部 AI agent 供可信故障证据。

纯标准库，stdio JSON-RPC 2.0。
环境变量：
  - OPSPILOT_BASE    后端地址（默认 http://127.0.0.1:8080）
  - OPSPILOT_API_KEY 推荐：VIEWER 角色 API Key（X-OpsPilot-Api-Key，可随时撤销并留审计）
  - OPSPILOT_TOKEN   兼容：VIEWER 角色 JWT（Authorization: Bearer）

安全边界：仅暴露只读工具（get_evidence / list_tickets / get_signals），
严禁提供任何写配置、建单、回填或 HITL 审批工具，防止 AI agent 误操作。
"""
import json
import os
import sys
import urllib.parse
import urllib.request

BASE = os.environ.get("OPSPILOT_BASE", "http://127.0.0.1:8080").rstrip("/")
API_KEY = os.environ.get("OPSPILOT_API_KEY", "").strip()
TOKEN = os.environ.get("OPSPILOT_TOKEN", "").strip()

TOOLS = [
    {
        "name": "get_evidence",
        "description": "按工单号获取结构化故障证据包（结论卡+事件链+证据快照+已关联接入信号 signals），只读、不暴露告警原文与指纹",
        "inputSchema": {
            "type": "object",
            "properties": {
                "ticket_no": {"type": "string", "description": "工单编号，如 OPS-20261216-73FA7F"}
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
        "description": "查询最近接入的通用信号（jsonlog/otlp/prometheus/health/docker），可按服务名或未关联状态过滤，只读",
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


def auth_headers():
    headers = {"Accept": "application/json"}
    if API_KEY:
        headers["X-OpsPilot-Api-Key"] = API_KEY
    elif TOKEN:
        headers["Authorization"] = f"Bearer {TOKEN}"
    else:
        raise ValueError("未配置 OPSPILOT_API_KEY 或 OPSPILOT_TOKEN（建议签发只读 VIEWER API Key）")
    return headers


def call_api(path):
    req = urllib.request.Request(BASE + path, headers=auth_headers())
    with urllib.request.urlopen(req, timeout=15) as r:
        return r.read().decode("utf-8")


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
                "serverInfo": {"name": "opspilot-evidence", "version": "1.1.0"},
            },
        }
    if method == "notifications/initialized":
        return None
    if method == "ping":
        return {"jsonrpc": "2.0", "id": mid, "result": {}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}}
    if method == "tools/call":
        p = msg.get("params") or {}
        name, args = p.get("name"), p.get("arguments") or {}
        try:
            if name == "get_evidence":
                ticket_no = str(args.get("ticket_no") or "").strip()
                if not ticket_no:
                    raise ValueError("ticket_no 不能为空")
                text = call_api("/api/evidence/tickets/" + urllib.parse.quote(ticket_no, safe=""))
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


def main():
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


if __name__ == "__main__":
    main()
