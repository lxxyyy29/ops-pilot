#!/usr/bin/env python3
"""OpsPilot MCP 适配层（只读）：给外部 AI agent 供故障证据。
纯标准库，stdio JSON-RPC。环境变量 OPSPILOT_BASE（默认 http://127.0.0.1:8080）、
OPSPILOT_TOKEN（VIEWER 角色 JWT，只读）。不提供任何写/审批工具，防 agent 乱改。
"""
import json, os, sys, urllib.request, urllib.parse

BASE = os.environ.get("OPSPILOT_BASE", "http://127.0.0.1:8080").rstrip("/")
TOKEN = os.environ.get("OPSPILOT_TOKEN", "")

TOOLS = [
    {"name": "get_evidence", "description": "按工单号获取结构化故障证据包（结论卡+事件链+证据快照+已关联接入信号 signals），只读",
     "inputSchema": {"type": "object", "properties": {"ticket_no": {"type": "string"}}, "required": ["ticket_no"]}},
    {"name": "list_tickets", "description": "列出最近排障工单，可按状态过滤，只读",
     "inputSchema": {"type": "object", "properties": {"status": {"type": "string"}, "limit": {"type": "integer"}}}},
]

def call_api(path):
    req = urllib.request.Request(BASE + path, headers={"Authorization": f"Bearer {TOKEN}"})
    with urllib.request.urlopen(req, timeout=15) as r:
        return r.read().decode("utf-8")

def handle(msg):
    method, mid = msg.get("method"), msg.get("id")
    if method == "initialize":
        return {"jsonrpc": "2.0", "id": mid, "result": {"protocolVersion": "2024-11-05",
                "capabilities": {"tools": {}}, "serverInfo": {"name": "opspilot-evidence", "version": "0.1.0"}}}
    if method == "tools/list":
        return {"jsonrpc": "2.0", "id": mid, "result": {"tools": TOOLS}}
    if method == "tools/call":
        p = msg.get("params", {}); name, args = p.get("name"), p.get("arguments", {})
        try:
            if name == "get_evidence":
                text = call_api("/api/evidence/tickets/" + urllib.parse.quote(args["ticket_no"]))
            elif name == "list_tickets":
                q = urllib.parse.urlencode({k: v for k, v in args.items() if v is not None})
                text = call_api("/api/tickets" + ("?" + q if q else ""))
            else:
                raise ValueError(f"unknown tool {name}")
            return {"jsonrpc": "2.0", "id": mid, "result": {"content": [{"type": "text", "text": text}]}}
        except Exception as e:
            return {"jsonrpc": "2.0", "id": mid, "result": {"isError": True,
                    "content": [{"type": "text", "text": f"OpsPilot 调用失败: {e}"}]}}
    if mid is not None:
        return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": "method not found"}}
    return None

def main():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        resp = handle(json.loads(line))
        if resp is not None:
            sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n"); sys.stdout.flush()

if __name__ == "__main__":
    main()
