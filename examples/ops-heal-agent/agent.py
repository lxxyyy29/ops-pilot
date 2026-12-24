#!/usr/bin/env python3
"""
OpsPilot 轻量级远端自愈 Agent（零外部依赖，仅 Python 3 标准库）。

安全边界：
- 强制监听来源 IP 白名单（配合宿主 iptables OPS_HEAL_443 链双层防护）
- 强制校验 X-Heal-Token（EnvironmentFile 注入，hmac.compare_digest 常量时间比对）
- 严格动作白名单（默认仅 restart）与严格容器名白名单 + 正则校验
- 拒绝任何 cmd/command/shell/exec/args/script/env 等任意命令字段
- subprocess.run 参数数组执行，shell=False
- 每次 /heal 请求（含鉴权失败、越权拦截、执行成败）均写入 JSONL 审计日志，永不记录令牌
"""
import hmac
import json
import os
import re
import signal
import subprocess
import sys
import time
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

BASE_DIR = Path(__file__).resolve().parent
CONFIG_PATH = Path(os.environ.get("OPS_HEAL_CONFIG", str(BASE_DIR / "config.json")))
CONTAINER_NAME_RE = re.compile(r"^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}$")
ALLOWED_KEYS = {"action", "container", "reason", "ticketNo", "projectKey"}
FORBIDDEN_KEYS = {"cmd", "command", "shell", "exec", "args", "script", "env", "entrypoint"}
MAX_BODY_BYTES = 4096


def load_config():
    with CONFIG_PATH.open("r", encoding="utf-8") as f:
        cfg = json.load(f)
    token = os.environ.get("HEAL_TOKEN", "").strip()
    if len(token) < 32:
        print("FATAL: HEAL_TOKEN env missing or shorter than 32 chars", file=sys.stderr)
        sys.exit(2)
    audit_path = Path(cfg.get("audit_log", "/var/log/ops-heal-agent/audit.jsonl"))
    audit_path.parent.mkdir(parents=True, exist_ok=True)
    os.chmod(audit_path.parent, 0o700)
    return {
        "listen_host": cfg.get("listen_host", "0.0.0.0"),
        "listen_port": int(cfg.get("listen_port", 443)),
        "allowed_actions": {a.strip().lower() for a in cfg.get("allowed_actions", ["restart"]) if a.strip()},
        "allowed_containers": {c.strip() for c in cfg.get("allowed_containers", []) if c.strip()},
        "allowed_source_ips": {ip.strip() for ip in cfg.get("allowed_source_ips", ["127.0.0.1"]) if ip.strip()},
        "docker_bin": cfg.get("docker_bin", "/usr/bin/docker"),
        "audit_path": audit_path,
        "token": token,
    }


def safe_text(val, max_len=128):
    if val is None:
        return ""
    text = str(val).replace("\r", " ").replace("\n", " ").replace("\t", " ").strip()
    return text[:max_len]


def append_audit(audit_path: Path, record: dict):
    record["ts"] = datetime.now(timezone.utc).isoformat()
    line = json.dumps(record, ensure_ascii=False) + "\n"
    flags = os.O_WRONLY | os.O_CREAT | os.O_APPEND
    fd = os.open(str(audit_path), flags, 0o600)
    try:
        os.write(fd, line.encode("utf-8"))
    finally:
        os.close(fd)


def read_audit_tail(audit_path: Path, limit: int = 20):
    if not audit_path.exists():
        return []
    with audit_path.open("r", encoding="utf-8") as f:
        lines = f.readlines()
    items = []
    for raw in lines[-limit:]:
        raw = raw.strip()
        if not raw:
            continue
        try:
            items.append(json.loads(raw))
        except Exception:
            continue
    return items


