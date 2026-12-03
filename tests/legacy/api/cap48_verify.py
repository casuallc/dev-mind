# -*- coding: utf-8 -*-
"""CAP-48 模型接入管理 E2E（chat-mock，无需外部服务）。CAP-116 去向量化后重写。

运行前提：
1. 依赖已构建：`mvn -q install -DskipTests`。
2. app 独立实例已起（独立 H2 空库即可）：
     mvn -pl devmind-app spring-boot:run -Dspring-boot.run.arguments="--server.port=18090 \
       --spring.profiles.active=e2e \
       --spring.datasource.url=jdbc:h2:file:./tmp/cap48-e2e/devmind;AUTO_SERVER=TRUE"
3. 本机有 python（tests/fixtures/chat-mock.py 由脚本自起，端口 CHAT_MOCK_PORT，默认 18194）。

覆盖：
- FR-01 端点 CRUD/校验（非法 provider / baseUrl / 缺地址 400；RERANK 预留 400）；
- FR-03 连接测试（按 kind 分派 /chat/completions、message 回显真实回复、失败诊断脱敏、
  不回显凭据、结果落库 lastTestOk）、草稿预检（凭据不落库）；
- CAP-116 FR-05：EMBEDDING 已下线——新建一律 400，错误文案指明已下线；
- 平台默认按类型唯一、删除无引用端点。
"""
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
from urllib.parse import quote

BASE = os.environ.get("DEVMIND_BASE", "http://localhost:18090/api")
CHAT_PORT = int(os.environ.get("CHAT_MOCK_PORT", "18194"))
CHAT_BASE = f"http://127.0.0.1:{CHAT_PORT}/v1"
CHAT_FIXTURE = os.path.join(os.path.dirname(__file__), "..", "..", "fixtures", "chat-mock.py")
passed = 0
failed = 0
TOKEN = None


def call(method, path, body=None):
    url = quote(BASE + path, safe=":/?&=%,.-")
    data = None if body is None else json.dumps(body, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=data, method=method,
                                 headers={"Content-Type": "application/json"})
    if TOKEN:
        req.add_header("Authorization", "Bearer " + TOKEN)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else None)
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except Exception:
            return e.code, raw.decode("utf-8", "replace")


def _chat_call(path, body=None):
    """对话 mock 的控制面调用（改回复 / 注入故障 / 回看请求）"""
    data = None if body is None else json.dumps(body).encode("utf-8")
    req = urllib.request.Request(f"http://127.0.0.1:{CHAT_PORT}{path}", data=data,
                                 method="POST" if body is not None else "GET",
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=10) as r:
        return json.loads(r.read())


def chat_requests():
    return _chat_call("/__state")["requests"]


def check(name, cond, detail=""):
    global passed, failed
    if cond:
        passed += 1
        print(f"  PASS  {name}")
    else:
        failed += 1
        print(f"  FAIL  {name}  {detail}")


def endpoints():
    st, eps = call("GET", "/model-endpoints")
    return eps if st == 200 else []


def ep(ep_id):
    return next((e for e in endpoints() if e["id"] == ep_id), None)


