#!/usr/bin/env python3
"""cloud-py-api 云端实测信号转发（第 1 种项目：Python 标准库 HTTP API）。

把云端服务的 /health 与 /metrics 周期性转发到本地 OpsPilot 通用接入：
  POST {OPSPILOT_BASE}/api/ingest/health      （status=ok -> INFO，故障 503 -> ERROR）
  POST {OPSPILOT_BASE}/api/ingest/prometheus  （原文透传，up/fault_enabled 等指标）
故障注入（/fault/on）后 health 变 ERROR，可验证信号落库 -> 唯一活跃工单自动关联 -> 证据链。

用法（纯标准库，零依赖）：
  # 先干跑看将要上报的内容，不连 OpsPilot：
  TARGET_BASE=http://<云服务器IP>:8080 python3 forward.py --once --dry-run
  # 真转发（API Key 需 ONCALL_SRE 角色，在接入中心签发）：
  TARGET_BASE=http://<云服务器IP>:8080 OPSPILOT_BASE=http://127.0.0.1:18088 \
  OPSPILOT_API_KEY=opk_xxx python3 forward.py --interval 30
"""
import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request


def fetch(url: str, timeout: float = 8.0) -> tuple[int, str]:
    req = urllib.request.Request(url, headers={"Accept": "application/json, text/plain"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:  # 故障注入时 /health 返回 503，body 仍是信号
        return e.code, e.read().decode("utf-8", "replace")


def health_payload(target: str) -> tuple[int, dict]:
    code, body = fetch(f"{target}/health")
    try:
        data = json.loads(body)
    except json.JSONDecodeError:
        data = {"status": "DOWN" if code >= 500 else "UNKNOWN", "raw": body[:200]}
    data.setdefault("service", "cloud-py-api")
    if code >= 500 and str(data.get("status", "")).lower() in ("ok", "up", "healthy"):
        data["status"] = "DOWN"  # HTTP 5xx 与 body 矛盾时以 HTTP 为准，防漏报
    data["httpStatus"] = code
    return code, data


def post(base: str, source: str, body: str, api_key: str, content_type: str) -> tuple[int, str]:
    req = urllib.request.Request(
        f"{base}/api/ingest/{source}",
        data=body.encode("utf-8"),
        method="POST",
        headers={"Content-Type": content_type, "X-OpsPilot-Api-Key": api_key},
    )
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            return resp.status, resp.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace")


def run_once(target: str, base: str, api_key: str, dry_run: bool) -> bool:
    code, health = health_payload(target)
    _, metrics = fetch(f"{target}/metrics")
    print(f"[cloud-py-api] /health HTTP {code} status={health.get('status')} fault={health.get('fault')}")
    if dry_run:
        print("  dry-run health  ->", json.dumps(health, ensure_ascii=False))
        print("  dry-run metrics ->", metrics.strip().splitlines()[-1] if metrics.strip() else "(empty)")
        return True
    ok = True
    for source, body, ctype in (
        ("health?service=cloud-py-api", json.dumps(health), "application/json"),
        ("prometheus?service=cloud-py-api", metrics, "text/plain"),
    ):
        status, resp = post(base, source, body, api_key, ctype)
        print(f"  ingest/{source} HTTP {status} {resp[:200]}")
        ok = ok and status < 300
    return ok


def main() -> int:
    ap = argparse.ArgumentParser(description="cloud-py-api -> OpsPilot 信号转发")
    ap.add_argument("--once", action="store_true", help="只转发一次（默认）")
    ap.add_argument("--interval", type=int, default=0, help="周期转发间隔秒数，>0 时常驻")
    ap.add_argument("--dry-run", action="store_true", help="只打印将上报内容，不连 OpsPilot")
    args = ap.parse_args()

    target = os.environ.get("TARGET_BASE", "").rstrip("/")
    base = os.environ.get("OPSPILOT_BASE", "http://127.0.0.1:18088").rstrip("/")
    api_key = os.environ.get("OPSPILOT_API_KEY", "")
    if not target:
        print("缺少 TARGET_BASE（云端 cloud-py-api 地址，如 http://<IP>:8080）", file=sys.stderr)
        return 2
    if not args.dry_run and not api_key:
        print("缺少 OPSPILOT_API_KEY（ONCALL_SRE 角色，接入中心签发）；或加 --dry-run", file=sys.stderr)
        return 2

    while True:
        try:
            ok = run_once(target, base, api_key, args.dry_run)
        except Exception as e:  # 目标不可达也要留痕，不静默退出
            print(f"[cloud-py-api] 转发失败：{e}", file=sys.stderr)
            ok = False
        if args.interval <= 0:
            return 0 if ok else 1
        time.sleep(args.interval)


if __name__ == "__main__":
    raise SystemExit(main())