def make_handler(cfg):
    class HealHandler(BaseHTTPRequestHandler):
        server_version = "ops-heal-agent/1.0"
        sys_version = ""

        def log_message(self, format, *args):
            # 抑制默认 access log，统一写入受限 JSONL 审计日志，避免泄密或刷屏
            return

        def _send_json(self, code: int, payload: dict):
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def _check_source_ip(self):
            client_ip = self.client_address[0]
            if client_ip.startswith("::ffff:"):
                client_ip = client_ip[7:]
            return client_ip, (client_ip in cfg["allowed_source_ips"])

        def _check_token(self):
            provided = (self.headers.get("X-Heal-Token") or "").strip()
            if not provided:
                return False
            return hmac.compare_digest(provided, cfg["token"])

        def _base_audit(self, client_ip: str, action: str = "", container: str = ""):
            return {
                "clientIp": client_ip,
                "method": self.command,
                "path": self.path.split("?", 1)[0],
                "projectHeader": safe_text(self.headers.get("X-OpsPilot-Project"), 64),
                "webhookId": safe_text(self.headers.get("X-OpsPilot-Webhook-Id"), 64),
                "action": safe_text(action, 32),
                "container": safe_text(container, 64),
            }

        def do_GET(self):
            path = self.path.split("?", 1)[0]
            client_ip, ip_ok = self._check_source_ip()
            if not ip_ok:
                append_audit(cfg["audit_path"], {**self._base_audit(client_ip), "outcome": "SOURCE_IP_BLOCKED", "httpStatus": 403})
                self._send_json(403, {"ok": False, "error": "source ip not allowed"})
                return

            if path == "/health":
                self._send_json(200, {"status": "ok", "service": "ops-heal-agent"})
                return

            if path == "/audit":
                if not self._check_token():
                    append_audit(cfg["audit_path"], {**self._base_audit(client_ip), "outcome": "AUTH_FAILED", "httpStatus": 401})
                    self._send_json(401, {"ok": False, "error": "unauthorized"})
                    return
                limit = 20
                if "?" in self.path:
                    qs = self.path.split("?", 1)[1]
                    for part in qs.split("&"):
                        if part.startswith("limit="):
                            try:
                                limit = max(1, min(100, int(part.split("=", 1)[1])))
                            except ValueError:
                                limit = 20
                records = read_audit_tail(cfg["audit_path"], limit)
                self._send_json(200, {"ok": True, "count": len(records), "records": records})
                return

            self._send_json(404, {"ok": False, "error": "not found"})

        def do_POST(self):
            start_ms = time.monotonic() * 1000.0
            path = self.path.split("?", 1)[0]
            client_ip, ip_ok = self._check_source_ip()
            if not ip_ok:
                append_audit(cfg["audit_path"], {**self._base_audit(client_ip), "outcome": "SOURCE_IP_BLOCKED", "httpStatus": 403})
                self._send_json(403, {"ok": False, "error": "source ip not allowed"})
                return

            if path != "/heal":
                self._send_json(404, {"ok": False, "error": "not found"})
                return

            if not self._check_token():
                append_audit(cfg["audit_path"], {**self._base_audit(client_ip), "outcome": "AUTH_FAILED", "httpStatus": 401})
                self._send_json(401, {"ok": False, "error": "unauthorized"})
                return

            try:
                content_len = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                content_len = -1
            if content_len <= 0 or content_len > MAX_BODY_BYTES:
                append_audit(cfg["audit_path"], {**self._base_audit(client_ip), "outcome": "INVALID_PAYLOAD", "httpStatus": 400, "detail": "invalid content-length"})
                self._send_json(400, {"ok": False, "error": "invalid body size"})
                return

            raw = self.rfile.read(content_len)
            try:
                data = json.loads(raw.decode("utf-8"))
            except Exception:
                append_audit(cfg["audit_path"], {**self._base_audit(client_ip), "outcome": "INVALID_PAYLOAD", "httpStatus": 400, "detail": "invalid json"})
                self._send_json(400, {"ok": False, "error": "invalid json body"})
                return

            if not isinstance(data, dict):
                append_audit(cfg["audit_path"], {**self._base_audit(client_ip), "outcome": "INVALID_PAYLOAD", "httpStatus": 400, "detail": "json must be object"})
                self._send_json(400, {"ok": False, "error": "json body must be an object"})
                return

            keys_lower = {str(k).lower() for k in data.keys()}
            forbidden = sorted(keys_lower & FORBIDDEN_KEYS)
            extra = sorted({str(k) for k in data.keys()} - ALLOWED_KEYS)
            if forbidden or extra:
                append_audit(cfg["audit_path"], {
                    **self._base_audit(client_ip, data.get("action"), data.get("container")),
                    "outcome": "FORBIDDEN_FIELDS",
                    "httpStatus": 400,
                    "detail": f"forbidden={forbidden} extra={extra}",
                })
                self._send_json(400, {"ok": False, "error": "unsupported or forbidden request fields"})
                return

            action = str(data.get("action", "")).strip().lower()
            container = str(data.get("container", "")).strip()
            reason = safe_text(data.get("reason"), 128)
            ticket_no = safe_text(data.get("ticketNo"), 64)

            if action not in cfg["allowed_actions"]:
                append_audit(cfg["audit_path"], {
                    **self._base_audit(client_ip, action, container),
                    "outcome": "ACTION_BLOCKED",
                    "httpStatus": 403,
                    "reason": reason,
                    "ticketNo": ticket_no,
                })
                self._send_json(403, {"ok": False, "error": f"action not allowed: {action}"})
                return

            if not CONTAINER_NAME_RE.match(container) or container not in cfg["allowed_containers"]:
                append_audit(cfg["audit_path"], {
                    **self._base_audit(client_ip, action, container),
                    "outcome": "CONTAINER_BLOCKED",
                    "httpStatus": 403,
                    "reason": reason,
                    "ticketNo": ticket_no,
                })
                self._send_json(403, {"ok": False, "error": f"container not in allowlist: {container}"})
                return

            cmd = [cfg["docker_bin"], action, container]
            try:
                proc = subprocess.run(cmd, shell=False, capture_output=True, text=True, timeout=20)
                status_text = ""
                if proc.returncode == 0:
                    insp = subprocess.run(
                        [cfg["docker_bin"], "inspect", "--format", "{{.State.Status}}", container],
                        shell=False,
                        capture_output=True,
                        text=True,
                        timeout=5,
                    )
                    status_text = insp.stdout.strip() if insp.returncode == 0 else "unknown"
                duration_ms = int(round(time.monotonic() * 1000.0 - start_ms))
                if proc.returncode == 0:
                    detail = safe_text(proc.stdout or status_text, 200)
                    append_audit(cfg["audit_path"], {
                        **self._base_audit(client_ip, action, container),
                        "outcome": "OK",
                        "httpStatus": 200,
                        "dockerRc": 0,
                        "containerStatus": status_text,
                        "durationMs": duration_ms,
                        "reason": reason,
                        "ticketNo": ticket_no,
                    })
                    self._send_json(200, {
                        "ok": True,
                        "action": action,
                        "container": container,
                        "status": status_text,
                        "durationMs": duration_ms,
                        "detail": detail,
                    })
                    return

                err_detail = safe_text(proc.stderr or proc.stdout, 240)
                append_audit(cfg["audit_path"], {
                    **self._base_audit(client_ip, action, container),
                    "outcome": "DOCKER_FAILED",
                    "httpStatus": 500,
                    "dockerRc": proc.returncode,
                    "durationMs": duration_ms,
                    "detail": err_detail,
                    "reason": reason,
                    "ticketNo": ticket_no,
                })
                self._send_json(500, {"ok": False, "error": err_detail, "dockerRc": proc.returncode})
            except subprocess.TimeoutExpired:
                duration_ms = int(round(time.monotonic() * 1000.0 - start_ms))
                append_audit(cfg["audit_path"], {
                    **self._base_audit(client_ip, action, container),
                    "outcome": "DOCKER_TIMEOUT",
                    "httpStatus": 504,
                    "durationMs": duration_ms,
                    "reason": reason,
                    "ticketNo": ticket_no,
                })
                self._send_json(504, {"ok": False, "error": "docker command timed out"})

    return HealHandler


def main():
    cfg = load_config()
    server = ThreadingHTTPServer((cfg["listen_host"], cfg["listen_port"]), make_handler(cfg))

    def _stop(signum, frame):
        raise SystemExit(0)

    signal.signal(signal.SIGTERM, _stop)
    signal.signal(signal.SIGINT, _stop)
    print(
        f"ops-heal-agent listening on {cfg['listen_host']}:{cfg['listen_port']} "
        f"actions={sorted(cfg['allowed_actions'])} containers={len(cfg['allowed_containers'])} "
        f"allowed_ips={len(cfg['allowed_source_ips'])}",
        flush=True,
    )
    try:
        server.serve_forever()
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
