#!/usr/bin/env python3
"""免 Docker 单机版无中间件端到端冒烟脚本（供 CI standalone-smoke job 与本地验收共用）。"""

import argparse
import hashlib
import hmac
import json
import os
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request


def req_json(base: str, method: str, path: str, body=None, headers=None, timeout=20):
    hdrs = {"Accept": "application/json"}
    data = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        hdrs["Content-Type"] = "application/json"
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(base + path, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(raw) if raw else {}
        except Exception:
            parsed = {"raw": raw[:300]}
        return e.code, parsed


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--java", required=True)
    ap.add_argument("--jar", required=True)
    ap.add_argument("--port", type=int, default=18099)
    ap.add_argument("--strip-path", action="store_true")
    args = ap.parse_args()

    jar_path = os.path.abspath(args.jar)
    java_cmd = os.path.abspath(args.java) if (os.path.sep in args.java or "/" in args.java) else args.java
    if not os.path.isfile(jar_path):
        raise FileNotFoundError(f"Standalone jar not found: {jar_path}")

    tmp_dir = tempfile.mkdtemp(prefix="opspilot-standalone-smoke-")
    log_path = os.path.join(tmp_dir, "backend.log")
    base = f"http://127.0.0.1:{args.port}"
    env = dict(os.environ)
    if args.strip_path and os.name == "nt":
        env["PATH"] = r"C:\Windows\System32;C:\Windows"
    env["OPSPILOT_SERVER_PORT"] = str(args.port)
    env["OPSPILOT_DATA_DIR"] = tmp_dir
    env["OPSPILOT_JWT_SECRET"] = secrets.token_hex(32)
    admin_pass = secrets.token_hex(32)
    env["OPSPILOT_ADMIN_USERNAME"] = "admin"
    env["OPSPILOT_ADMIN_PASSWORD"] = admin_pass
    env["OPSPILOT_SRE_PASSWORD"] = ""
    env["OPSPILOT_VIEWER_PASSWORD"] = ""
    env["OPSPILOT_LLM_API_KEY"] = ""
    env["OPSPILOT_WEBHOOK_SIGNATURE_ENABLED"] = "false"

    t0 = time.time()
    proc = None
    try:
        with open(log_path, "w", encoding="utf-8") as lf:
            proc = subprocess.Popen(
                [
                    java_cmd, "-Xms64m", "-Xmx384m", "-XX:+UseSerialGC",
                    "-Duser.timezone=Asia/Shanghai",
                    "-jar", jar_path, "--spring.profiles.active=standalone",
                ],
                cwd=tmp_dir, env=env, stdout=lf, stderr=subprocess.STDOUT,
            )
            up = False
            for _ in range(120):
                if proc.poll() is not None:
                    tail = ""
                    if os.path.exists(log_path):
                        with open(log_path, "r", encoding="utf-8", errors="replace") as rf:
                            tail = "\n".join(rf.read().splitlines()[-40:])
                    raise RuntimeError(f"JVM exited early with rc={proc.returncode}\n{tail}")
                try:
                    st, payload = req_json(base, "GET", "/actuator/health", timeout=1)
                    if st == 200 and payload.get("status") == "UP":
                        up = True
                        break
                except Exception:
                    pass
                time.sleep(0.5)
            if not up:
                tail = ""
                if os.path.exists(log_path):
                    with open(log_path, "r", encoding="utf-8", errors="replace") as rf:
                        tail = "\n".join(rf.read().splitlines()[-40:])
                raise RuntimeError(f"Timed out waiting for /actuator/health UP\n{tail}")
            boot_s = round(time.time() - t0, 2)

            # 1. 未认证拦截 + 公开弱口令全部失效 + 随机凭证登录 ADMIN
            st_unauth, _ = req_json(base, "GET", "/api/tickets?scope=projects")
            assert st_unauth == 401, f"expected 401 without token, got {st_unauth}"
            for weak_u, weak_p in (("admin", "admin123"), ("oncall-sre", "sre123"), ("viewer", "viewer123")):
                st_w, w_resp = req_json(base, "POST", "/api/auth/login", {"username": weak_u, "password": weak_p})
                assert w_resp.get("code") != 0 and not (w_resp.get("data") or {}).get("token"), (
                    f"weak default login unexpectedly succeeded for {weak_u}: {st_w}"
                )
            st, login = req_json(base, "POST", "/api/auth/login", {"username": "admin", "password": admin_pass})
            assert st == 200 and login.get("code") == 0, f"login failed: {st} code={login.get('code')}"
            auth = {"Authorization": "Bearer " + login["data"]["token"]}

            # 2. 单机信息端点（确认不回显密钥，且自动备份已生成至少 1 份）
            info = None
            backup_zips = []
            backups_dir = os.path.join(tmp_dir, "backups")
            for _ in range(10):
                st, info = req_json(base, "GET", "/api/standalone/info", headers=auth)
                assert st == 200 and info["data"]["standalone"] is True and info["data"]["llmConfigured"] is False, info
                if os.path.isdir(backups_dir):
                    backup_zips = [f for f in os.listdir(backups_dir) if f.startswith("opspilot-backup-") and f.endswith(".zip")]
                if info["data"].get("backupCount", 0) >= 1 and backup_zips:
                    break
                time.sleep(0.5)
            assert info and info["data"].get("patrolEnabled") is True, f"expected patrolEnabled=True, got {info}"
            assert info and info["data"].get("backupCount", 0) >= 1, f"expected backupCount>=1, got {info}"
            assert info["data"].get("lastBackupAt"), f"expected lastBackupAt, got {info}"
            assert info["data"].get("lastBackupError") is None, f"unexpected lastBackupError: {info}"
            assert backup_zips, f"expected backup zip in {backups_dir}, found {backup_zips}"

            # 2b. 空库不得预置作者开发项目 ragent-local
            st, initial_projects = req_json(base, "GET", "/api/projects", headers=auth)
            assert st == 200 and initial_projects.get("code") == 0, initial_projects
            assert initial_projects["data"] == [], f"expected empty initial projects in standalone, got {initial_projects['data']}"

            # 3. 建项目
            st, prj = req_json(base, "POST", "/api/projects", {
                "projectKey": "smoke-svc",
                "displayName": "冒烟测试服务",
                "projectType": "PYTHON",
                "sourceMode": "NONE",
                "patrolEnabled": False,
                "topology": [{"id": "smoke-node", "name": "SmokeAPI", "kind": "HTTP", "endpoint": "http://127.0.0.1:19999/health"}],
                "logSources": [],
            }, headers=auth)
            assert st == 200 and prj.get("code") == 0, f"create project failed: {st} {prj}"
            project_id = prj["data"]["id"]

            # 4. 告警建单 + 重复收敛 + jsonlog 关联
            alert_body = {
                "serviceName": "smoke-svc",
                "projectKey": "smoke-svc",
                "alertFingerprint": "smoke-fp-001",
                "faultDomain": "APP",
                "severity": "P0",
                "alertPayload": {"msg": "smoke connection refused"},
            }
            st, a1 = req_json(base, "POST", "/api/alerts/ingest", alert_body, headers=auth)
            assert st == 200 and a1.get("code") == 0, f"alert1 failed: {st} {a1}"
            ticket_no = a1["data"]["ticketNo"]
            st, a2 = req_json(base, "POST", "/api/alerts/ingest", alert_body, headers=auth)
            assert st == 200 and a2["data"].get("deduplicated") is True and a2["data"].get("alertCount") == 2, a2

            st, sig = req_json(base, "POST", "/api/ingest/jsonlog", {
                "level": "error", "service": "smoke-svc", "msg": "smoke timeout"
            }, headers=auth)
            assert st == 200 and sig.get("code") == 0, f"jsonlog failed: {st} {sig}"

            # 5. 列表 / 详情 / grouping / similar / kb
            for path in (
                "/api/tickets?scope=projects",
                f"/api/tickets/{ticket_no}",
                f"/api/tickets/{ticket_no}/grouping",
                f"/api/tickets/{ticket_no}/similar?limit=5",
                "/api/kb/docs",
            ):
                st, body = req_json(base, "GET", path, headers=auth)
                assert st == 200 and body.get("code") == 0, f"{path} failed: {st} {body}"

            # 6. 无 LLM Key 诊断自动降级（规则兜底）
            st, diag = req_json(base, "POST", f"/api/projects/{project_id}/diagnose?sync=true", headers=auth, timeout=30)
            assert st == 200 and diag.get("code") == 0, f"diagnose failed: {st} {diag}"
            d_data = diag["data"]
            d_ticket_no = d_data.get("ticketNo") or (d_data.get("ticket") or {}).get("ticketNo")
            assert d_ticket_no, f"missing ticketNo in diagnose response: {d_data}"
            d_ticket = None
            for _ in range(40):
                st, dt = req_json(base, "GET", f"/api/tickets/{d_ticket_no}", headers=auth)
                assert st == 200 and dt.get("code") == 0, dt
                d_ticket = dt["data"]
                if d_ticket["status"] not in ("PENDING", "INVESTIGATING"):
                    break
                time.sleep(0.5)
            assert d_ticket and d_ticket["status"] == "DEGRADED_DONE" and d_ticket["diagnosisMode"] == "RULE_DEGRADED", d_ticket

            # 7. API Key 每日配额 429 回归核对 + 删除临时 Key
            st, ck = req_json(base, "POST", "/api/admin/api-keys", {
                "keyName": "smoke-quota-key", "role": "VIEWER", "dailyQuota": 2
            }, headers=auth)
            assert st == 200 and ck.get("code") == 0, ck
            key_id = ck["data"]["id"]
            k_hdr = {"X-OpsPilot-Api-Key": ck["data"]["plainKey"]}
            codes = [req_json(base, "GET", "/api/tickets?scope=projects", headers=k_hdr)[0] for _ in range(4)]
            assert codes == [200, 200, 429, 429], f"unexpected quota codes: {codes}"
            st, kl = req_json(base, "GET", "/api/admin/api-keys", headers=auth)
            row = next(r for r in kl["data"] if r["id"] == key_id)
            assert row["todayCalls"] == 2 and row["totalCalls"] == 4 and row["errorCalls"] == 2, row
            req_json(base, "DELETE", f"/api/admin/api-keys/{key_id}", headers=auth)

            # 8. 稳态内存与库文件体积（Windows 测 WorkingSet / Private）
            mem_info = "N/A"
            if os.name == "nt":
                mem_info = subprocess.check_output(
                    ["powershell", "-NoProfile", "-Command",
                     f"$p=Get-Process -Id {proc.pid}; Write-Output \"WS=$([math]::Round($p.WorkingSet64/1MB,1))MB,PRIV=$([math]::Round($p.PrivateMemorySize64/1MB,1))MB\""]
                ).decode().strip()

            db_path = os.path.join(tmp_dir, "opspilot.mv.db")
            db_kb = round(os.path.getsize(db_path) / 1024, 1) if os.path.exists(db_path) else 0
            print(json.dumps({
                "ok": True,
                "bootSeconds": boot_s,
                "memory": mem_info,
                "h2SizeKb": db_kb,
                "ticketNo": ticket_no,
                "diagTicketNo": d_ticket["ticketNo"],
                "diagStatus": d_ticket["status"],
                "diagMode": d_ticket["diagnosisMode"],
                "quotaCodes": codes,
                "backupCount": info["data"]["backupCount"],
                "lastBackupAt": info["data"]["lastBackupAt"],
                "backupZips": backup_zips,
            }, ensure_ascii=False))
    finally:
        if proc is not None and proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)
        if os.path.exists(log_path):
            with open(log_path, "r", encoding="utf-8", errors="replace") as lf:
                errs = [l for l in lf.read().splitlines() if "NoClassDefFoundError" in l or "ClassNotFoundException" in l]
            if errs:
                print("CLASS_ERRORS:", errs[:10], file=sys.stderr)
                sys.exit(1)
        shutil.rmtree(tmp_dir, ignore_errors=True)


if __name__ == "__main__":
    main()