# ---------- 起 chat-mock ----------
chat_proc = subprocess.Popen([sys.executable, CHAT_FIXTURE, str(CHAT_PORT)],
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
try:
    for _ in range(50):
        try:
            _chat_call("/__state")
            break
        except Exception:
            time.sleep(0.2)
    else:
        print("chat-mock 启动失败")
        sys.exit(1)

    # ---------- 0. 登录 ----------
    st, login = call("POST", "/auth/login", {"username": "admin", "password": "admin123"})
    TOKEN = (login or {}).get("accessToken") or (login or {}).get("token")
    check("登录 admin", st == 200 and bool(TOKEN), f"{st} {login}")
    if not TOKEN:
        sys.exit(1)

    # ---------- A. CAP-116 FR-05：EMBEDDING 已下线，不可新建 ----------
    print("\n[A] EMBEDDING 端点下线（CAP-116）")
    st, err = call("POST", "/model-endpoints",
                   {"kind": "EMBEDDING", "name": "CAP48-E2E-向量端点", "provider": "mock"})
    check("新建 EMBEDDING 端点被拒 400", st == 400, f"{st} {err}")
    check("错误文案指明 EMBEDDING 已随 CAP-116 下线",
          st == 400 and "下线" in json.dumps(err, ensure_ascii=False), f"{st} {err}")
    st, _ = call("POST", "/model-endpoints/test",
                 {"kind": "EMBEDDING", "provider": "mock"})
    check("EMBEDDING 草稿预检同样 400", st == 400, f"{st}")

    # ---------- B. CHAT 端点：登记 + 按 kind 分派的连接测试 ----------
    print("\n[B] 通用模型（对话）端点登记 + 连接测试")
    # 回复文本故意与探针文本不同：否则「message 里有"可用"」可能只是把探针原样回显了
    _chat_call("/__reply", {"reply": "链路正常-XYZ"})
    st, ec = call("POST", "/model-endpoints",
                  {"kind": "CHAT", "name": "CAP48-E2E-通用模型", "provider": "openai-compatible",
                   "baseUrl": CHAT_BASE, "apiKey": "sk-e2e-chat-123456", "model": "fake-chat",
                   "timeoutSeconds": 10, "topK": 0, "threshold": 1.5})
    check("建对话端点（kind=CHAT）", st == 200 and (ec or {}).get("kind") == "CHAT", f"{st} {ec}")
    EC = (ec or {}).get("id")
    check("HTTP 视图不回显凭据字段", "apiKey" not in (ec or {}) and (ec or {}).get("hasApiKey") is True,
          f"{ec}")
    check("对话端点不吃向量语义：topK/threshold 落 null（越界值也不报错）",
          (ec or {}).get("topK") is None and (ec or {}).get("threshold") is None, f"{ec}")

    st, tc = call("POST", f"/model-endpoints/{EC}/test")
    cmsg = (tc or {}).get("message") or ""
    check("对话连接测试 ok 且 message 回显模型真实回复",
          st == 200 and (tc or {}).get("ok") is True and "链路正常-XYZ" in cmsg, f"{st} {tc}")
    creqs = chat_requests()
    check("探针命中 /v1/chat/completions（chat-mock 无 /embeddings，打错必 404）",
          bool(creqs) and creqs[-1]["path"].endswith("/chat/completions"), f"{creqs[-1:]}")
    check("探针带 model + user 文本 + 解密后的密钥，且不发 max_tokens",
          creqs[-1]["model"] == "fake-chat" and creqs[-1]["role"] == "user"
          and bool(creqs[-1]["prompt"]) and creqs[-1]["hasMaxTokens"] is False
          and creqs[-1]["auth"] == "Bearer sk-e2e-chat-123456", f"{creqs[-1]}")
    check("对话测试结果落库（lastTestOk=True）", ep(EC).get("lastTestOk") is True, f"{ep(EC)}")

    st, mc = call("POST", "/model-endpoints",
                  {"kind": "CHAT", "name": "CAP48-E2E-假对话", "provider": "mock"})
    check("建 mock 对话端点（不需要地址/模型）", st == 200 and (mc or {}).get("kind") == "CHAT",
          f"{st} {mc}")
    MC = (mc or {}).get("id")
    before = len(chat_requests())
    st, tmc = call("POST", f"/model-endpoints/{MC}/test")
    check("mock 对话端点零网络：自报假回复",
          st == 200 and (tmc or {}).get("ok") is True
          and len(chat_requests()) == before, f"{st} {tmc}")

    st, td = call("POST", "/model-endpoints/test",
                  {"kind": "CHAT", "name": "草稿对话", "provider": "openai-compatible",
                   "baseUrl": CHAT_BASE, "model": "fake-chat"})
    check("草稿预检按 kind 分派：对话草稿同样走 /chat/completions",
          st == 200 and (td or {}).get("ok") is True, f"{st} {td}")

    # ---------- C. 参数校验 ----------
    print("\n[C] 参数校验")
    st, _ = call("POST", "/model-endpoints/test",
                 {"kind": "RERANK", "provider": "openai-compatible", "baseUrl": CHAT_BASE,
                  "model": "m"})
    check("RERANK 草稿预检 400（预留类型不发请求）", st == 400, f"{st}")
    st, _ = call("POST", "/model-endpoints", {"kind": "RERANK", "name": "非目标类型", "provider": "mock"})
    check("kind=RERANK 仍为预留（400）", st == 400, f"{st}")
    st, _ = call("POST", "/model-endpoints",
                 {"kind": "CHAT", "name": "对话缺地址", "provider": "openai-compatible",
                  "model": "gpt-4o-mini"})
    check("对话端点缺 baseUrl 400", st == 400, f"{st}")
    st, _ = call("POST", "/model-endpoints",
                 {"kind": "CHAT", "name": "对话非法 provider", "provider": "anthropic"})
    check("对话端点非法 provider 400", st == 400, f"{st}")
    st, _ = call("POST", "/model-endpoints",
                 {"kind": "CHAT", "name": "非法 baseUrl", "provider": "openai-compatible",
                  "baseUrl": "ftp://x", "model": "m"})
    check("baseUrl 非 http/https 400", st == 400, f"{st}")

    # ---------- D. 平台默认 + 失败诊断脱敏 ----------
    print("\n[D] 平台默认 + 失败诊断脱敏")
    st, ec_def = call("PUT", f"/model-endpoints/{EC}/default")
    check("对话端点可设为该类型平台默认",
          st == 200 and (ec_def or {}).get("isDefault") is True, f"{st} {ec_def}")

    _chat_call("/__status", {"code": 401})
    st, tcf = call("POST", f"/model-endpoints/{EC}/test")
    fmsg = (tcf or {}).get("message") or ""
    check("对话端点失败诊断脱敏（不明文回显密钥）",
          st == 200 and (tcf or {}).get("ok") is False and "sk-e2e-chat-123456" not in fmsg
          and "***" in fmsg, f"{st} {tcf}")
    _chat_call("/__status", {"code": 200})

    # ---------- E. 无引用端点可删 ----------
    print("\n[E] 无引用端点可删")
    for ep_id in (EC, MC):
        call("PUT", f"/model-endpoints/{ep_id}/status", {"status": "disabled"})
        st, _ = call("DELETE", f"/model-endpoints/{ep_id}")
        check(f"对话端点 {ep_id} 可删（无引用）", st == 200, f"{st}")

    print(f"\n== CAP-48 E2E: {passed} passed, {failed} failed ==")
    sys.exit(1 if failed else 0)
finally:
    chat_proc.terminate()
