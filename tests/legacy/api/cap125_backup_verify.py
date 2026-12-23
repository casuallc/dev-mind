#!/usr/bin/env python3
"""CAP-125 数据备份 E2E（需 PostgreSQL 数据源的隔离实例，禁对共享/生产实例跑）。

用法：python tests/legacy/api/cap125_backup_verify.py [base] [user] [pwd]
  base 默认 http://localhost:8090/api（E2E_BASE 环境变量同效，argv 优先）

场景（顺序执行，任一失败退出 1）：
  1. status/config 默认口径：postgresql=true、enabled=true、runHour=3
  2. 配置校验：retentionDays=0 → 400；合法保存 + 回读一致
  3. 坏 pg_dump 路径：手动备份 → FAILED + errorMessage + backup.failed 站内通知
  4. 正常手动备份：RUNNING → SUCCESS，sizeBytes>0、sha256 64 位、verifyStatus=OK、文件名 devmind-*.dump
  5. 重跑校验：POST /{id}/verify → verifyStatus=OK
  6. 分页列表倒序、状态聚合 lastSuccessAt/overdue=false
"""
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

BASE = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("E2E_BASE", "http://localhost:8090/api")
USER = sys.argv[2] if len(sys.argv) > 2 else "admin"
PWD = sys.argv[3] if len(sys.argv) > 3 else "admin123"

FAILURES = []


def check(name, cond, detail=""):
    tag = "PASS" if cond else "FAIL"
    print(f"[{tag}] {name}" + (f" | {detail}" if detail and not cond else ""))
    if not cond:
        FAILURES.append(name)


def req(method, path, body=None, token=None):
    r = urllib.request.Request(BASE + path, method=method)
    r.add_header("Content-Type", "application/json")
    if token:
        r.add_header("Authorization", "Bearer " + token)
    data = json.dumps(body).encode() if body is not None else None
    try:
        resp = urllib.request.urlopen(r, data, timeout=15)
        raw = resp.read().decode()
        return resp.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()[:400]


def wait_record(tok, record_id, want, timeout=120):
    """轮询分页列表找记录，直到 status/verifyStatus 到位或超时。"""
    deadline = time.time() + timeout
    while time.time() < deadline:
        s, page = req("GET", "/backups?page=0&size=20", token=tok)
        if s == 200:
            for item in page["items"]:
                if item["id"] == record_id and item["status"] in want:
                    return item
        time.sleep(2)
    return None


def main():
    s, login = req("POST", "/auth/login", {"username": USER, "password": PWD})
    if s != 200:
        print(f"[FAIL] 登录失败 {s}: {login}")
        return 1
    tok = login["accessToken"]

    # 1. 默认口径
    s, st = req("GET", "/backups/status", token=tok)
    check("status.postgresql=true（须 PG 隔离实例）", s == 200 and st["postgresql"] is True, f"{s} {st}")
    s, cfg = req("GET", "/backups/config", token=tok)
    check("config 默认值（enabled/runHour=3/retentionDays=14）",
          s == 200 and cfg["enabled"] is True and cfg["runHour"] == 3 and cfg["retentionDays"] == 14,
          f"{s} {cfg}")

    # 2. 配置校验与回读
    s, bad = req("PUT", "/backups/config",
                 {"enabled": True, "runHour": 3, "retentionDays": 0, "archiveMonths": 6, "verifyRestore": False}, tok)
    check("retentionDays=0 → 400", s == 400, f"{s} {bad}")
    s, saved = req("PUT", "/backups/config",
                   {"enabled": True, "runHour": 5, "retentionDays": 7, "archiveMonths": 3, "verifyRestore": False}, tok)
    s2, back = req("GET", "/backups/config", token=tok)
    check("配置保存并回读一致（runHour=5/retentionDays=7/archiveMonths=3）",
          s == 200 and s2 == 200 and back["runHour"] == 5 and back["retentionDays"] == 7 and back["archiveMonths"] == 3,
          f"{s} {saved} / {back}")

    # 3. 坏 pg_dump 路径 → FAILED + 通知
    s, _ = req("PUT", "/backups/config",
               {"enabled": True, "runHour": 5, "retentionDays": 7, "archiveMonths": 3,
                "pgDumpPath": "/nonexistent/pg/bin", "verifyRestore": False}, tok)
    check("坏 pgDumpPath 保存成功（仅执行期报错）", s == 200, f"{s}")
    s, rec = req("POST", "/backups/run", {}, tok)
    check("坏路径手动触发受理（返回记录）", s == 200 and rec and rec.get("id"), f"{s} {rec}")
    failed = wait_record(tok, rec["id"], {"FAILED"}) if s == 200 else None
    check("坏路径备份终态 FAILED", failed is not None, f"rec={rec}")
    check("FAILED 记录带 errorMessage", bool(failed and failed.get("errorMessage")),
          f"{failed}")
    time.sleep(1)
    s, notifs = req("GET", "/notifications?limit=50", token=tok)
    hit = [n for n in (notifs or []) if n.get("eventType") == "backup.failed"]
    check("backup.failed 站内通知已发", s == 200 and len(hit) > 0, f"{s} {notifs}")

    # 4. 正常手动备份 → SUCCESS
    s, _ = req("PUT", "/backups/config",
               {"enabled": True, "runHour": 5, "retentionDays": 7, "archiveMonths": 3,
                "pgDumpPath": None, "verifyRestore": False}, tok)
    s, rec = req("POST", "/backups/run", {}, tok)
    check("手动触发受理", s == 200 and rec and rec.get("id"), f"{s} {rec}")
    done = wait_record(tok, rec["id"], {"SUCCESS"}, timeout=300) if s == 200 else None
    check("备份终态 SUCCESS", done is not None, f"rec={rec}")
    if done:
        check("sizeBytes > 0", (done.get("sizeBytes") or 0) > 0, f"{done}")
        check("sha256 为 64 位十六进制", bool(re.fullmatch(r"[0-9a-f]{64}", done.get("sha256") or "")),
              f"sha256={done.get('sha256')}")
        check("verifyStatus = OK（pg_restore --list）", done.get("verifyStatus") == "OK", f"{done}")
        check("文件名 devmind-<yyyyMMdd-HHmmss>.dump",
              bool(re.fullmatch(r"devmind-\d{8}-\d{6}(-monthly)?\.dump", done.get("fileName") or "")),
              f"fileName={done.get('fileName')}")

        # 5. 重跑校验
        s, v = req("POST", f"/backups/{done['id']}/verify", {}, tok)
        check("重跑校验 verifyStatus=OK", s == 200 and v.get("verifyStatus") == "OK", f"{s} {v}")

    # 6. 列表倒序 + 状态聚合
    s, page = req("GET", "/backups?page=0&size=10", token=tok)
    ids = [i["id"] for i in page["items"]] if s == 200 else []
    check("分页列表按 id 倒序且至少 2 条", s == 200 and len(ids) >= 2 and ids == sorted(ids, reverse=True),
          f"{s} ids={ids}")
    s, st = req("GET", "/backups/status", token=tok)
    check("status 聚合：lastSuccessAt 非空、overdue=false",
          s == 200 and st.get("lastSuccessAt") and st.get("overdue") is False, f"{s} {st}")

    print(f"\n{'全部通过' if not FAILURES else '失败项: ' + ', '.join(FAILURES)}")
    return 0 if not FAILURES else 1


if __name__ == "__main__":
    sys.exit(main())
