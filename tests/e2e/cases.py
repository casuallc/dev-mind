"""Official cases: independent fixtures, explicit assertions, cleanup registered first."""
import base64
import hashlib
import io
import os
import shutil
import signal
import socket
import struct
import sys
import unittest
import urllib.parse
import uuid
import subprocess
import json
import re
import select
import tarfile
import threading
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def _echo_server():
    """本机回环 echo：隧道 OPEN 的拨号目标。返回 (server socket, port)。"""
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", 0))
    srv.listen(8)

    def serve():
        while True:
            try:
                conn, _ = srv.accept()
            except OSError:
                return

            def relay(c):
                try:
                    while True:
                        data = c.recv(8192)
                        if not data:
                            break
                        c.sendall(data)
                except OSError:
                    pass
                finally:
                    try:
                        c.close()
                    except OSError:
                        pass

            threading.Thread(target=relay, args=(conn,), daemon=True).start()

    threading.Thread(target=serve, daemon=True).start()
    return srv, srv.getsockname()[1]


def _socks5_connect(socks_port, host, target_port, timeout=15):
    """最小 SOCKS5 客户端（无认证、domain 地址形态）。返回 (rep, socket)；rep!=0 时 socket 已关闭。"""
    s = socket.create_connection(("127.0.0.1", socks_port), timeout=timeout)
    s.sendall(b"\x05\x01\x00")
    if s.recv(2) != b"\x05\x00":
        s.close()
        raise AssertionError("SOCKS5 greeting 被拒")
    encoded = host.encode()
    s.sendall(b"\x05\x01\x00\x03" + bytes([len(encoded)]) + encoded + target_port.to_bytes(2, "big"))
    head = b""
    while len(head) < 4:
        chunk = s.recv(4 - len(head))
        assert chunk, "SOCKS5 应答中断"
        head += chunk
    if head[1] != 0:
        s.close()
        return head[1], None
    rest = b""  # BND.ADDR + BND.PORT（服务端固定 0.0.0.0:0 → ATYP=1 共 6 字节）
    while len(rest) < 6:
        rest += s.recv(6 - len(rest))
    return 0, s


class _TcpGate:
    """隔离用例的 runner 控制连接闸门；pause 保留进程与 Claude，仅阻断 hello 到达后端。"""

    def __init__(self, upstream):
        self.upstream = upstream
        self.lock = threading.Lock()
        self.paused = False
        self.closed = False
        self.pairs = set()
        self.held = set()
        self.listener = socket.socket()
        self.listener.bind(("127.0.0.1", 0))
        self.listener.listen(16)
        self.port = self.listener.getsockname()[1]
        self.thread = threading.Thread(target=self._accept, name="e2e-tcp-gate", daemon=True)
        self.thread.start()

    def _accept(self):
        while True:
            try:
                client, _ = self.listener.accept()
            except OSError:
                return
            upstream = None
            with self.lock:
                if self.closed:
                    client.close()
                    continue
                if self.paused:
                    self.held.add(client)
                    continue
                try:
                    upstream = socket.create_connection(self.upstream, timeout=15)
                except OSError:
                    client.close()
                    continue
                pair = (client, upstream)
                self.pairs.add(pair)
            self._start_relay(pair)

    def _start_relay(self, pair):
        for source, target in (pair, pair[::-1]):
            threading.Thread(target=self._relay, args=(source, target, pair),
                             name="e2e-tcp-relay", daemon=True).start()

    def _relay(self, source, target, pair):
        try:
            while True:
                data = source.recv(64 * 1024)
                if not data:
                    break
                target.sendall(data)
        except OSError:
            pass
        finally:
            with self.lock:
                self.pairs.discard(pair)
                closed = self.closed
            for sock in pair:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                sock.close()
            if closed:
                return

    def pause(self):
        with self.lock:
            self.paused = True
            pairs = list(self.pairs)
            self.pairs.clear()
        for pair in pairs:
            for sock in pair:
                try:
                    sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                sock.close()

    def resume(self):
        with self.lock:
            self.paused = False
            held = list(self.held)
            self.held.clear()
            pairs = []
            for client in held:
                try:
                    upstream = socket.create_connection(self.upstream, timeout=15)
                    pair = (client, upstream)
                    self.pairs.add(pair)
                    pairs.append(pair)
                except OSError:
                    client.close()
        for pair in pairs:
            self._start_relay(pair)

    def wait_held(self, timeout=40):
        deadline = time.monotonic() + timeout
        while True:
            with self.lock:
                if self.held:
                    return
            if time.monotonic() >= deadline:
                raise AssertionError("runner 重连未到达暂停闸门")
            time.sleep(0.1)

    def close(self):
        with self.lock:
            if self.closed:
                return
            self.closed = True
            pairs, held = list(self.pairs), list(self.held)
            self.pairs.clear()
            self.held.clear()
            listener = self.listener
        listener.close()
        for sock in held + [sock for pair in pairs for sock in pair]:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            sock.close()
        self.thread.join(timeout=5)


class _SessionWebSocket:
    """标准库最小 RFC 6455 客户端：Bearer 握手、masked text、分片与控制帧。"""

    def __init__(self, base, token, session_id=None, *, path=None, expected_status=101):
        parsed = urllib.parse.urlsplit(base)
        if parsed.scheme != "http":
            raise AssertionError("隔离 WS 只支持 http")
        self.sock = socket.create_connection((parsed.hostname, parsed.port or 80), timeout=15)
        self.buffer = b""
        self.fragments = []
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        request_path = path or f"/ws/sessions/{session_id}"
        authorization = f"Authorization: Bearer {token}\r\n" if token else ""
        request = (f"GET {request_path} HTTP/1.1\r\n"
                   f"Host: {parsed.netloc}\r\n"
                   "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                   f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n"
                   f"{authorization}\r\n")
        self.sock.sendall(request.encode("ascii"))
        response = b""
        while b"\r\n\r\n" not in response:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise AssertionError("WS 握手提前断开")
            response += chunk
            if len(response) > 64 * 1024:
                raise AssertionError("WS 握手响应过大")
        head, self.buffer = response.split(b"\r\n\r\n", 1)
        lines = head.decode("iso-8859-1").split("\r\n")
        self.status = int(lines[0].split(" ", 2)[1])
        if self.status != expected_status:
            raise AssertionError("WS 握手失败: " + lines[0])
        if self.status != 101:
            return
        headers = {}
        for line in lines[1:]:
            name, value = line.split(":", 1)
            headers[name.strip().lower()] = value.strip()
        expected = base64.b64encode(hashlib.sha1(
            (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode("ascii")).digest()).decode("ascii")
        if headers.get("sec-websocket-accept") != expected:
            raise AssertionError("会话 WS 握手校验失败")

    def _read(self, count):
        while len(self.buffer) < count:
            chunk = self.sock.recv(64 * 1024)
            if not chunk:
                raise AssertionError("会话 WS 在读取帧时断开")
            self.buffer += chunk
        data, self.buffer = self.buffer[:count], self.buffer[count:]
        return data

    def _frame(self):
        head = self._read(2)
        while True:
            fin, opcode, masked, length = bool(head[0] & 0x80), head[0] & 0x0f, bool(head[1] & 0x80), head[1] & 0x7f
            if masked:
                raise AssertionError("服务端 WS 帧不应带 mask")
            if length == 126:
                length = struct.unpack(">H", self._read(2))[0]
            elif length == 127:
                length = struct.unpack(">Q", self._read(8))[0]
            if length > 16 * 1024 * 1024:
                raise AssertionError("会话 WS 帧超过测试上限")
            payload = self._read(length)
            if opcode == 0x8:
                raise AssertionError("会话 WS 被服务端关闭")
            if opcode == 0x9:
                self._send(0xA, payload)
                continue
            if opcode == 0xA:
                continue
            if opcode == 0x0:
                if not self.fragments:
                    raise AssertionError("会话 WS 出现无起始分片")
                self.fragments.append(payload)
            elif not self.fragments:
                if not fin:
                    self.fragments = [payload]
                    continue
                return json.loads(payload.decode("utf-8"))
            else:
                raise AssertionError("会话 WS 在分片消息中插入新数据帧")
            if fin:
                data = b"".join(self.fragments)
                self.fragments.clear()
                return json.loads(data.decode("utf-8"))

    def _send(self, opcode, payload):
        mask = os.urandom(4)
        length = len(payload)
        header = bytes([0x80 | opcode])
        if length < 126:
            header += bytes([0x80 | length])
        elif length <= 0xffff:
            header += bytes([0x80 | 126]) + struct.pack(">H", length)
        else:
            header += bytes([0x80 | 127]) + struct.pack(">Q", length)
        masked = bytes(value ^ mask[index % 4] for index, value in enumerate(payload))
        self.sock.sendall(header + mask + masked)

    def send_json(self, value):
        self._send(0x1, json.dumps(value).encode("utf-8"))

    def next_frame(self, timeout=30):
        deadline = time.monotonic() + timeout
        while True:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise AssertionError("等待会话 WS 帧超时")
            ready, _, _ = select.select([self.sock], [], [], remaining)
            if not ready:
                continue
            self.sock.settimeout(max(1.0, deadline - time.monotonic()))
            return self._frame()

    def wait_event(self, predicate, timeout=45):
        deadline = time.monotonic() + timeout
        while True:
            frame = self.next_frame(max(0.1, deadline - time.monotonic()))
            if frame.get("type") == "event" and predicate(frame.get("event") or {}):
                return frame["event"]

    def close(self):
        try:
            self._send(0x8, struct.pack(">H", 1000))
        except OSError:
            pass
        self.sock.close()


class Smoke(unittest.TestCase):
    api = None

    def test_health(self):
        self.assertEqual("UP", self.api.request("GET", "/health")["status"])

    def test_anonymous_rejected(self):
        self.api.request("GET", "/auth/me", expected=401, authenticated=False)

    def test_identity(self):
        self.assertTrue(self.api.request("GET", "/auth/me")["username"])

    def test_projects(self):
        self.assertIsInstance(self.api.request("GET", "/projects"), list)

    def test_changelog(self):
        page = self.api.request("GET", "/changelog?page=0&size=1")
        self.assertIsInstance(page["items"], list)


class Regression(unittest.TestCase):
    api = None
    workspace = None

    def test_menu_grants_drive_visible_menu(self):
        from support import Api
        catalog = self.api.request("GET", "/auth/menus/catalog")
        keys = {item["menuKey"] for item in catalog}
        self.assertIn("admin.users", keys)
        self.assertIn("project.tests", keys)
        # 后台「系统设置」菜单收口：通知通道/防打扰（原独立菜单页签下沉）与数据备份（原个人设置页签迁移）三个平铺页签
        by_key = {item["menuKey"]: item for item in catalog}
        self.assertEqual("MENU", by_key["admin.system-settings"]["nodeType"])
        for key in ("admin.notifications.tab.channels", "admin.notifications.tab.prefs",
                    "admin.system-settings.tab.db-backup"):
            self.assertEqual("TAB", by_key[key]["nodeType"])
            self.assertEqual("admin.system-settings", by_key[key]["parentKey"])
        for key in ("admin.notifications.action.manage-channel", "admin.notifications.action.test-channel",
                    "admin.notifications.action.save-prefs", "admin.system-settings.action.manage-db-backup"):
            self.assertEqual("ACTION", by_key[key]["nodeType"])
            self.assertEqual("admin.system-settings", by_key[key]["parentKey"])
        self.assertNotIn("admin.notifications", keys)
        self.assertNotIn("top.settings.tab.db-backup", keys)
        self.assertNotIn("top.settings.action.manage-db-backup", keys)
        original = self.api.request("GET", "/auth/menus/grants")["grants"]["DEVELOPER"]
        self.addCleanup(self.api.request, "PUT", "/auth/menus/grants",
                        {"role": "DEVELOPER", "menuKeys": original})
        username = "e2e-menu-" + uuid.uuid4().hex[:10]
        password = "e2e-" + uuid.uuid4().hex
        user = self.api.request("POST", "/auth/users", {"username": username, "password": password,
                                                        "role": "DEVELOPER"})
        self.addCleanup(self.api.request, "DELETE", "/auth/users/" + user["id"])
        client = Api(self.api.base)
        client.login(username, password)

        visible = client.request("GET", "/auth/menus")
        initial = {m["menuKey"] for m in visible["items"]}
        self.assertIn("top.home", initial)
        self.assertNotIn("admin.dashboard", initial)
        self.assertIn("/home", visible["knownPaths"])
        client.request("GET", "/auth/menus/catalog", expected=403)
        client.request("PUT", "/auth/menus/grants", {"role": "VIEWER", "menuKeys": []}, expected=403)

        # 子节点授权隐含祖先（CAP-103），撤下父节点必须先撤掉其全部后代
        updated = [k for k in original
                   if k != "top.home" and not k.startswith("top.home.")
                   and k != "project.tests" and not k.startswith("project.tests.")]
        updated.append("admin.dashboard")
        self.api.request("PUT", "/auth/menus/grants", {"role": "DEVELOPER", "menuKeys": updated})
        after = {m["menuKey"] for m in client.request("GET", "/auth/menus")["items"]}
        self.assertNotIn("top.home", after)
        self.assertNotIn("top.home.tab.overview", after)
        self.assertNotIn("project.tests", after)
        self.assertNotIn("project.tests.tab.suites", after)
        self.assertIn("admin.dashboard", after)
        self.assertIn("admin.dashboard",
                      self.api.request("GET", "/auth/menus/grants")["grants"]["DEVELOPER"])
        admin_keys = {m["menuKey"] for m in self.api.request("GET", "/auth/menus")["items"]}
        self.assertIn("admin.users", admin_keys)
        self.assertNotIn("admin.menus", admin_keys)

        self.api.request("PUT", "/auth/menus/grants", {"role": "ADMIN", "menuKeys": []}, expected=400)
        self.api.request("PUT", "/auth/menus/grants", {"role": "DEVELOPER", "menuKeys": ["not.exists"]},
                         expected=400)

    def _ensure_user_absent(self, username):
        for user in self.api.request("GET", "/auth/users"):
            if user["username"] == username:
                self.api.request("DELETE", "/auth/users/" + user["id"])

    def _ensure_role_absent(self, code):
        if code in {role["code"] for role in self.api.request("GET", "/auth/roles")}:
            self.api.request("DELETE", "/auth/roles/" + code)

    def test_role_management_drives_user_permissions(self):
        from support import Api
        code = "E2E_" + uuid.uuid4().hex[:8].upper()
        name = "E2E 只读角色"
        role = self.api.request("POST", "/auth/roles", {"code": code.lower(), "name": name,
                                                       "description": "临时角色", "baseRole": "VIEWER"})
        self.addCleanup(self._ensure_role_absent, code)
        self.assertEqual(code, role["code"])
        self.assertFalse(role["builtin"])
        self.assertEqual("VIEWER", role["baseRole"])
        self.assertEqual(0, role["userCount"])
        self.assertIn("top.home", role["menuKeys"])
        self.assertIn("project.tests", role["menuKeys"])
        self.assertFalse([key for key in role["menuKeys"] if key.startswith("admin.")])

        self.api.request("POST", "/auth/roles", {"code": code, "name": name, "baseRole": "VIEWER"},
                         expected=409)
        self.api.request("POST", "/auth/roles", {"code": "E2E_BAD_" + uuid.uuid4().hex[:6].upper(),
                                                 "name": "x", "baseRole": "ADMIN"}, expected=400)

        username = "e2e-role-" + uuid.uuid4().hex[:10]
        password = "e2e-" + uuid.uuid4().hex
        user = self.api.request("POST", "/auth/users", {"username": username, "password": password,
                                                        "role": code})
        self.addCleanup(self._ensure_user_absent, username)
        self.assertEqual(code, user["roleCode"])
        self.assertEqual(name, user["roleName"])
        self.assertEqual("VIEWER", user["role"])

        client = Api(self.api.base)
        client.login(username, password)
        client.request("GET", "/auth/roles", expected=403)
        client.request("GET", "/auth/users", expected=403)
        client.request("GET", "/auth/menus/catalog", expected=403)
        client.request("PUT", "/auth/menus/grants", {"role": code, "menuKeys": []}, expected=403)

        initial = {m["menuKey"] for m in client.request("GET", "/auth/menus")["items"]}
        self.assertIn("top.home", initial)
        self.assertNotIn("admin.dashboard", initial)

        self.api.request("PUT", "/auth/menus/grants",
                         {"role": code, "menuKeys": ["top.home", "admin.dashboard"]})
        after = {m["menuKey"] for m in client.request("GET", "/auth/menus")["items"]}
        self.assertEqual({"top.home", "admin.dashboard"}, after)

        updated = self.api.request("PUT", "/auth/roles/" + code,
                                   {"name": name, "baseRole": "DEVELOPER"})
        self.assertEqual("DEVELOPER", updated["baseRole"])
        self.assertEqual(1, updated["userCount"])

        client.login(username, password)
        me = client.request("GET", "/auth/me")
        self.assertEqual("DEVELOPER", me["role"])
        self.assertEqual(code, me["roleCode"])
        self.assertEqual(name, me["roleName"])

        self.api.request("DELETE", "/auth/roles/" + code, expected=400)
        self.api.request("DELETE", "/auth/users/" + user["id"])
        self.api.request("DELETE", "/auth/roles/" + code)
        self.assertNotIn(code, {role["code"] for role in self.api.request("GET", "/auth/roles")})
        self.assertNotIn(code, self.api.request("GET", "/auth/menus/grants")["roles"])

        self.api.request("PUT", "/auth/roles/ADMIN", {"name": "x"}, expected=400)
        self.api.request("DELETE", "/auth/roles/ADMIN", expected=400)

    def test_fine_grained_menu_tab_action_permissions(self):
        from support import Api
        catalog = {item["menuKey"]: item for item in self.api.request("GET", "/auth/menus/catalog")}
        self.assertEqual("MENU", catalog["top.bookmarks"]["nodeType"])
        self.assertEqual("TAB", catalog["top.bookmarks.tab.tags"]["nodeType"])
        self.assertEqual("top.bookmarks", catalog["top.bookmarks.tab.tags"]["parentKey"])
        self.assertEqual("ACTION", catalog["top.bookmarks.action.manage-bookmark"]["nodeType"])
        self.assertTrue(catalog["top.bookmarks.action.manage-bookmark"]["writeAction"])

        code = "E2E_" + uuid.uuid4().hex[:8].upper()
        role = self.api.request("POST", "/auth/roles", {"code": code.lower(), "name": "E2E 细粒度权限",
                                                       "baseRole": "DEVELOPER"})
        self.addCleanup(self._ensure_role_absent, code)
        self.assertEqual("DEVELOPER", role["baseRole"])
        username = "e2e-perm-" + uuid.uuid4().hex[:10]
        password = "e2e-" + uuid.uuid4().hex
        self.api.request("POST", "/auth/users", {"username": username, "password": password, "role": code})
        self.addCleanup(self._ensure_user_absent, username)
        client = Api(self.api.base)
        client.login(username, password)

        # 只授予一个页签：祖先菜单自动补齐，兄弟页签与按钮均不可见
        self.api.request("PUT", "/auth/menus/grants",
                         {"role": code, "menuKeys": ["top.bookmarks.tab.tags"]})
        visible = {m["menuKey"]: m for m in client.request("GET", "/auth/menus")["items"]}
        self.assertEqual({"top.bookmarks", "top.bookmarks.tab.tags"}, set(visible))
        self.assertEqual("TAB", visible["top.bookmarks.tab.tags"]["nodeType"])
        self.assertNotIn("top.bookmarks.tab.shares", visible)
        self.assertNotIn("top.bookmarks.action.manage-bookmark", visible)

        # 未授予按钮权限：写接口被后端拦截
        client.request("POST", "/bookmark-groups", {"name": "e2e-denied"}, expected=403)
        client.request("POST", "/bookmark-tags", {"name": "e2e-denied"}, expected=403)

        # 授予 manage-group 后通过权限层（空体落到参数校验 400），兄弟按钮仍被拦截
        self.api.request("PUT", "/auth/menus/grants",
                         {"role": code, "menuKeys": ["top.bookmarks.tab.tags",
                                                     "top.bookmarks.action.manage-group"]})
        visible = {m["menuKey"] for m in client.request("GET", "/auth/menus")["items"]}
        self.assertEqual({"top.bookmarks", "top.bookmarks.tab.tags",
                          "top.bookmarks.action.manage-group"}, visible)
        client.request("POST", "/bookmark-groups", {}, expected=400)
        client.request("POST", "/bookmark-tags", {"name": "e2e-denied"}, expected=403)

    def test_project_lifecycle(self):
        path = self.workspace / ("project-" + uuid.uuid4().hex)
        path.mkdir()
        subprocess.run(["git", "init", "--initial-branch=master", str(path)], check=True, capture_output=True)
        body = {"name": "e2e-project", "path": path.as_posix(), "defaultBranch": "master",
                "tags": ["e2e"], "description": "temporary fixture", "status": "ACTIVE"}
        project = self.api.request("POST", "/projects", body)
        route = "/projects/" + str(project["id"])
        self.addCleanup(self.api.request, "DELETE", route)
        self.assertEqual(body["name"], self.api.request("GET", route)["name"])
        self.api.request("POST", "/projects", body, expected=409)
        body["name"] = "e2e-project-updated"
        self.assertEqual(body["name"], self.api.request("PUT", route, body)["name"])

    # ---------------- CAP-104 测试平台 MVP ----------------

    def _cap104_project(self):
        path = self.workspace / ("project-" + uuid.uuid4().hex)
        path.mkdir()
        subprocess.run(["git", "init", "--initial-branch=master", str(path)],
                       check=True, capture_output=True)
        project = self.api.request("POST", "/projects", {
            "name": "e2e-test-" + uuid.uuid4().hex[:8], "path": path.as_posix(),
            "defaultBranch": "master", "tags": ["e2e"], "status": "ACTIVE"})
        self.addCleanup(self.api.request, "DELETE", "/projects/" + project["id"])
        return project["id"]

    def _cap104_suite(self, project_id):
        module = self.api.request("POST", f"/projects/{project_id}/test-modules", {
            "name": "e2e-module-" + uuid.uuid4().hex[:8], "description": "e2e",
            "tags": "e2e", "owner": "e2e", "sortNo": 1})
        self.addCleanup(self.api.request, "DELETE", "/test-modules/" + str(module["id"]))
        suite = self.api.request("POST", f"/projects/{project_id}/test-suites", {
            "name": "e2e-suite-" + uuid.uuid4().hex[:8], "kind": "api",
            "moduleId": module["id"], "owner": "e2e", "tags": "api"})
        self.addCleanup(self.api.request, "DELETE", "/test-suites/" + str(suite["id"]))
        return module, suite

    def _cap104_http_spec(self, case_key, expected_status="200"):
        return {"caseKey": case_key, "title": "健康检查", "type": "HTTP", "priority": "P1",
                "tags": ["e2e"],
                "assertions": [
                    {"source": "HTTP_STATUS", "op": "EQUALS", "expected": expected_status},
                    {"source": "JSON_PATH", "selector": "$.status", "op": "EQUALS", "expected": "UP"}],
                "executor": {"location": "SERVER", "timeoutSec": 20},
                "http": {"method": "GET", "path": "/health"},
                "source": {"kind": "MANUAL", "note": "e2e"}}

    def _cap104_wait_run(self, run_id):
        deadline = time.monotonic() + 60
        while True:
            run = self.api.request("GET", f"/test-runs/{run_id}")
            if run["status"] not in ("QUEUED", "RUNNING"):
                return run
            self.assertLess(time.monotonic(), deadline, "CAP-104 run did not finish in 60s")
            time.sleep(1)

    def _cap104_approved_case(self, suite_path, spec):
        saved = self.api.request("POST", suite_path + "/test-cases",
                                 {"changeNote": "e2e", "spec": spec})
        case = saved["testCase"]
        self.addCleanup(self.api.request, "DELETE", "/test-cases/" + str(case["id"]))
        self.api.request("POST", f"/test-cases/{case['id']}/review",
                         {"reviewStatus": "APPROVED", "note": "e2e approve"})
        return case

    def _cap104_environment(self, project_id, node_ids=None, name="TEST"):
        environment = self.api.request("POST", f"/projects/{project_id}/environments", {
            "name": name, "nodeIds": node_ids or [],
            "variables": {"baseUrl": self.api.base}, "productVersion": "1.0.0",
            "precheckJson": json.dumps({"config": {"expectedVersion": "1.0.0"}})})
        self.addCleanup(self.api.request, "DELETE",
                        f"/projects/{project_id}/environments/{environment['id']}")
        return environment

    def _cap104_register_plan(self, plan):
        state = {"deleted": False}

        def cleanup():
            if not state["deleted"]:
                self.api.request("DELETE", f"/test-plans/{plan['id']}")
                state["deleted"] = True

        self.addCleanup(cleanup)
        return plan, state

    def _cap104_plan(self, project_id, body):
        return self._cap104_register_plan(
            self.api.request("POST", f"/projects/{project_id}/test-plans", body))

    def _cap104_copy_plan(self, plan_id):
        return self._cap104_register_plan(
            self.api.request("POST", f"/test-plans/{plan_id}/copy", {}))

    def _cap104_delete_plan(self, plan_id, state):
        if state["deleted"]:
            return
        self.api.request("DELETE", f"/test-plans/{plan_id}")
        state["deleted"] = True

    def _cap104_baseline(self, plan_run_id, name):
        baseline = self.api.request("POST", f"/test-plan-runs/{plan_run_id}/baselines",
                                    {"name": name, "productVersion": "1.0.0"})
        state = {"deleted": False}

        def cleanup():
            if not state["deleted"]:
                self.api.request("DELETE", f"/test-baselines/{baseline['id']}")
                state["deleted"] = True

        self.addCleanup(cleanup)
        return baseline, state

    def _cap104_wait_plan_run(self, plan_run_id, timeout=240):
        deadline = time.monotonic() + timeout
        while True:
            run = self.api.request("GET", f"/test-plan-runs/{plan_run_id}")
            if run["status"] not in ("QUEUED", "RUNNING"):
                return run
            self.assertLess(time.monotonic(), deadline, "CAP-104 plan run did not finish in 240s")
            time.sleep(1)

    @staticmethod
    def _cap104_java_hash(value):
        h = 0
        for ch in value:
            h = (31 * h + ord(ch)) & 0xFFFFFFFF
        return h - 0x100000000 if h >= 0x80000000 else h

    @staticmethod
    def _cap104_zip_entries(blob):
        with zipfile.ZipFile(io.BytesIO(blob)) as archive:
            if archive.testzip() is not None:
                raise AssertionError("evidence zip contains a corrupt entry")
            return {name: archive.read(name) for name in archive.namelist()}

    def _cap104_issue_node(self, name):
        issued = self.api.request("POST", "/agent-nodes", {"name": name, "labels": "e2e"})
        node_id = str(issued["node"]["id"])
        state = {"deleted": False}

        def cleanup():
            if not state["deleted"]:
                self.api.request("DELETE", "/agent-nodes/" + node_id)
                state["deleted"] = True

        self.addCleanup(cleanup)
        return node_id, issued["token"]

    def _cap104_create_node(self, name):
        node_id, _ = self._cap104_issue_node(name)
        return node_id

    def _cap104_start_runner(self, name, *, go_chat=False, project_paths=None, workspace_seed=None,
                             shell_exec=False, exec_allowlist=("bash",), terminal_allowlist=None,
                             control_endpoint=None):
        node_id, token = self._cap104_issue_node(name)
        folder = self.workspace / ("runner-" + uuid.uuid4().hex[:8])
        folder.mkdir()
        if shell_exec:
            (folder / "work" / "e2e-node-dir").mkdir(parents=True)
        if workspace_seed is not None:
            workspace_root = folder / "workspaces"
            workspace_root.mkdir()
            (workspace_root / "e2e-usage.txt").write_bytes(workspace_seed)
            if go_chat:
                expired = workspace_root / "_chat" / "e2e-expired-sandbox"
                expired.mkdir(parents=True)
                old = time.time() - 16 * 86400
                os.utime(expired, (old, old))
        parsed = urllib.parse.urlsplit(self.api.base)
        ws_scheme = "wss" if parsed.scheme == "https" else "ws"
        server_url = urllib.parse.urlunsplit((ws_scheme, parsed.netloc, "/ws/agent", "", ""))
        if control_endpoint is not None:
            self.assertTrue(go_chat, "控制连接闸门只支持 Go runner")
            gate = urllib.parse.urlsplit(control_endpoint)
            self.assertEqual("ws", gate.scheme)
            server_url = urllib.parse.urlunsplit((gate.scheme, gate.netloc, "/ws/agent", "", ""))
        if go_chat:
            runner = Path(os.environ["E2E_GO_RUNNER"]).resolve()
            claude = os.environ.get("E2E_GO_CLAUDE_FIXTURE")
            self.assertTrue(runner.is_file(), "E2E_GO_RUNNER must name the built Go runner")
            self.assertTrue(claude and Path(claude).is_file(),
                            "E2E_GO_CLAUDE_FIXTURE must name the Go test executable")
            environment = dict(os.environ, DEVMIND_RUNNER_TOKEN=token)
            config = folder / "runner.json"
            settings = {"projectPaths": project_paths or {}, "worklogRoot": "worklog"}
            if shell_exec:
                bash = shutil.which("bash")
                self.assertTrue(bash, "bash not found on PATH")
                settings.update(execShell=str(Path(bash).resolve()), execAllowlist=list(exec_allowlist),
                                workDir="work")
                environment["PATH"] = str(Path(bash).parent) + os.pathsep + environment.get("PATH", "")
            if workspace_seed is not None:
                settings["gcInitialDelayMinutes"] = 0
            if terminal_allowlist is not None:
                settings["terminalAllowlist"] = terminal_allowlist
            config.write_text(json.dumps(settings), encoding="utf-8")
            return self._start_runner_process(node_id, folder, [
                str(runner), "-config", str(config), "-server-url", server_url,
                "-workspace-root", str(folder / "workspaces"),
                "-claude-path", str(Path(claude).resolve()),
            ], environment, min_protocol=27 if shell_exec else 2)
        jar_source = ROOT / "devmind-agent-runner" / "target" / "devmind-agent-runner.jar"
        self.assertTrue(jar_source.is_file(),
                        "runner jar missing; build with mvn -q install -DskipTests")
        jar = folder / "devmind-agent-runner.jar"
        shutil.copy2(jar_source, jar)
        java = shutil.which("java")
        bash = shutil.which("bash")
        self.assertTrue(java, "java not found on PATH")
        self.assertTrue(bash, "bash not found on PATH")
        config = folder / "agent.properties"
        properties = [
            f"serverUrl={server_url}",
            f"token={token}",
            "executor=fake",
            "execAllowlist=" + ",".join(exec_allowlist),
            f"execShell={Path(bash).as_posix()}",
            f"workDir={(folder / 'work').as_posix()}",
            f"workspaceRoot={(folder / 'workspaces').as_posix()}",
            f"worklogRoot={(folder / 'worklog').as_posix()}",
            "gitProxyEnabled=false",
            "maxConcurrent=4",
            "gcInitialDelayMinutes=600",
            "gcIntervalMinutes=600",
            "partialMessages=false",
        ]
        properties.extend(f"project.{key}={Path(path).as_posix()}"
                          for key, path in (project_paths or {}).items())
        if terminal_allowlist is not None:
            properties.append("terminalAllowlist=" + ",".join(terminal_allowlist))
        config.write_text("\n".join(properties) + "\n", encoding="utf-8")
        env = os.environ.copy()
        env["PATH"] = str(Path(bash).parent) + os.pathsep + env.get("PATH", "")
        return self._start_runner_process(node_id, folder, [java, "-jar", str(jar), str(config)], env,
                                          min_protocol=24)

    def _start_runner_process(self, node_id, folder, command, env, *, min_protocol):
        log = (folder / "runner.log").open("w", encoding="utf-8")
        with log:
            proc = subprocess.Popen(command, cwd=folder, env=env, stdout=log, stderr=subprocess.STDOUT,
                                    start_new_session=os.name != "nt")
        stopped = {"value": False}

        def stop():
            if stopped["value"]:
                return
            stopped["value"] = True
            try:
                if os.name == "nt":
                    subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"],
                                   capture_output=True)
                    proc.wait(timeout=15)
                else:
                    try:
                        os.killpg(proc.pid, signal.SIGTERM)
                        proc.wait(timeout=10)
                    except ProcessLookupError:
                        pass
                    except subprocess.TimeoutExpired:
                        os.killpg(proc.pid, signal.SIGKILL)
                        proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                proc.kill()

        self.addCleanup(stop)
        deadline = time.monotonic() + 90
        while True:
            nodes = self.api.request("GET", "/agent-nodes")
            node = next((n for n in nodes if str(n["id"]) == node_id), None)
            if node and node.get("status") == "ONLINE" and (node.get("protocolVersion") or 0) >= min_protocol:
                return node_id
            self.assertIsNone(proc.poll(), "runner exited before ONLINE; see tmp runner.log")
            self.assertLess(time.monotonic(), deadline, "runner did not reach ONLINE within 90s")
            time.sleep(1)

    @staticmethod
    def _cap104_program_zip():
        manifest = {"contractVersion": "1", "name": "e2e-program", "version": "1.0.0",
                    "runtime": "SHELL", "entrypoint": "run.sh",
                    "targetOs": "ANY", "targetArch": "ANY", "description": "e2e program"}
        script = """#!/usr/bin/env bash
set -uo pipefail
test -n "${DEVMIND_INPUT:-}" || exit 3
test -n "${DEVMIND_RESULT:-}" || exit 4
test -n "${DEVMIND_ARTIFACTS:-}" || exit 5
if grep -q '"apiToken"' "$DEVMIND_INPUT"; then exit 9; fi
if ! grep -q '"visibleParam":"e2e"' "$DEVMIND_INPUT"; then exit 7; fi
if [ -z "${apiToken:-}" ]; then exit 8; fi
echo "e2e program ran"
mkdir -p "$DEVMIND_ARTIFACTS"
printf 'artifact-ok' > "$DEVMIND_ARTIFACTS/report.txt"
printf '%s' '{"contractVersion":"1","status":"pass","message":"e2e program pass","metrics":{"checked":2},"assertions":[{"name":"input-filtered","pass":true,"expected":"no apiToken","actual":"no apiToken"}]}' > "$DEVMIND_RESULT"
"""
        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w") as archive:
            archive.writestr(".devmind-program.json", json.dumps(manifest))
            archive.writestr("run.sh", script)
        return buffer.getvalue()

    @staticmethod
    def _cap104_program_spec(case_key, asset_id):
        return {"caseKey": case_key, "title": "程序型用例 " + case_key, "type": "COMMAND",
                "priority": "P1", "tags": ["e2e", "program"],
                "assertions": [{"source": "EXIT_CODE", "op": "EQUALS", "expected": "0"}],
                "executor": {"location": "NODE", "timeoutSec": 120},
                "command": {"command": "bash run.sh", "contractVersion": "1"},
                "source": {"kind": "ASSET", "assetId": asset_id, "note": "e2e program"}}

    def test_worklog_session_collect_outputs(self):
        code = "e2e-collect-" + uuid.uuid4().hex[:8]
        node = self._cap104_start_runner(code, go_chat=bool(os.environ.get("E2E_GO_RUNNER")), shell_exec=True)
        self.api.request("POST", f"/agent-nodes/{node}/default")
        self.addCleanup(self.api.request, "POST", f"/agent-nodes/{node}/unset-default")
        self.assertFalse(self.api.request("GET", "/worklog/workspace")["exists"])
        # WORKLOG projects have no delete operation and live in the isolated database.
        workspace = self.api.request("POST", "/worklog/workspace/ensure")
        project = workspace["projectId"]
        self.assertTrue(project)
        session = self.api.request("POST", "/sessions", {"projectId": project, "taskSpec": code, "agentNodeId": node})
        path = "/sessions/" + session["id"]
        self.addCleanup(self.api.request, "DELETE", path)
        deadline = time.monotonic() + 30
        while True:
            events = self.api.request("GET", path + "/events?afterSeq=-1")
            if any(e["type"] == "assistant" and code in (e.get("content") or "") for e in events):
                break
            self.assertLess(time.monotonic(), deadline, "工作日志会话未启动")
            time.sleep(0.2)

        detail = next(n for n in self.api.request("GET", "/agent-nodes") if str(n["id"]) == node)
        drafts = Path(detail["workDir"]) / "worklog"
        owner_dirs = [p for p in drafts.iterdir() if p.is_dir()]
        self.assertEqual(1, len(owner_dirs))
        output = owner_dirs[0] / ".devmind" / "output"
        output.mkdir(parents=True, exist_ok=True)
        stale = output / "e2e-old.md"
        stale.write_text("past session", encoding="utf-8")
        old = time.time() - 3600
        os.utime(stale, (old, old))
        notes = output / "e2e-notes.md"
        notes.write_text(code, encoding="utf-8")
        binary = b"\xff\x00\xf0e2e"
        (output / "e2e-report.bin").write_bytes(binary)

        self.assertEqual([], self.api.request("GET", path + "/outputs"))
        collect = self.api.request("POST", path + "/outputs/collect")
        self.assertTrue(collect["collected"], collect)
        files = {entry["fileName"]: entry for entry in collect["files"]}
        self.assertEqual({"e2e-notes.md", "e2e-report.bin"}, set(files))
        self.assertEqual(code, self.api.request("GET", path + "/outputs/e2e-notes.md")["content"])
        attachment = files["e2e-report.bin"]["attachmentId"]
        self.assertTrue(attachment)
        self.assertEqual(binary, self.api.download(f"/attachments/{attachment}/raw"))

        notes.write_text(code + "-final", encoding="utf-8")
        self.api.request("POST", path + "/finish")
        self._cap109_wait_status(session["id"], ("DONE",), timeout=30)
        collect = self.api.request("POST", path + "/outputs/collect")
        self.assertFalse(collect["collected"], collect)
        self.assertEqual(code + "-final", self.api.request("GET", path + "/outputs/e2e-notes.md")["content"])
        self.assertTrue(stale.is_file(), "工作日志目录退出后应保留")

    def test_worklog_settings_agent_node(self):
        # 个人执行节点（设置 → 工作日志）：存取/校验 + AI 生成会话显式路由到该节点。
        code = "e2e-wlnode-" + uuid.uuid4().hex[:8]
        node = self._cap104_start_runner(code, go_chat=bool(os.environ.get("E2E_GO_RUNNER")))
        self.addCleanup(self.api.request, "PUT", "/worklog/settings", {"agentNodeId": ""})

        settings = self.api.request("GET", "/worklog/settings")
        self.assertIsNone(settings.get("agentNodeId"), "未设置时应为 null（跟随默认路由）")
        # 未登记的节点拒绝（在线性留 launch 判定，存在性保存即校验）
        self.api.request("PUT", "/worklog/settings", {"agentNodeId": "99999999"}, expected=400)
        updated = self.api.request("PUT", "/worklog/settings", {"agentNodeId": str(node)})
        self.assertEqual(str(node), updated["agentNodeId"])

        # 不设平台默认节点：空间创建亲和与生成会话都应取个人设置节点（先补素材防预检 400）
        self.api.request("POST", "/worklog/entries",
                         {"workDate": "2026-12-22", "title": "e2e 条目 " + code, "hours": 1})
        ack = self.api.request("POST", "/worklog/daily/generate",
                               {"date": "2026-12-22", "force": False})
        self.assertTrue(ack.get("sessionId"), ack)
        path = "/sessions/" + ack["sessionId"]
        self.addCleanup(self.api.request, "DELETE", path)
        detail = self.api.request("GET", path)
        self.assertEqual(str(node), detail.get("agentNodeId"),
                         "生成会话须显式路由到个人设置节点")
        # 同空间同时仅允许一个 RUNNING 会话：先收口再验清除后的回落路由
        self.api.request("POST", path + "/finish")
        self._cap109_wait_status(ack["sessionId"], ("DONE", "TERMINATED"), timeout=30)

        # 清除后回落：空间已建、亲和节点 = 个人设置节点，仍路由到同一节点
        cleared = self.api.request("PUT", "/worklog/settings", {"agentNodeId": ""})
        self.assertIsNone(cleared.get("agentNodeId"))
        self.api.request("POST", "/worklog/entries",
                         {"workDate": "2026-12-21", "title": "e2e 条目回落 " + code, "hours": 1})
        ack = self.api.request("POST", "/worklog/daily/generate",
                               {"date": "2026-12-21", "force": False})
        self.assertTrue(ack.get("sessionId"), ack)
        path = "/sessions/" + ack["sessionId"]
        self.addCleanup(self.api.request, "DELETE", path)
        detail = self.api.request("GET", path)
        self.assertEqual(str(node), detail.get("agentNodeId"),
                         "清除个人设置后须回落空间亲和节点")
        self.api.request("POST", path + "/finish")
        self._cap109_wait_status(ack["sessionId"], ("DONE", "TERMINATED"), timeout=30)

    def test_node_shell_command(self):
        project_id = self._cap104_project()
        _, suite = self._cap104_suite(project_id)
        code = "e2e-shell-" + uuid.uuid4().hex[:8]
        node = self._cap104_start_runner(code, go_chat=bool(os.environ.get("E2E_GO_RUNNER")), shell_exec=True)
        script = ("set -e\n"
                  f"export E2E_SHELL_VALUE='{code}'\n"
                  """echo "$E2E_SHELL_VALUE" | bash -c 'IFS= read -r line; echo "$line"' > proof.txt
bash -c 'IFS= read -r line < proof.txt; echo "$line"'
echo shell-stderr >&2""")
        case = self._cap104_approved_case(f"/test-suites/{suite['id']}", {
            "caseKey": code, "title": code, "type": "COMMAND",
            "executor": {"location": "NODE", "timeoutSec": 30},
            "command": {"command": script, "workingDir": "e2e-node-dir"},
            "assertions": [
                {"source": "EXIT_CODE", "op": "EQUALS", "expected": "0"},
                {"source": "STDOUT", "op": "CONTAINS", "expected": code},
                {"source": "STDERR", "op": "CONTAINS", "expected": "shell-stderr"},
            ],
        })
        plan, _ = self._cap104_plan(project_id, {
            "name": code, "failStrategy": "CONTINUE", "concurrency": 1,
            "items": [{"refType": "CASE", "refId": case["id"], "seq": 1, "enabled": True}],
        })
        run = self._cap104_wait_plan_run(self.api.request(
            "POST", f"/test-plans/{plan['id']}/run", {"mode": "MATRIX", "nodeIds": [node]})["id"])
        self.assertEqual("SUCCESS", run["status"], run)
        self.assertEqual("PASS", run["conclusion"], run)
        self.assertEqual(1, run["summary"]["casePassed"])
        child = self.api.request("GET", f"/test-runs/{run['children'][0]['id']}")
        self.assertEqual(0, child["results"][0]["exitCode"])
        self.assertTrue(all(a["pass"] for a in child["results"][0]["assertions"]))
        detail = next(n for n in self.api.request("GET", "/agent-nodes") if str(n["id"]) == node)
        proof = Path(detail["workDir"]) / "work" / "e2e-node-dir" / "proof.txt"
        self.assertEqual(code, proof.read_text(encoding="utf-8").strip())

    def test_verify_in_dev_runner(self):
        """CAP-73：真实 Spring 编排 + runner 克隆/构建/上传/下载/增量补丁。"""
        repo = self.workspace / ("verify-repo-" + uuid.uuid4().hex[:8])
        repo.mkdir()

        def git(*args):
            return subprocess.run(["git", *args], cwd=repo, check=True, capture_output=True,
                                  text=True, encoding="utf-8").stdout.strip()

        git("init", "--initial-branch=master")
        (repo / ".gitignore").write_text("output/\n", encoding="utf-8")
        (repo / "README.md").write_text("verify fixture\n", encoding="utf-8")
        git("add", ".")
        git("-c", "user.name=E2E", "-c", "user.email=e2e@example.invalid",
            "commit", "-m", "baseline")
        project = self.api.request("POST", "/projects", {
            "name": "e2e-verify-" + uuid.uuid4().hex[:8], "path": repo.as_posix(),
            "defaultBranch": "master", "tags": ["e2e"], "status": "ACTIVE",
            "verifyInDevEnabled": True, "verifyDailyQuota": 0})
        project_id = project["id"]
        self.addCleanup(self.api.request, "DELETE", "/projects/" + project_id)
        primary = next(r for r in self.api.request("GET", f"/projects/{project_id}/repos")
                       if r["primary"])
        self.api.request("PUT", f"/projects/{project_id}/repos/{primary['id']}", {
            "name": primary["name"], "path": primary["path"], "sourceType": primary["sourceType"],
            "remoteUrl": repo.resolve().as_uri(), "integrationId": primary["integrationId"],
            "defaultBranch": primary["defaultBranch"], "role": primary["role"],
            "primary": True, "sortOrder": primary["sortOrder"]})

        patch_dir = self.workspace / ("verify-patch-" + uuid.uuid4().hex[:8])
        patch_dir.mkdir()
        (patch_dir / "local.ini").write_text("keep\n", encoding="utf-8")
        environment = self.api.request("POST", f"/projects/{project_id}/environments", {
            "name": "TEST", "nodeIds": [], "variables": {}, "patchDir": str(patch_dir.resolve()),
            "patchPreHook": "echo pre > pre.marker", "patchPostHook": "echo post > post.marker"})
        self.addCleanup(self.api.request, "DELETE",
                        f"/projects/{project_id}/environments/{environment['id']}")
        requirement = self.api.request("POST", f"/projects/{project_id}/requirements", {
            "title": "e2e 开发中验证", "description": "真实 runner 全链",
            "verifyEnvironmentId": environment["id"]})
        requirement_id = requirement["id"]
        branch = "feature/req-" + requirement_id
        git("checkout", "-b", branch)
        (repo / "source.txt").write_text("source-change\n", encoding="utf-8")
        git("add", "source.txt")
        git("-c", "user.name=E2E", "-c", "user.email=e2e@example.invalid",
            "commit", "-m", "requirement change")
        commit = git("rev-parse", "HEAD")

        node = self._cap104_start_runner(
            "e2e-verify-" + uuid.uuid4().hex[:8], go_chat=bool(os.environ.get("E2E_GO_RUNNER")),
            shell_exec=True, exec_allowlist=("bash", "mkdir"))
        detail = next(n for n in self.api.request("GET", "/agent-nodes") if str(n["id"]) == node)
        self.assertGreaterEqual(detail["protocolVersion"], 22)
        self.api.request("PUT", f"/projects/{project_id}/environments/{environment['id']}", {
            "name": "TEST", "nodeIds": [node], "variables": {}, "patchDir": str(patch_dir.resolve()),
            "patchPreHook": "echo pre > pre.marker", "patchPostHook": "echo post > post.marker"})
        self.api.request("PUT", f"/projects/{project_id}/build-config", {
            "executor": "AGENT", "agentNodeId": node, "concurrencyLimit": 1, "outputDir": "output"})
        self.api.request("PUT", f"/projects/{project_id}/build-steps", [
            {"sortOrder": 1, "name": "prepare output", "command": "mkdir -p output",
             "workingDir": "", "location": "NODE"},
            {"sortOrder": 2, "name": "build artifact", "command": "echo built > output/app.txt",
             "workingDir": "", "location": "NODE"},
        ])

        def verify(note):
            created = self.api.request(
                "POST", f"/projects/{project_id}/requirements/{requirement_id}/verify?force=true",
                {"note": note})
            deadline = time.monotonic() + 240
            while True:
                run = self.api.request("GET", f"/verify/runs/{created['id']}")
                if run["status"] in ("SUCCESS", "FAILED"):
                    return run
                self.assertLess(time.monotonic(), deadline, f"verify run 未结束: {run}")
                time.sleep(1)

        first = verify("首次全量同步")
        self.assertEqual("SUCCESS", first["status"], first)
        self.assertIsNone(first["stage"], first)
        self.assertEqual("SKIPPED", first["pushStatus"], first)
        self.assertEqual(commit, first["commitSha"], first)
        self.assertEqual(node, str(first["buildNodeId"]), first)
        self.assertEqual(node, str(first["envNodeId"]), first)
        self.assertEqual(1, first["filesChanged"], first)
        for marker in ("[PUSHING]", "[BUILDING]", "[PATCHING]"):
            self.assertIn(marker, first["logsText"] or "")
        self.assertEqual("首次全量同步", first["note"])
        self.assertEqual("built", (patch_dir / "app.txt").read_text(encoding="utf-8").strip())
        self.assertEqual("keep", (patch_dir / "local.ini").read_text(encoding="utf-8").strip())
        self.assertEqual("pre", (patch_dir / "pre.marker").read_text(encoding="utf-8").strip())
        self.assertEqual("post", (patch_dir / "post.marker").read_text(encoding="utf-8").strip())
        self.assertFalse((patch_dir / "source.txt").exists(), "只部署 outputDir，不部署源码")

        # 同一 commit 强制重验：持久 verify clone 与环境 manifest 使补丁幂等。
        second = verify("幂等重验")
        self.assertEqual("SUCCESS", second["status"], second)
        self.assertEqual(0, second["filesChanged"], second)
        self.assertEqual("built", (patch_dir / "app.txt").read_text(encoding="utf-8").strip())
        self.assertEqual("keep", (patch_dir / "local.ini").read_text(encoding="utf-8").strip())
        runs = self.api.request(
            "GET", f"/projects/{project_id}/requirements/{requirement_id}/verify-runs")
        self.assertEqual([second["id"], first["id"]], [r["id"] for r in runs[:2]])


    def test_case_version_review_run_and_evidence(self):
        from support import Api
        project_id = self._cap104_project()
        module, suite = self._cap104_suite(project_id)
        suite_path = "/test-suites/" + str(suite["id"])

        updated = self.api.request("PUT", "/test-modules/" + str(module["id"]), {
            "name": module["name"] + "-upd", "description": "updated", "tags": "e2e2",
            "owner": "qa", "sortNo": 2})
        self.assertEqual(module["name"] + "-upd", updated["name"])
        self.assertIn(module["id"], [m["id"] for m in
                                     self.api.request("GET", f"/projects/{project_id}/test-modules")])

        meta = self.api.request("PUT", suite_path, {
            "moduleId": module["id"], "owner": "qa", "tags": "api,smoke"})
        self.assertEqual("qa", meta["owner"])
        self.assertEqual(module["id"], meta["moduleId"])
        self.assertEqual("APPROVED", self.api.request(
            "POST", suite_path + "/review", {"reviewStatus": "APPROVED", "note": "e2e"})["reviewStatus"])

        case_key = "health-" + uuid.uuid4().hex[:8]
        saved = self.api.request("POST", suite_path + "/test-cases", {
            "changeNote": "initial", "spec": self._cap104_http_spec(case_key)})
        case = saved["testCase"]
        self.addCleanup(self.api.request, "DELETE", "/test-cases/" + str(case["id"]))
        self.assertEqual(case_key, case["caseKey"])
        self.assertEqual(1, case["caseVersion"])
        self.assertEqual("DRAFT", case["reviewStatus"])
        self.assertEqual("HTTP", case["type"])
        self.assertEqual([], saved["duplicates"])

        duplicate = self.api.request("POST", suite_path + "/test-cases", {
            "changeNote": "same shape", "spec": self._cap104_http_spec(case_key + "-dup")})
        self.addCleanup(self.api.request, "DELETE", "/test-cases/" + str(duplicate["testCase"]["id"]))
        self.assertIn(case["id"], [c["id"] for c in duplicate["duplicates"]])

        self.api.request("POST", suite_path + "/test-cases",
                         {"changeNote": "bad", "spec": {"title": "", "type": "HTTP"}}, expected=400)
        listed = self.api.request("GET", f"/test-cases?projectId={project_id}"
                                         f"&moduleId={module['id']}&type=HTTP&reviewStatus=DRAFT")
        self.assertIn(case["id"], [c["id"] for c in listed])

        reviewed = self.api.request("POST", f"/test-cases/{case['id']}/review",
                                    {"reviewStatus": "APPROVED", "note": "e2e approve"})
        self.assertEqual("APPROVED", reviewed["reviewStatus"])
        versions = self.api.request("GET", f"/test-cases/{case['id']}/versions")
        self.assertEqual("APPROVED", versions[0]["reviewStatus"])
        self.assertEqual("e2e approve", versions[0]["changeNote"])

        environment = self.api.request("POST", f"/projects/{project_id}/environments", {
            "name": "TEST", "nodeIds": [], "variables": {"baseUrl": self.api.base},
            "productVersion": "1.0.0",
            "precheckJson": json.dumps({"config": {"expectedVersion": "1.0.0"}})})
        self.addCleanup(self.api.request, "DELETE",
                        f"/projects/{project_id}/environments/{environment['id']}")

        username = "e2e-cap104-" + uuid.uuid4().hex[:10]
        password = "e2e-" + uuid.uuid4().hex
        self.api.request("POST", "/auth/users",
                         {"username": username, "password": password, "role": "VIEWER"})
        self.addCleanup(self._ensure_user_absent, username)
        viewer = Api(self.api.base)
        viewer.login(username, password)
        viewer.request("GET", f"/test-cases?projectId={project_id}")
        viewer.request("POST", suite_path + "/test-cases",
                       {"changeNote": "x", "spec": self._cap104_http_spec("denied-key")}, expected=403)
        viewer.request("PUT", suite_path, {"owner": "denied"}, expected=403)
        viewer.request("POST", f"/test-cases/{case['id']}/review",
                       {"reviewStatus": "APPROVED"}, expected=403)
        viewer.request("POST", f"/test-cases/{case['id']}/run", {}, expected=403)
        viewer.request("POST", f"/projects/{project_id}/environments/{environment['id']}/precheck",
                       expected=403)

        precheck = self.api.request(
            "POST", f"/projects/{project_id}/environments/{environment['id']}/precheck")
        self.assertTrue(precheck["passed"])
        names = {item["name"] for item in precheck["items"]}
        self.assertIn("HTTP", names)
        self.assertIn("VERSION_MATCH", names)

        created = self.api.request("POST", f"/test-cases/{case['id']}/run",
                                   {"environmentId": environment["id"]})
        self.addCleanup(self.api.request, "DELETE", "/test-runs/" + str(created["id"]))
        run = self._cap104_wait_run(created["id"])
        self.assertEqual("SUCCESS", run["status"])
        self.assertEqual("CASE", run["runScope"])
        self.assertEqual("PASS", run["conclusion"])
        self.assertEqual(1, len(run["results"]))
        result = run["results"][0]
        self.assertEqual("pass", result["status"])
        self.assertTrue(result["assertions"])
        self.assertTrue(all(a["pass"] for a in result["assertions"]))

        evidence = self.api.request("GET", f"/test-runs/{run['id']}/evidence")
        self.assertTrue({"QUEUE_LOG", "STDOUT", "RESULT_JSON"} <= {e["kind"] for e in evidence})
        self.assertEqual(list(range(1, len(evidence) + 1)), [e["seqNo"] for e in evidence])
        verified = self.api.request("GET", f"/test-runs/{run['id']}/evidence/verify")
        self.assertTrue(verified["valid"])
        self.assertEqual(len(evidence), verified["count"])
        self.assertTrue(self.api.download(f"/test-evidence/{evidence[0]['id']}/download"))

        reviewed_result = self.api.request(
            "PUT", f"/test-runs/{run['id']}/results/{result['id']}/review",
            {"review": "CONFIRMED", "note": "e2e confirm"})
        self.assertEqual("CONFIRMED", reviewed_result["manualReview"])
        report = self.api.request("GET", f"/test-runs/{run['id']}/report.json")
        self.assertEqual(run["id"], report["run"]["runId"])
        self.assertEqual("PASS", report["run"]["conclusion"])
        self.assertEqual(1, len(report["results"]))

        # CAP-10 旧链路不被 CAP-104 改动破坏：无 spec 的 legacy 套件仍可整体保存并运行
        legacy_suite = self.api.request("POST", f"/projects/{project_id}/test-suites", {
            "name": "e2e-legacy-" + uuid.uuid4().hex[:8], "kind": "api"})
        legacy_path = "/test-suites/" + str(legacy_suite["id"])
        self.addCleanup(self.api.request, "DELETE", legacy_path)
        self.api.request("PUT", legacy_path + "/cases", [{
            "name": "legacy health", "kind": "http", "method": "GET", "path": "/health",
            "expected": {"status": 200, "contains": "UP"}, "enabled": True}])
        legacy_created = self.api.request("POST", "/tests/runs", {
            "projectId": project_id, "suiteIds": [legacy_suite["id"]], "baseUrl": self.api.base})
        self.addCleanup(self.api.request, "DELETE", "/test-runs/" + str(legacy_created["id"]))
        legacy_run = self._cap104_wait_run(legacy_created["id"])
        self.assertEqual("SUCCESS", legacy_run["status"])
        self.assertEqual("pass", legacy_run["results"][0]["status"])
        self.assertEqual("legacy health", legacy_run["results"][0]["name"])

    def test_test_asset_review_gate_and_deletion(self):
        project_id = self._cap104_project()
        module, suite = self._cap104_suite(project_id)

        self.api.request("POST", f"/projects/{project_id}/test-assets/git", {
            "name": "e2e-git-asset", "repoUrl": "https://example.com/e2e.git",
            "branch": "main", "commitHash": "not-a-hash"}, expected=400)

        buffer = io.BytesIO()
        with zipfile.ZipFile(buffer, "w") as archive:
            archive.writestr("spec/health.json", "{}")
            archive.writestr("cases/health.md", "# health")
        asset = self.api.upload(f"/projects/{project_id}/test-assets/upload", "asset.zip",
                                buffer.getvalue(),
                                {"name": "e2e-asset-" + uuid.uuid4().hex[:8], "note": "e2e"})
        asset_path = "/test-assets/" + str(asset["id"])
        state = {"deleted": False}

        def detach_and_delete():
            if state["deleted"]:
                return
            self.api.request("PUT", "/test-suites/" + str(suite["id"]), {
                "moduleId": module["id"], "owner": "e2e", "tags": "api", "sourceAssetId": None})
            self.api.request("DELETE", asset_path)

        self.addCleanup(detach_and_delete)
        self.assertEqual("ZIP", asset["kind"])
        self.assertEqual(2, asset["fileCount"])
        self.assertEqual("DRAFT", asset["reviewStatus"])

        suite_body = {"moduleId": module["id"], "owner": "e2e", "tags": "api",
                      "sourceAssetId": asset["id"]}
        self.api.request("PUT", "/test-suites/" + str(suite["id"]), suite_body, expected=409)
        self.api.request("POST", asset_path + "/review", {"reviewStatus": "APPROVED", "note": "e2e"})
        approved = self.api.request("GET", f"/projects/{project_id}/test-assets?reviewStatus=APPROVED")
        self.assertIn(asset["id"], [a["id"] for a in approved])
        self.assertEqual(asset["id"], self.api.request(
            "PUT", "/test-suites/" + str(suite["id"]), suite_body)["sourceAssetId"])
        self.api.request("DELETE", asset_path, expected=409)

        self.api.request("PUT", "/test-suites/" + str(suite["id"]), {
            "moduleId": module["id"], "owner": "e2e", "tags": "api", "sourceAssetId": None})
        self.api.request("DELETE", asset_path)
        state["deleted"] = True
        self.assertNotIn(asset["id"], [a["id"] for a in
                                       self.api.request("GET", f"/projects/{project_id}/test-assets")])

    def test_plan_orchestration_baseline_stats_and_evidence(self):
        from support import Api
        project_id = self._cap104_project()
        module, suite = self._cap104_suite(project_id)
        suite_path = "/test-suites/" + str(suite["id"])
        pass_case = self._cap104_approved_case(
            suite_path, self._cap104_http_spec("e2e-pass-" + uuid.uuid4().hex[:8]))
        fail_case = self._cap104_approved_case(
            suite_path, self._cap104_http_spec("e2e-fail-" + uuid.uuid4().hex[:8],
                                               expected_status="500"))
        environment = self._cap104_environment(project_id)
        secret = "e2e-secret-" + uuid.uuid4().hex
        plan, plan_state = self._cap104_plan(project_id, {
            "name": "e2e-plan-" + uuid.uuid4().hex[:8], "description": "e2e orchestration",
            "failStrategy": "CONTINUE", "concurrency": 1,
            "parameters": {"apiToken": secret, "visibleParam": "alpha"},
            "items": [{"refType": "SUITE", "refId": suite["id"], "seq": 1, "enabled": True}]})
        self.assertEqual(1, plan["planVersion"])
        self.assertEqual("******", plan["parameters"]["apiToken"])
        self.assertEqual("alpha", plan["parameters"]["visibleParam"])

        first = self._cap104_wait_plan_run(self.api.request(
            "POST", f"/test-plans/{plan['id']}/run", {"environmentId": environment["id"]})["id"])
        self.assertEqual("FAILED", first["status"])
        self.assertEqual("PARTIAL", first["conclusion"])
        self.assertEqual(1, first["summary"]["items"])
        self.assertEqual(2, first["summary"]["total"])
        self.assertEqual(1, first["summary"]["casePassed"])
        self.assertEqual(1, first["summary"]["caseFailed"])
        self.assertEqual(50.0, first["summary"]["passRate"])
        self.assertEqual(1, len(first["children"]))
        first_cases = self.api.request("GET", f"/test-plan-runs/{first['id']}/cases")
        self.assertEqual(2, len(first_cases))
        self.assertEqual({"pass", "fail"}, {c["status"] for c in first_cases})
        report = self.api.request("GET", f"/test-plan-runs/{first['id']}/report.json")
        self.assertEqual(first["id"], report["planRun"]["id"])
        self.assertEqual(2, len(report["cases"]))
        self.assertNotIn(secret, json.dumps(report, ensure_ascii=False))

        # 方案更新：视图回传掩码，服务端按旧值还原；直接提交掩码（无旧值）必须拒绝
        current = self.api.request("GET", f"/test-plans/{plan['id']}")
        updated = self.api.request("PUT", f"/test-plans/{plan['id']}", {
            "name": current["name"] + "-v2", "description": "updated",
            "environmentId": current["environmentId"],
            "failStrategy": current["failStrategy"], "concurrency": current["concurrency"],
            "parameters": current["parameters"], "requirementId": current["requirementId"],
            "isTemplate": current["isTemplate"],
            "items": [{"refType": "SUITE", "refId": suite["id"], "seq": 1, "enabled": True}]})
        self.assertEqual(2, updated["planVersion"])
        self.assertEqual("******", updated["parameters"]["apiToken"])
        self.assertEqual("alpha", updated["parameters"]["visibleParam"])
        self.api.request("POST", f"/projects/{project_id}/test-plans", {
            "name": "e2e-masked-" + uuid.uuid4().hex[:8],
            "parameters": {"apiToken": "******"},
            "items": [{"refType": "CASE", "refId": pass_case["id"], "seq": 1}]}, expected=400)

        copied, copied_state = self._cap104_copy_plan(plan["id"])
        self.assertEqual(updated["name"] + " 副本", copied["name"])
        self.assertEqual(1, copied["planVersion"])
        self.assertEqual("******", copied["parameters"]["apiToken"])
        copied_current = self.api.request("GET", f"/test-plans/{copied['id']}")
        copied_updated = self.api.request("PUT", f"/test-plans/{copied['id']}", {
            "name": copied_current["name"], "parameters": copied_current["parameters"],
            "failStrategy": copied_current["failStrategy"],
            "concurrency": copied_current["concurrency"],
            "items": [{"refType": "SUITE", "refId": suite["id"], "seq": 1}]})
        self.assertEqual("******", copied_updated["parameters"]["apiToken"])
        self._cap104_delete_plan(copied["id"], copied_state)

        template, template_state = self._cap104_plan(project_id, {
            "name": "e2e-template-" + uuid.uuid4().hex[:8], "isTemplate": True,
            "items": [{"refType": "SUITE", "refId": suite["id"], "seq": 1, "enabled": True}]})
        self.api.request("POST", f"/test-plans/{template['id']}/run", {}, expected=409)
        templates = self.api.request(
            "GET", f"/projects/{project_id}/test-plans?templateOnly=true")
        self.assertIn(template["id"], [p["id"] for p in templates])
        template_copy, template_copy_state = self._cap104_copy_plan(template["id"])
        self.assertFalse(template_copy["isTemplate"])
        self._cap104_delete_plan(template_copy["id"], template_copy_state)
        self._cap104_delete_plan(template["id"], template_state)

        rerun = self._cap104_wait_plan_run(self.api.request(
            "POST", f"/test-plan-runs/{first['id']}/rerun", {})["id"])
        self.assertEqual(first["planName"], rerun["planName"])
        self.assertEqual(1, rerun["planVersion"])
        self.assertEqual("PARTIAL", rerun["conclusion"])
        history = self.api.request(
            "GET", f"/test-plan-runs?projectId={project_id}&planId={plan['id']}")
        self.assertEqual({first["id"], rerun["id"]}, {r["id"] for r in history})

        baseline, baseline_state = self._cap104_baseline(
            rerun["id"], "e2e-baseline-" + uuid.uuid4().hex[:8])
        self.assertEqual(2, baseline["caseCount"])
        comparison = self.api.request(
            "GET", f"/test-baselines/{baseline['id']}/compare?planRunId={rerun['id']}")
        self.assertEqual(1, len(comparison["persistentFailures"]))
        self.assertEqual(0, len(comparison["newFailures"]))
        self.assertEqual(0, len(comparison["fixed"]))
        self.assertEqual(0.0, comparison["passRateDelta"])
        baselines = self.api.request(
            "GET", f"/projects/{project_id}/test-baselines?planId={plan['id']}")
        self.assertIn(baseline["id"], [b["id"] for b in baselines])
        self.api.request("DELETE", f"/test-baselines/{baseline['id']}")
        baseline_state["deleted"] = True
        self.api.request("GET", f"/test-baselines/{baseline['id']}", expected=404)

        stats = self.api.request(
            "GET", f"/projects/{project_id}/test-stats?days=7&granularity=DAY&planId={plan['id']}")
        overview = stats["overview"]
        self.assertEqual(2, overview["runs"])
        self.assertEqual(4, overview["cases"])
        self.assertEqual(2, overview["passed"])
        self.assertEqual(2, overview["failed"])
        self.assertEqual(50.0, overview["passRate"])
        self.assertEqual(1, len(stats["topFailures"]))
        self.assertEqual(fail_case["id"], stats["topFailures"][0]["caseId"])
        self.assertEqual(2, stats["topFailures"][0]["failures"])

        entries = self._cap104_zip_entries(
            self.api.download(f"/test-plan-runs/{first['id']}/evidence.zip"))
        manifest = json.loads(entries["manifest.json"])
        self.assertEqual("PLAN_RUN", manifest["scope"])
        self.assertEqual(1, len(manifest["children"]))
        self.assertTrue(all(chain["valid"] for chain in manifest["chains"]))
        self.assertEqual("******", manifest["planSnapshot"]["parameters"]["apiToken"])
        self.assertIn("redaction", manifest)
        self.assertIn("report.md", entries)
        self.assertIn("report.json", entries)
        self.assertTrue(any(name.startswith("children/") and name.endswith("/report.md")
                            for name in entries))
        self.assertTrue(any(name.startswith("evidence/run-") for name in entries))
        for name, content in entries.items():
            self.assertNotIn(secret.encode(), content, f"secret leaked in evidence zip entry {name}")
        exported = json.loads(entries["report.json"])
        self.assertNotIn(secret, json.dumps(exported, ensure_ascii=False))

        with self.subTest("evidence export permission"):
            code = "E2E_" + uuid.uuid4().hex[:8].upper()
            username = "e2e-zip-" + uuid.uuid4().hex[:10]
            password = "e2e-" + uuid.uuid4().hex
            self.api.request("POST", "/auth/roles",
                             {"code": code.lower(), "name": "E2E 证据导出", "baseRole": "DEVELOPER"})
            self.addCleanup(self._ensure_role_absent, code)
            self.api.request("POST", "/auth/users",
                             {"username": username, "password": password, "role": code})
            self.addCleanup(self._ensure_user_absent, username)
            self.api.request("PUT", "/auth/menus/grants",
                             {"role": code, "menuKeys": ["project.tests"]})
            restricted = Api(self.api.base)
            restricted.login(username, password)
            restricted.download(f"/test-plan-runs/{first['id']}/evidence.zip", expected=403)
            self.assertTrue(self.api.download(f"/test-plan-runs/{first['id']}/evidence.zip"))

        self._cap104_delete_plan(plan["id"], plan_state)
        self.api.request("GET", f"/test-plans/{plan['id']}", expected=404)

    def test_distributed_matrix_and_shard(self):
        project_id = self._cap104_project()
        module, suite = self._cap104_suite(project_id)
        suite_path = "/test-suites/" + str(suite["id"])
        even_keys, odd_keys = [], []
        index = 0
        while len(even_keys) < 2 or len(odd_keys) < 2:
            key = "e2e-shard-" + str(index)
            bucket = even_keys if self._cap104_java_hash(key) & 1 == 0 else odd_keys
            if len(bucket) < 2:
                bucket.append(key)
            index += 1
            self.assertLess(index, 1000, "unable to pick shard keys")
        keys = even_keys + odd_keys
        for key in keys:
            self._cap104_approved_case(suite_path, self._cap104_http_spec(key))

        node_a = self._cap104_start_runner("e2e-runner-a-" + uuid.uuid4().hex[:8])
        node_b = self._cap104_start_runner("e2e-runner-b-" + uuid.uuid4().hex[:8])
        plan, _ = self._cap104_plan(project_id, {
            "name": "e2e-distributed-" + uuid.uuid4().hex[:8],
            "failStrategy": "CONTINUE", "concurrency": 2,
            "items": [{"refType": "SUITE", "refId": suite["id"], "seq": 1, "enabled": True}]})

        matrix = self._cap104_wait_plan_run(self.api.request("POST", f"/test-plans/{plan['id']}/run", {
            "mode": "MATRIX", "nodeIds": [node_a, node_b], "baseUrl": self.api.base})["id"])
        self.assertEqual("SUCCESS", matrix["status"])
        self.assertEqual("PASS", matrix["conclusion"])
        self.assertEqual(2, matrix["summary"]["items"])
        self.assertEqual(8, matrix["summary"]["total"])
        self.assertEqual(8, matrix["summary"]["casePassed"])
        self.assertEqual(100.0, matrix["summary"]["passRate"])
        self.assertEqual(2, len(matrix["children"]))
        self.assertEqual({node_a, node_b},
                         {str(child["agentNodeId"]) for child in matrix["children"]})
        matrix_cases = self.api.request("GET", f"/test-plan-runs/{matrix['id']}/cases")
        self.assertEqual(8, len(matrix_cases))
        for node_id in (node_a, node_b):
            mine = [c for c in matrix_cases if c["nodeId"] == node_id]
            self.assertEqual(4, len(mine))
            self.assertEqual(set(keys), {c["caseKey"] for c in mine})
            self.assertTrue(all(c["status"] == "pass" for c in mine))
            self.assertEqual({node_id}, {c["shardKey"] for c in mine})

        shard = self._cap104_wait_plan_run(self.api.request("POST", f"/test-plans/{plan['id']}/run", {
            "mode": "SHARD", "nodeIds": [node_a, node_b], "baseUrl": self.api.base})["id"])
        self.assertEqual("SUCCESS", shard["status"])
        self.assertEqual("PASS", shard["conclusion"])
        self.assertEqual(2, shard["summary"]["items"])
        self.assertEqual(4, shard["summary"]["total"])
        self.assertEqual(4, shard["summary"]["casePassed"])
        self.assertEqual(2, len(shard["children"]))
        self.assertEqual([2, 2], sorted(child["summary"]["total"] for child in shard["children"]))
        shard_cases = self.api.request("GET", f"/test-plan-runs/{shard['id']}/cases")
        self.assertEqual(4, len(shard_cases))
        for node_id, expected in ((node_a, set(even_keys)), (node_b, set(odd_keys))):
            mine = [c for c in shard_cases if c["nodeId"] == node_id]
            self.assertEqual(2, len(mine))
            self.assertEqual(expected, {c["caseKey"] for c in mine})
            self.assertEqual({node_id}, {c["shardKey"] for c in mine})
            self.assertTrue(all(c["status"] == "pass" for c in mine))

        self.api.request("POST", f"/test-plans/{plan['id']}/run",
                         {"mode": "SEQUENTIAL", "nodeIds": [node_a]}, expected=400)
        self.api.request("POST", f"/test-plans/{plan['id']}/run", {
            "mode": "MATRIX", "nodeIds": ["e2e-missing-" + uuid.uuid4().hex]}, expected=400)
        self.api.request("POST", f"/test-plans/{plan['id']}/run", {
            "mode": "MATRIX", "labels": ["e2e-missing-" + uuid.uuid4().hex]}, expected=400)

    def test_runner_partial_failure_and_program_case(self):
        project_id = self._cap104_project()
        module, suite = self._cap104_suite(project_id)
        suite_path = "/test-suites/" + str(suite["id"])
        keys = ["e2e-blocked-" + uuid.uuid4().hex[:8] for _ in range(4)]
        for key in keys:
            self._cap104_approved_case(suite_path, self._cap104_http_spec(key))

        online = self._cap104_start_runner("e2e-runner-online-" + uuid.uuid4().hex[:8])
        offline = self._cap104_create_node("e2e-runner-offline-" + uuid.uuid4().hex[:8])
        environment = self._cap104_environment(project_id, [online, offline])
        plan, _ = self._cap104_plan(project_id, {
            "name": "e2e-partial-" + uuid.uuid4().hex[:8],
            "failStrategy": "CONTINUE", "concurrency": 2,
            "items": [{"refType": "SUITE", "refId": suite["id"], "seq": 1, "enabled": True}]})
        partial = self._cap104_wait_plan_run(self.api.request("POST", f"/test-plans/{plan['id']}/run", {
            "mode": "MATRIX", "nodeIds": [online, offline],
            "environmentId": environment["id"]})["id"])
        self.assertEqual("FAILED", partial["status"])
        self.assertEqual("PARTIAL", partial["conclusion"])
        self.assertEqual(2, partial["summary"]["items"])
        self.assertEqual(1, partial["summary"]["passed"])
        self.assertEqual(1, partial["summary"]["blocked"])
        self.assertEqual(8, partial["summary"]["total"])
        self.assertEqual(4, partial["summary"]["casePassed"])
        self.assertEqual(4, partial["summary"]["caseBlocked"])
        self.assertEqual(0, partial["summary"]["caseFailed"])
        self.assertEqual(100.0, partial["summary"]["passRate"])
        self.assertEqual(1, len(partial["children"]))
        self.assertEqual(online, str(partial["children"][0]["agentNodeId"]))
        items = {str(item["shardKey"]): item for item in partial["items"]}
        self.assertEqual("PASS", items[online]["status"])
        self.assertEqual("BLOCKED", items[offline]["status"])
        self.assertEqual(4, items[offline]["blocked"])

        secret = "e2e-secret-" + uuid.uuid4().hex
        asset = self.api.upload(
            f"/projects/{project_id}/test-assets/upload", "e2e-program.zip",
            self._cap104_program_zip(),
            {"name": "e2e-program-" + uuid.uuid4().hex[:8], "note": "e2e", "assetRole": "PROGRAM"})
        asset_id = asset["id"]
        asset_state = {"deleted": False}

        def delete_asset():
            if not asset_state["deleted"]:
                self.api.request("DELETE", f"/test-assets/{asset_id}")
                asset_state["deleted"] = True

        self.addCleanup(delete_asset)
        self.assertEqual("PROGRAM", asset["assetRole"])
        self.assertEqual("DRAFT", asset["reviewStatus"])
        self.assertEqual("ZIP", asset["kind"])
        manifest_text = self.api.download(f"/test-assets/{asset_id}/manifest")
        self.assertIn(b"e2e-program", manifest_text)
        program_key = "e2e-program-" + uuid.uuid4().hex[:8]
        program_spec = self._cap104_program_spec(program_key, asset_id)
        self.api.request("POST", suite_path + "/test-cases",
                         {"changeNote": "e2e", "spec": program_spec}, expected=409)
        self.api.request("POST", f"/test-assets/{asset_id}/review",
                         {"reviewStatus": "APPROVED", "note": "e2e approve"})
        program_case = self._cap104_approved_case(suite_path, program_spec)

        program_plan, _ = self._cap104_plan(project_id, {
            "name": "e2e-program-plan-" + uuid.uuid4().hex[:8],
            "failStrategy": "CONTINUE", "concurrency": 1,
            "parameters": {"apiToken": secret, "visibleParam": "e2e"},
            "items": [{"refType": "CASE", "refId": program_case["id"], "seq": 1, "enabled": True}]})
        program_run = self._cap104_wait_plan_run(self.api.request(
            "POST", f"/test-plans/{program_plan['id']}/run",
            {"mode": "MATRIX", "nodeIds": [online]})["id"])
        self.assertEqual("SUCCESS", program_run["status"])
        self.assertEqual("PASS", program_run["conclusion"])
        self.assertEqual(1, program_run["summary"]["total"])
        self.assertEqual(1, program_run["summary"]["casePassed"])
        self.assertEqual(100.0, program_run["summary"]["passRate"])
        self.assertEqual(1, len(program_run["children"]))
        child_id = program_run["children"][0]["id"]
        child = self.api.request("GET", f"/test-runs/{child_id}")
        result = child["results"][0]
        self.assertEqual("pass", result["status"])
        program = result["program"]
        self.assertEqual("pass", program["status"])
        self.assertEqual({"checked": 2}, program["metrics"])
        self.assertEqual(1, len(program["artifacts"]))
        self.assertEqual("report.txt", program["artifacts"][0]["path"])
        self.assertEqual(11, program["artifacts"][0]["sizeBytes"])
        self.assertTrue(all(a["pass"] for a in result["assertions"]))
        self.assertTrue(any(a["source"] == "CUSTOM" and a["selector"] == "input-filtered"
                            for a in result["assertions"]))

        evidence = self.api.request("GET", f"/test-runs/{child_id}/evidence")
        kinds = {e["kind"] for e in evidence}
        self.assertLessEqual({"PROGRAM_MANIFEST", "INPUT_JSON", "RESULT_JSON", "STDOUT",
                              "ARTIFACT", "PROGRAM_SUMMARY"}, kinds)
        self.assertEqual(list(range(1, len(evidence) + 1)), [e["seqNo"] for e in evidence])
        verified = self.api.request("GET", f"/test-runs/{child_id}/evidence/verify")
        self.assertTrue(verified["valid"])
        self.assertEqual(len(evidence), verified["count"])
        input_evidence = next(e for e in evidence if e["kind"] == "INPUT_JSON")
        input_text = self.api.download(
            f"/test-evidence/{input_evidence['id']}/download").decode("utf-8")
        self.assertNotIn("apiToken", input_text)
        self.assertIn('"visibleParam":"e2e"', input_text)
        artifact_evidence = next(e for e in evidence if e["kind"] == "ARTIFACT")
        self.assertEqual(b"artifact-ok",
                         self.api.download(f"/test-evidence/{artifact_evidence['id']}/download"))
        for entry in evidence:
            self.assertNotIn(secret.encode(),
                             self.api.download(f"/test-evidence/{entry['id']}/download"),
                             f"secret leaked in evidence {entry['kind']}")

        entries = self._cap104_zip_entries(
            self.api.download(f"/test-plan-runs/{program_run['id']}/evidence.zip"))
        self.assertEqual("PLAN_RUN", json.loads(entries["manifest.json"])["scope"])
        for name, content in entries.items():
            self.assertNotIn(secret.encode(), content, f"secret leaked in evidence zip entry {name}")

        self.api.request("DELETE", f"/test-assets/{asset_id}", expected=409)

    def test_requirement_ai_expand(self):
        # CAP-105：关键点 → one-shot 同步扩展。fake runner 作平台默认节点；one-shot 的唯一产出
        # 通道是 EOF 时的 result 帧，fake 用 __FAKE_EOF_RESULT__ 指令行产出契约 JSON。
        path = self.workspace / ("project-" + uuid.uuid4().hex)
        path.mkdir()
        subprocess.run(["git", "init", "--initial-branch=master", str(path)],
                       check=True, capture_output=True)
        project = self.api.request("POST", "/projects", {
            "name": "e2e-ai-expand", "path": path.as_posix(), "defaultBranch": "master",
            "tags": ["e2e"], "description": "temporary fixture", "status": "ACTIVE"})
        project_id = project["id"]
        self.addCleanup(self.api.request, "DELETE", "/projects/" + project_id)

        node_id = self._cap104_start_runner("e2e-expand-" + uuid.uuid4().hex[:8])
        self.api.request("POST", f"/agent-nodes/{node_id}/default")
        self.addCleanup(self.api.request, "POST", f"/agent-nodes/{node_id}/unset-default")

        canned = {"title": "用户登录支持扫码", "type": "FEATURE",
                  "description": "## 背景与目标\n扫码登录。\n\n## 需求描述\n- pc 端\n\n## 验收标准\n- 可扫码"}
        directive = "__FAKE_EOF_RESULT__=" + json.dumps(canned, ensure_ascii=False)
        resp = self.api.request("POST", f"/projects/{project_id}/requirements/ai-expand",
                                {"points": "做一个扫码登录\n" + directive,
                                 "title": "旧标题", "description": "旧描述"})
        self.assertEqual(canned["title"], resp["title"])
        self.assertEqual(canned["type"], resp["type"])
        self.assertEqual(canned["description"], resp["description"])
        self.assertTrue(resp["sessionId"])
        # 执行痕迹可回溯：one-shot 会话在会话域里查得到
        session = self.api.request("GET", "/sessions/" + resp["sessionId"])
        self.assertEqual(resp["sessionId"], session["id"])

        self.api.request("POST", f"/projects/{project_id}/requirements/ai-expand",
                         {"points": "   "}, expected=400)
        self.api.request("POST", "/projects/ghost-nope/requirements/ai-expand",
                         {"points": "x"}, expected=404)

    def test_chat_first_message_images(self):
        # CAP-32 FR-10：问答首条消息带图——launch 帧无图片通道，后端先解析附件（失败即创建
        # 失败）、以空 taskSpec launch、首条经 input 帧下发（runner 启动窗口缓冲 stdin 保序，
        # 图文合成同一条 user message）；fake runner 回显正文即证明 input 帧到达。
        png = base64.b64decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==")
        # CAP-68：与 NewChatDraft 网页上传调用一致，固定携带 chat-upload 来源标签。
        att = self.api.upload("/attachments", "e2e-first-image.png", png,
                              content_type="image/png",
                              fields={"scope": "PRIVATE", "tags": "chat-upload"})
        self.assertTrue(att["image"], "png 应识别为图片附件")
        self.addCleanup(self.api.request, "DELETE", "/attachments/" + att["attachmentId"])
        attachment_id = att["attachmentId"]
        detail = self.api.request("GET", "/attachments/" + attachment_id)
        tags = [tag.strip() for tag in (detail.get("tags") or "").split(",") if tag.strip()]
        self.assertIn("chat-upload", tags)
        chat_tagged = self.api.request("GET", "/attachments?tag=chat-upload")
        self.assertIn(attachment_id, {item["attachmentId"] for item in chat_tagged})
        session_tagged = self.api.request("GET", "/attachments?tag=session-upload")
        self.assertNotIn(attachment_id, {item["attachmentId"] for item in session_tagged})
        ref = {"attachmentId": attachment_id, "name": "e2e-first-image.png",
               "contentType": "image/png"}

        go_chat = bool(os.environ.get("E2E_GO_RUNNER"))
        node_id = self._cap104_start_runner("e2e-chatimg-" + uuid.uuid4().hex[:8], go_chat=go_chat)

        # MODEL 执行体带图 → 400（不静默丢图；拒绝先于端点解析，无需登记端点）
        self.api.request("POST", "/chats",
                         {"message": "x", "executor": "MODEL", "images": [ref]}, expected=400)

        chat = self.api.request("POST", "/chats", {
            "message": "首条带图提问", "agentNodeId": node_id, "images": [ref]})
        chat_id = chat["id"]

        def cleanup_chat():
            for method, path in (("POST", f"/chats/{chat_id}/kill"),
                                 ("DELETE", f"/chats/{chat_id}")):
                try:
                    self.api.request(method, path)
                except AssertionError:
                    pass  # 已终态/已删：清理尽力而为
        self.addCleanup(cleanup_chat)

        expected_echo = "image:,text:首条带图提问" if go_chat else "收到：首条带图提问"
        deadline = time.monotonic() + 60
        while True:
            events = self.api.request("GET", f"/chats/{chat_id}/events?afterSeq=-1")
            seen_user = any(
                ev["type"] == "user" and ev.get("content") == "首条带图提问"
                and any(a.get("attachmentId") == att["attachmentId"]
                        for a in (ev.get("payload") or {}).get("attachments") or [])
                for ev in events)
            seen_echo = any(expected_echo in (ev.get("content") or "") for ev in events)
            if seen_user and seen_echo:
                break
            self.assertLess(time.monotonic(), deadline,
                            "首条带图：user 事件附件引用 / fake 回显 60s 内未出现")
            time.sleep(1)

    def test_chat_scenario_context(self):
        code = "e2e-context-" + uuid.uuid4().hex[:8]
        marker = "场景背景校验 " + code
        scenario = self.api.request("POST", "/scenarios", {
            "code": code, "name": code, "enabled": True, "extraContextMd": marker})
        self.addCleanup(self.api.request, "DELETE", f"/scenarios/{scenario['id']}")
        node_id = self._cap104_start_runner(code, go_chat=bool(os.environ.get("E2E_GO_RUNNER")))
        chat = self.api.request("POST", "/chats", {
            "message": "e2e-场景问答", "agentNodeId": node_id, "scenarioCode": code})
        chat_id = chat["id"]
        self.addCleanup(self.api.request, "DELETE", f"/chats/{chat_id}")

        manifest = self.api.request("GET", f"/chats/{chat_id}/context")
        self.assertEqual(manifest["scenarioCode"], code)
        deadline = time.monotonic() + 30
        while True:
            for injection in self.workspace.glob(f"runner-*/workspaces/_chat/{chat_id}/CLAUDE.local.md"):
                if marker in injection.read_text(encoding="utf-8"):
                    return
            self.assertLess(time.monotonic(), deadline, "runner 未将场景背景物化到问答工作区")
            time.sleep(0.2)

    def test_session_mapped_workspace(self):
        project_id = self._cap104_project()
        marker = "映射工作区 " + uuid.uuid4().hex[:8]
        code = "e2e-mapped-" + uuid.uuid4().hex[:8]
        scenario = self.api.request("POST", "/scenarios", {
            "code": code, "name": code, "enabled": True, "extraContextMd": marker,
            "promptSkeleton": "{{task}}"})
        self.addCleanup(self.api.request, "DELETE", f"/scenarios/{scenario['id']}")
        mapped = self.workspace / code
        mapped.mkdir()
        workspace_seed = b"e2e workspace usage"
        go_runner = bool(os.environ.get("E2E_GO_RUNNER"))
        node = self._cap104_start_runner(code, go_chat=go_runner,
                                         project_paths={project_id: str(mapped)},
                                         workspace_seed=workspace_seed)
        deadline = time.monotonic() + 25
        while True:
            detail = next(n for n in self.api.request("GET", "/agent-nodes") if str(n["id"]) == node)
            if detail.get("workspaceBytes") == len(workspace_seed):
                break
            self.assertLess(time.monotonic(), deadline, "节点未上报已知大小的工作区")
            time.sleep(0.5)
        self.assertTrue(detail.get("runUser"), "节点未上报运行账号")
        self.assertIn(detail.get("serviceMode"), ("process", "systemd", "windows-service"))
        self.assertTrue(detail.get("workDir"), "节点未上报进程目录")
        runner_dir = Path(detail["workDir"]).resolve()
        self.assertEqual(runner_dir.parent, self.workspace.resolve())
        if go_runner:
            expired = runner_dir / "workspaces" / "_chat" / "e2e-expired-sandbox"
            while expired.exists():
                self.assertLess(time.monotonic(), deadline, "Go runner 未回收预置的超龄沙箱")
                time.sleep(0.2)
        session = self.api.request("POST", "/sessions", {
            "projectId": project_id, "agentNodeId": node, "taskSpec": code, "scenarioCode": code})
        sid = session["id"]
        injection = mapped / "CLAUDE.local.md"

        def cleanup_session():
            self.api.request("DELETE", f"/sessions/{sid}")
            self.assertTrue(mapped.is_dir(), "删除会话必须保留配置的项目目录")

        self.addCleanup(cleanup_session)

        deadline = time.monotonic() + 30
        while True:
            events = self.api.request("GET", f"/sessions/{sid}/events?afterSeq=-1")
            if injection.is_file() and marker in injection.read_text(encoding="utf-8") and any(
                    ev["type"] == "assistant" and code in (ev.get("content") or "") for ev in events):
                break
            observed = [(ev["type"], (ev.get("content") or "")[:200]) for ev in events[-5:]]
            self.assertLess(time.monotonic(), deadline, f"项目映射会话未就绪，最后事件 {observed}")
            time.sleep(0.2)

    def test_go_runner_package_bundle(self):
        """CAP-121：一个 all.zip 更新六槽，逐槽下载一致，坏清单不落任何包。"""
        version = "v1.20261211.1000"
        archives = {}
        sums = []
        for goos in ("windows", "linux", "darwin"):
            for goarch in ("amd64", "arm64"):
                binary_name = "devmind-agent-runner-go" + (".exe" if goos == "windows" else "")
                payload = f"runner-{goos}-{goarch}".encode()
                archive = io.BytesIO()
                if goos == "windows":
                    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as package:
                        package.writestr(binary_name, payload)
                    extension = ".zip"
                else:
                    with tarfile.open(fileobj=archive, mode="w:gz") as package:
                        info = tarfile.TarInfo(binary_name)
                        info.size = len(payload)
                        info.mode = 0o755
                        package.addfile(info, io.BytesIO(payload))
                    extension = ".tar.gz"
                filename = f"devmind-agent-runner-go-{version}-{goos}-{goarch}{extension}"
                content = archive.getvalue()
                archives[filename] = content
                sums.append(f"{hashlib.sha256(content).hexdigest()}  {filename}\n")
        bundle_name = f"devmind-agent-runner-go-{version}-all.zip"
        bundle = io.BytesIO()
        with zipfile.ZipFile(bundle, "w", zipfile.ZIP_DEFLATED) as package:
            for filename, content in archives.items():
                package.writestr(filename, content)
            package.writestr(f"SHA256SUMS-{version}.txt", "".join(sums))

        uploaded = self.api.upload("/agent-nodes/runner-package?type=GO", bundle_name, bundle.getvalue())
        self.assertIsInstance(uploaded, list)
        self.assertEqual(6, len(uploaded))
        self.assertEqual({(pkg["targetOs"], pkg["targetArch"]) for pkg in uploaded},
                         {(goos, goarch) for goos in ("windows", "linux", "darwin")
                          for goarch in ("amd64", "arm64")})
        for pkg in uploaded:
            self.assertEqual(version, pkg["version"])
            filename = pkg["originalFilename"]
            query = urllib.parse.urlencode(
                {"type": "GO", "os": pkg["targetOs"], "arch": pkg["targetArch"]})
            self.assertEqual(archives[filename],
                             self.api.download("/agent-nodes/runner-package/download?" + query))

        bad_bundle = io.BytesIO()
        with zipfile.ZipFile(io.BytesIO(bundle.getvalue()), "r") as source, \
                zipfile.ZipFile(bad_bundle, "w", zipfile.ZIP_DEFLATED) as target:
            for info in source.infolist():
                content = source.read(info.filename)
                if info.filename.startswith("SHA256SUMS-"):
                    content = (b"1" if content[:1] == b"0" else b"0") + content[1:]
                target.writestr(info, content)
        self.api.upload("/agent-nodes/runner-package?type=GO", bundle_name,
                        bad_bundle.getvalue(), expected=400)
        for pkg in uploaded:
            query = urllib.parse.urlencode(
                {"type": "GO", "os": pkg["targetOs"], "arch": pkg["targetArch"]})
            self.assertEqual(archives[pkg["originalFilename"]],
                             self.api.download("/agent-nodes/runner-package/download?" + query))

    def test_go_runner_install_script(self):
        """CAP-121：真实 Go 包经平台一键脚本安装，使用 runner.json/tokenFile 上线。"""
        go = os.environ.get("E2E_GO") or shutil.which("go")
        self.assertTrue(go, "Go 未安装；也可用 E2E_GO 显式指定 go 可执行文件")
        goos, goarch = subprocess.check_output([go, "env", "GOOS", "GOARCH"], text=True).splitlines()
        if goos not in ("windows", "linux"):
            self.skipTest("一键安装脚本当前只支持 windows/linux")
        folder = self.workspace / ("go-install-" + uuid.uuid4().hex[:8])
        folder.mkdir()
        install_dir = folder / "installed"
        suffix = ".exe" if goos == "windows" else ""
        binary_name = "devmind-agent-runner-go" + suffix
        source = folder / "source" / binary_name
        source.parent.mkdir()
        version = "v1.20261210.install"
        build_env = dict(os.environ)
        build_env.pop("HTTP_PROXY", None)
        build_env.pop("HTTPS_PROXY", None)
        subprocess.run([go, "build", "-ldflags", "-X main.version=" + version,
                        "-o", str(source), "./cmd/devmind-agent-runner-go"],
                       cwd=ROOT / "devmind-agent-runner-go", env=build_env, check=True,
                       capture_output=True, timeout=120)

        archive = io.BytesIO()
        if goos == "windows":
            with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as package:
                package.write(source, binary_name)
            extension = ".zip"
        else:
            with tarfile.open(fileobj=archive, mode="w:gz") as package:
                package.add(source, binary_name)
            extension = ".tar.gz"
        filename = f"devmind-agent-runner-go-{version}-{goos}-{goarch}{extension}"
        uploaded = self.api.upload("/agent-nodes/runner-package?type=GO", filename, archive.getvalue())
        self.assertEqual(version, uploaded["version"])

        node_id, token = self._cap104_issue_node("e2e-go-install-" + uuid.uuid4().hex[:8])
        pid_file = install_dir / "runner.pid"

        def stop_installed_runner():
            if not pid_file.is_file():
                return
            pid = int(pid_file.read_text(encoding="utf-8").strip())
            if os.name == "nt":
                subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"], capture_output=True)
            else:
                try:
                    os.kill(pid, signal.SIGTERM)
                except ProcessLookupError:
                    pass
        self.addCleanup(stop_installed_runner)

        query = urllib.parse.urlencode({"os": goos, "token": token})
        script_bytes = self.api.request("GET", f"/agent-nodes/{node_id}/install-script?{query}",
                                        response_bytes=True)
        install_env = dict(os.environ, NO_PROXY="127.0.0.1,localhost")
        if goos == "windows":
            script = folder / "install-runner.ps1"
            script.write_bytes(script_bytes)
            powershell = shutil.which("powershell")
            self.assertTrue(powershell, "Windows 安装 E2E 需要 powershell")
            command = [powershell, "-ExecutionPolicy", "Bypass", "-File", str(script),
                       "-InstallDir", str(install_dir), "-ClaudePath", str(source), "-NoService"]
        else:
            script = folder / "install-runner.sh"
            script.write_bytes(script_bytes)
            install_env["DEVMIND_INSTALL_DIR"] = str(install_dir)
            command = ["bash", str(script), "--no-service", "--claude-path", str(source)]
        console_log = folder / "installer.stdout.log"
        console_err = folder / "installer.stderr.log"
        # 后台 runner 可能继承安装进程管道；stdout/stderr 用文件而不是 capture_output，
        # 否则 Python 等待管道 EOF，即使 PowerShell 已退出也会卡住。
        with console_log.open("w", encoding="utf-8") as stdout, console_err.open("w", encoding="utf-8") as stderr:
            installed = subprocess.run(command, env=install_env, stdout=stdout, stderr=stderr, timeout=120)
        install_output = console_log.read_text(encoding="utf-8", errors="replace")
        install_error = console_err.read_text(encoding="utf-8", errors="replace")
        self.assertEqual(0, installed.returncode,
                         f"安装脚本失败\nstdout={install_output}\nstderr={install_error}")
        target = install_dir / binary_name
        self.assertEqual(source.read_bytes(), target.read_bytes())
        self.assertEqual(token, (install_dir / "runner.token").read_text(encoding="utf-8"))
        settings = json.loads((install_dir / "runner.json").read_text(encoding="utf-8"))
        self.assertEqual("workspaces", settings["workspaceRoot"])
        self.assertEqual(str(source), settings["claudePath"])
        self.assertEqual("runner.token", settings["tokenFile"])
        self.assertTrue(pid_file.is_file(), "后台安装未记录 runner PID")

        deadline = time.monotonic() + 90
        while True:
            current = next(n for n in self.api.request("GET", "/agent-nodes") if str(n["id"]) == node_id)
            if current.get("status") == "ONLINE" and (current.get("protocolVersion") or 0) >= 2:
                break
            self.assertLess(time.monotonic(), deadline,
                            f"安装后 Go runner 未上线；installer={install_output};见安装目录日志")
            time.sleep(0.5)
        self.assertEqual(version, current["runnerVersion"])
        self.assertEqual("go", current["runnerKind"])
        self.assertEqual(goarch, current["runnerArch"])
        self.assertEqual("process", current["serviceMode"])

    def test_go_runner_self_upgrade(self):
        """CAP-121：真实 Go 包经 WS 完成换权重连，并覆盖 BUSY/force 活跃会话语义。"""
        go = os.environ.get("E2E_GO") or shutil.which("go")
        self.assertTrue(go, "Go 未安装；也可用 E2E_GO 显式指定 go 可执行文件")
        folder = self.workspace / ("go-upgrade-" + uuid.uuid4().hex[:8])
        folder.mkdir()
        goos, goarch = subprocess.check_output([go, "env", "GOOS", "GOARCH"], text=True).splitlines()
        suffix = ".exe" if goos == "windows" else ""
        binary_name = "devmind-agent-runner-go" + suffix
        target = folder / binary_name
        new_binary = folder / "new" / binary_name
        new_binary.parent.mkdir()
        old_version, new_version = "v1.20261210.0001", "v1.20261210.0002"
        build_env = dict(os.environ)
        build_env.pop("HTTP_PROXY", None)
        build_env.pop("HTTPS_PROXY", None)
        for output, version in ((target, old_version), (new_binary, new_version)):
            subprocess.run([go, "build", "-ldflags", "-X main.version=" + version,
                            "-o", str(output), "./cmd/devmind-agent-runner-go"],
                           cwd=ROOT / "devmind-agent-runner-go", env=build_env, check=True,
                           capture_output=True, timeout=120)
        claude_fixture = folder / ("claude-fixture" + suffix)
        subprocess.run([go, "test", "-c", "-o", str(claude_fixture), "./internal/runner"],
                       cwd=ROOT / "devmind-agent-runner-go", env=build_env, check=True,
                       capture_output=True, timeout=120)

        # updater 会脱离旧 runner 的进程树；从私有升级日志取本次新 PID，确保失败路径也清理。
        def stop_replaced_processes():
            # A new runner can reconnect during the helper's three-second startup
            # probe, before its PID log line is written. Wait briefly on failure
            # paths too, otherwise that detached process would outlive the test.
            deadline = time.monotonic() + 6
            pids = set()
            while True:
                logs = list(folder.glob(".upgrade-*/upgrade.log"))
                for log in logs:
                    text = log.read_text(encoding="utf-8")
                    pids.update(int(match.group(1)) for match in re.finditer(
                        r"(?:new runner process started|previous runner process restarted) pid=(\d+)", text))
                if pids or not logs or time.monotonic() >= deadline:
                    break
                time.sleep(0.2)
            for pid in pids:
                if os.name == "nt":
                    subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"], capture_output=True)
                else:
                    try:
                        os.kill(pid, signal.SIGTERM)
                    except ProcessLookupError:
                        pass
        self.addCleanup(stop_replaced_processes)

        node_id, token = self._cap104_issue_node("e2e-go-upgrade-" + uuid.uuid4().hex[:8])
        parsed = urllib.parse.urlsplit(self.api.base)
        server_url = urllib.parse.urlunsplit(
            ("wss" if parsed.scheme == "https" else "ws", parsed.netloc, "/ws/agent", "", ""))
        config = folder / "runner.json"
        config.write_text(json.dumps({"worklogRoot": "worklog", "gcInitialDelayMinutes": 600}),
                          encoding="utf-8")
        self._start_runner_process(node_id, folder, [
            str(target), "-config", str(config), "-server-url", server_url,
            "-workspace-root", str(folder / "workspaces"), "-claude-path", str(claude_fixture),
        ], dict(os.environ, DEVMIND_RUNNER_TOKEN=token), min_protocol=2)
        initial = next(n for n in self.api.request("GET", "/agent-nodes") if str(n["id"]) == node_id)
        self.assertEqual(old_version, initial["runnerVersion"])
        self.assertEqual("go", initial["runnerKind"])
        self.assertEqual(goarch, initial["runnerArch"])

        archive = io.BytesIO()
        if goos == "windows":
            with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as package:
                package.write(new_binary, binary_name)
            extension = ".zip"
        else:
            with tarfile.open(fileobj=archive, mode="w:gz") as package:
                package.add(new_binary, binary_name)
            extension = ".tar.gz"
        filename = f"devmind-agent-runner-go-{new_version}-{goos}-{goarch}{extension}"
        uploaded = self.api.upload("/agent-nodes/runner-package?type=GO", filename, archive.getvalue())
        self.assertEqual(new_version, uploaded["version"])
        self.assertEqual(goos, uploaded["targetOs"])
        self.assertEqual(goarch, uploaded["targetArch"])
        listed = self.api.request("GET", "/agent-nodes/runner-packages?type=GO")
        self.assertIn(uploaded["id"], [pkg["id"] for pkg in listed])
        self.assertEqual(archive.getvalue(), self.api.download(
            "/agent-nodes/runner-package/download?" + urllib.parse.urlencode(
                {"type": "GO", "os": goos, "arch": goarch})))

        # 测试 CLI 收到首条提问后仍保持 stdin 打开，形成真实活跃问答；非强制升级必须拒绝，
        # 强制升级先取消并排空会话，再由独立 updater 换包。
        chat = self.api.request("POST", "/chats", {
            "message": "CAP-121 busy/force", "agentNodeId": node_id})
        chat_id = chat["id"]

        def cleanup_chat():
            for method, path in (("POST", f"/chats/{chat_id}/kill"),
                                 ("DELETE", f"/chats/{chat_id}")):
                try:
                    self.api.request(method, path)
                except AssertionError:
                    pass  # 已被强制升级终止或删除：清理尽力而为
        self.addCleanup(cleanup_chat)
        deadline = time.monotonic() + 30
        while True:
            events = self.api.request("GET", f"/chats/{chat_id}/events?afterSeq=-1")
            if any(ev["type"] == "assistant" and "CAP-121 busy/force" in (ev.get("content") or "")
                   for ev in events):
                break
            self.assertLess(time.monotonic(), deadline, "升级前活跃问答未收到测试 CLI 回显")
            time.sleep(0.2)
        busy = self.api.request("POST", f"/agent-nodes/{node_id}/upgrade")
        self.assertEqual("BUSY", busy["status"])
        self.assertEqual(1, busy["activeSessions"])
        current = next(n for n in self.api.request("GET", "/agent-nodes") if str(n["id"]) == node_id)
        self.assertEqual(old_version, current["runnerVersion"])
        self.assertNotEqual(new_binary.read_bytes(), target.read_bytes())

        accepted = self.api.request("POST", f"/agent-nodes/{node_id}/upgrade?force=true")
        self.assertEqual("ACCEPTED", accepted["status"])
        deadline = time.monotonic() + 90
        while True:
            current = next(n for n in self.api.request("GET", "/agent-nodes") if str(n["id"]) == node_id)
            if current.get("status") == "ONLINE" and current.get("runnerVersion") == new_version:
                break
            self.assertLess(time.monotonic(), deadline, "升级后新 Go runner 未以目标版本重连；见 updater 日志")
            time.sleep(0.5)
        self.assertEqual("go", current["runnerKind"])
        self.assertEqual(goarch, current["runnerArch"])
        self.assertEqual(new_binary.read_bytes(), target.read_bytes())
        self.assertTrue((folder / (binary_name + ".previous")).is_file(), "旧版本回滚副本缺失")
        logs = list(folder.glob(".upgrade-*/upgrade.log"))
        self.assertTrue(logs, "独立 updater 日志缺失")
        deadline = time.monotonic() + 15
        while "upgrade completed" not in logs[0].read_text(encoding="utf-8"):
            self.assertLess(time.monotonic(), deadline, "新 runner 已重连，但 updater 未完成启动检查")
            time.sleep(0.2)

    def test_node_file_operations(self):
        name = "e2e-node-files-" + uuid.uuid4().hex[:8]
        root = self.workspace / name
        root.mkdir()
        (root / "nested").mkdir()
        blocked = self.workspace / (name + "-outside.txt")
        blocked.write_text("outside", encoding="utf-8")
        node = self._cap104_start_runner(name, go_chat=bool(os.environ.get("E2E_GO_RUNNER")), shell_exec=True)
        node_route = f"/agent-nodes/{node}"
        self.api.request("PUT", node_route, {"fileRoots": [str(root)]})
        base = node_route + "/files"

        def endpoint(op, relative="", allowed=root):
            return base + "/" + op + "?" + urllib.parse.urlencode({"root": str(allowed), "path": relative})

        text_path = {"root": str(root), "path": "note.txt"}
        content = "节点文件\n"
        self.assertEqual(len(content.encode()), self.api.request("PUT", base + "/content",
                         dict(text_path, content=content))["size"])
        self.assertEqual(content, self.api.request("GET", endpoint("read", "note.txt"))["content"])
        listing = self.api.request("GET", endpoint("list"))
        self.assertEqual(["nested", "note.txt"], [entry["name"] for entry in listing["entries"]])
        self.api.request("GET", endpoint("list", allowed=self.workspace), expected=409)
        self.api.request("GET", endpoint("read", "../" + blocked.name), expected=409)
        self.api.request("POST", base + "/rename", dict(text_path, newName="nested"), expected=409)
        self.assertEqual("renamed.txt", self.api.request("POST", base + "/rename",
                         dict(text_path, newName="renamed.txt"))["name"])
        self.assertFalse((root / "note.txt").exists())

        for filename, data in (("payload.bin", bytes(range(256)) * 4096), ("empty.bin", b"")):
            upload = self.api.upload(endpoint("upload", "nested"), filename, data)
            relative = "nested/" + filename
            self.assertEqual(relative, upload["path"])
            self.assertEqual(len(data), upload["size"])
            self.assertEqual(data, self.api.request("GET", endpoint("download", relative), response_bytes=True))
        self.api.request("GET", endpoint("read", "nested/payload.bin"), expected=409)
        nested = {"root": str(root), "path": "nested"}
        self.api.request("POST", base + "/delete", dict(nested, recursive=False), expected=409)
        self.api.request("POST", base + "/delete", dict(nested, recursive=True))
        self.assertFalse((root / "nested").exists())
        self.api.request("POST", base + "/delete", {"root": str(root), "path": "renamed.txt"})
        self.assertEqual([], self.api.request("GET", endpoint("list"))["entries"])
        self.assertEqual("outside", blocked.read_text(encoding="utf-8"))

    def test_tunnel_egress_relay(self):
        socks_port = int(os.environ.get("E2E_SOCKS_PORT", "0"))
        self.assertTrue(socks_port, "E2E_SOCKS_PORT 缺失；隧道用例须经 run.py --isolated 运行")
        echo, echo_port = _echo_server()
        self.addCleanup(echo.close)
        name = "e2e-tunnel-" + uuid.uuid4().hex[:8]
        node = self._cap104_start_runner(name, go_chat=bool(os.environ.get("E2E_GO_RUNNER")), shell_exec=True)

        def tunnel_row():
            for row in self.api.request("GET", "/egress-rules/status"):
                if str(row.get("nodeId")) == node:
                    return row
            return None

        deadline = time.monotonic() + 90
        while True:
            row = tunnel_row()
            if row and row.get("supportsTunnel") and row.get("tunnelOnline"):
                break
            self.assertLess(time.monotonic(), deadline, f"节点隧道未上线: {row}")
            time.sleep(1)
        self.assertGreaterEqual(row["protocolVersion"], 21)

        rule = self.api.request("POST", "/egress-rules",
                                {"hostPattern": "127.0.0.1", "nodeId": int(node), "remark": name})
        removed = {"value": False}

        def delete_rule():
            if not removed["value"]:
                removed["value"] = True
                self.api.request("DELETE", f"/egress-rules/{rule['id']}")

        self.addCleanup(delete_rule)

        # 规则变更异步重推 allowedHosts 快照，首次 OPEN 可能撞上 runner 旧快照，重试到放行
        payload = b"e2e-tunnel\x00\xff" + uuid.uuid4().bytes
        deadline = time.monotonic() + 30
        while True:
            rep, s = _socks5_connect(socks_port, "127.0.0.1", echo_port)
            if rep == 0:
                break
            self.assertLess(time.monotonic(), deadline, f"命中规则的 OPEN 未放行: rep={rep}")
            time.sleep(0.5)
        s.sendall(payload)
        got = b""
        while len(got) < len(payload):
            chunk = s.recv(8192)
            self.assertTrue(chunk, "隧道回包中断")
            got += chunk
        self.assertEqual(payload, got)
        s.close()

        # 未命中规则 → rep=2；删规则 → 路由快照重建，原目标回落 rep=2
        rep, _ = _socks5_connect(socks_port, name + ".invalid", 443)
        self.assertEqual(2, rep)
        delete_rule()
        deadline = time.monotonic() + 30
        while True:
            rep, _ = _socks5_connect(socks_port, "127.0.0.1", echo_port, timeout=5)
            if rep == 2:
                break
            self.assertLess(time.monotonic(), deadline, "删规则后 OPEN 未被拒")
            time.sleep(1)

    def test_classify_runner_lifecycle(self):
        name = "e2e-classify-" + uuid.uuid4().hex[:8]
        python = "python" if os.name == "nt" else "python3"
        self.assertIsNotNone(shutil.which(python))
        node = self._cap104_start_runner(name, go_chat=bool(os.environ.get("E2E_GO_RUNNER")), shell_exec=True)
        fixture = """import os
import time
from pathlib import Path

assert Path(os.environ["E2E_PACKAGE"]).resolve() == Path.cwd()
print(os.environ["E2E_MESSAGE"], flush=True)
time.sleep(90)
"""
        body = io.BytesIO()
        with zipfile.ZipFile(body, "w", zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("fixture.py", fixture)
        package = self.api.upload("/classify/packages/upload", name + ".zip", body.getvalue(),
                                  fields={"kind": "SIDECAR_APP", "name": name, "version": "1"})
        package_path = f"/classify/packages/{package['id']}"
        self.addCleanup(self.api.request, "DELETE", package_path)
        install = self.api.request("POST", f"{package_path}/install?nodeId={node}", expected=202)
        deadline = time.monotonic() + 30
        while True:
            installs = self.api.request("GET", f"/classify/installs?packageId={package['id']}&nodeId={node}")
            current = next(row for row in installs if row["id"] == install["id"])
            if current["status"] != "PENDING":
                self.assertEqual("INSTALLED", current["status"], current.get("error"))
                break
            self.assertLess(time.monotonic(), deadline, "分类安装包分发超时")
            time.sleep(0.2)
        installed = Path(current["installDir"])
        self.assertEqual(fixture, (installed / "fixture.py").read_text(encoding="utf-8"))
        marker = installed.with_suffix(".sha256").read_text(encoding="utf-8")
        self.assertEqual(hashlib.sha256(body.getvalue()).hexdigest(), marker.split()[0])
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        instance = self.api.request("POST", "/classify/instances", {
            "name": name, "agentNodeId": node, "appPackageId": package["id"], "port": port,
            "baseUrl": f"http://127.0.0.1:{port}", "commandOverride": python + " fixture.py",
            "env": {"E2E_PACKAGE": "${PKG_DIR:" + str(package["id"]) + "}", "E2E_MESSAGE": name}})
        route = f"/classify/instances/{instance['id']}"
        self.addCleanup(self.api.request, "DELETE", route)
        self.addCleanup(self.api.request, "POST", route + "/stop")
        classified = installed.parent.parent
        pid_file = classified / "run" / f"inst-{instance['id']}" / "proc.pid"
        log_file = classified / "logs" / f"inst-{instance['id']}.log"
        self.assertEqual("STOPPED", self.api.request("GET", route + "/status")["status"])
        self.assertEqual("STARTING", self.api.request("POST", route + "/start")["status"])
        first_pid = int(pid_file.read_text())
        self.assertGreater(first_pid, 1)
        self.assertEqual("STARTING", self.api.request("POST", route + "/start")["status"])
        self.assertEqual(first_pid, int(pid_file.read_text()))
        self.assertIn(self.api.request("GET", route + "/status")["status"], ("STARTING", "RUNNING"))
        self.assertEqual("STARTING", self.api.request("POST", route + "/restart")["status"])
        self.assertNotEqual(first_pid, int(pid_file.read_text()))
        self.assertEqual("STOPPED", self.api.request("POST", route + "/stop")["status"])
        self.assertFalse(pid_file.exists())
        self.assertEqual("STOPPED", self.api.request("GET", route + "/status")["status"])
        self.assertEqual([name, name], log_file.read_text(encoding="utf-8").splitlines())

    def test_decision_lab_runner_bundles(self):
        name = "e2e-lab-" + uuid.uuid4().hex[:8]
        python = "python" if os.name == "nt" else "python3"
        self.assertIsNotNone(shutil.which(python))
        node = self._cap104_start_runner(name, go_chat=bool(os.environ.get("E2E_GO_RUNNER")),
                                         shell_exec=True, exec_allowlist=(python,))
        templates = {t["caseGroup"]: t for t in self.api.request("GET", "/decision/datasets/templates")}
        samples = {
            "EMPTY_RECALL": ("发布窗口登记在周报模板", "（未召回到相似条目）"),
            "VERBATIM_DUP": ("构建失败先查日志末尾两百行", "1. 《已有经验》\n构建失败先查日志末尾两百行"),
            "IRRELEVANT": ("内网镜像证书每年换一次", "1. 《网络排查》\n容器网络与防火墙的排查顺序不同"),
        }

        def freeze_dataset(role):
            detail = self.api.request("POST", "/decision/datasets", {"name": f"{name}-{role}", "kind": "BENCHMARK"})
            route = f"/decision/datasets/{detail['dataset']['id']}"
            draft = {"open": True}

            def delete_draft():
                # Frozen datasets have no delete API. The isolated database owns their lifecycle.
                if draft["open"]:
                    self.api.request("DELETE", route)

            self.addCleanup(delete_draft)
            for group, (body, similar) in samples.items():
                template = templates[group]
                state = dict(template["state"], proposal_title=f"{name}-{role}-{group}",
                             proposal_content=body, project="e2e", similar_entries=similar)
                gold = {qid: "project" if question["type"] == "choice" else 1
                        for qid, question in template["questions"].items()
                        if (question["type"] == "choice" and "project" in question["criteria"])
                        or question["type"] == "score"}
                gold.update(template.get("gold") or {})
                item = self.api.request("POST", route + "/items", {
                    "state": state, "questions": template["questions"], "gold": gold, "caseGroup": group})
                self.assertFalse(item.get("goldNotLanded"))
            frozen = self.api.request("POST", route + "/freeze")["dataset"]
            draft["open"] = False
            self.assertTrue(frozen["frozen"])
            self.assertEqual(3, frozen["itemCount"])
            return frozen["id"]

        train_id = freeze_dataset("train")
        eval_id = freeze_dataset("eval")
        base = self.workspace / (name + "-base")
        base.mkdir()
        output = self.workspace / (name + " output")
        checkpoint = self.api.request("POST", "/decision/checkpoints", {
            "name": name, "serveSlot": "multilingual", "kind": "BASE",
            "nodeId": node, "sourcePath": base.as_posix()})
        self.addCleanup(self.api.request, "DELETE", f"/decision/checkpoints/{checkpoint['id']}")
        task = self.api.request("POST", "/decision/finetunes", {
            "datasetId": train_id, "evalDatasetId": eval_id, "baseCheckpointId": checkpoint["id"],
            "outputPath": output.as_posix(), "nodeId": node, "pythonPath": python, "epochs": 2})
        train_route = f"/decision/finetunes/{task['id']}"
        self.addCleanup(self.api.request, "DELETE", train_route)

        def settled(route):
            deadline = time.monotonic() + 60
            while True:
                detail = self.api.request("GET", route)
                if detail["view"]["status"] in ("SUCCESS", "FAILED"):
                    self.assertEqual("SUCCESS", detail["view"]["status"],
                                     self.api.request("GET", route + "/logs", response_text=True))
                    self.assertEqual("OK", detail["view"]["reportStatus"])
                    return detail
                self.assertLess(time.monotonic(), deadline, f"决策实验室执行超时 {route}")
                time.sleep(0.2)

        result = settled(train_route)
        self.assertEqual(2 * task["trainCount"], result["train"]["steps"])
        view = result["view"]
        self.assertIsNone(view["postError"])
        produced_route = f"/decision/checkpoints/{view['checkpointId']}"
        self.addCleanup(self.api.request, "DELETE", produced_route)
        eval_route = f"/decision/evaluations/{view['evalId']}"
        self.addCleanup(self.api.request, "DELETE", eval_route)
        evaluated = settled(eval_route)
        self.assertEqual({"itemCount": 3, "compared": True}, evaluated["report"]["fixture"])
        produced = self.api.request("GET", produced_route)["checkpoint"]
        self.assertEqual("FINETUNED", produced["kind"])
        self.assertEqual(hashlib.sha256((output / "model.safetensors").read_bytes()).hexdigest(),
                         produced["fingerprintSha256"])
        for route in (train_route, eval_route):
            logs = self.api.request("GET", route + "/logs", response_text=True)
            self.assertIn("e2e decision lab script completed", logs)
            self.assertNotIn("DEVMIND_REPORT ", logs)

    def test_fixed_workspace_finalize(self):
        from concurrent.futures import ThreadPoolExecutor

        name = "e2e-fixed-workspace-" + uuid.uuid4().hex[:8]
        python = "python" if os.name == "nt" else "python3"
        origin = self.workspace / (name + ".git")
        source = self.workspace / name

        def git(cwd, *args):
            return subprocess.check_output([
                "git", "-c", "user.name=E2E Fixture", "-c", "user.email=e2e@devmind.local",
                "-c", "commit.gpgsign=false", *args], cwd=cwd, stderr=subprocess.STDOUT).strip()

        git(self.workspace, "init", "--bare", "--initial-branch=main", str(origin))
        git(self.workspace, "init", "--initial-branch=main", str(source))
        (source / "message.txt").write_bytes(b"initial\n")
        (source / "src").mkdir()
        (source / "src" / "terminal.txt").write_bytes(b"terminal fixture\n")
        terminal_ready = self.workspace / (name + "-terminal-ready")
        (source / "src" / "wait_terminal.py").write_text(
            "import time\nfrom pathlib import Path\n"
            f"Path({str(terminal_ready)!r}).touch()\ntime.sleep(10)\n", encoding="utf-8")
        git(source, "add", "message.txt", "src/terminal.txt", "src/wait_terminal.py")
        git(source, "commit", "-m", "initial fixture")
        git(source, "push", origin.as_uri(), "main")

        project = self.api.request("POST", "/projects", {
            "name": name, "sourceType": "CLONE", "remoteUrl": origin.as_uri(), "defaultBranch": "main"})
        project_id = str(project["id"])
        self.addCleanup(self.api.request, "DELETE", f"/projects/{project_id}")
        deadline = time.monotonic() + 30
        while True:
            project = self.api.request("GET", f"/projects/{project_id}")
            if project["cloneStatus"] == "READY":
                break
            self.assertLess(time.monotonic(), deadline, f"测试仓库未就绪 {project.get('cloneError')}")
            time.sleep(0.2)

        node = self._cap104_start_runner(name, go_chat=bool(os.environ.get("E2E_GO_RUNNER")), shell_exec=True,
                                         terminal_allowlist=["pwd", "cat", "git", python])
        def open_session(task):
            session = self.api.request("POST", "/sessions", {
                "projectId": project_id, "agentNodeId": node, "taskSpec": task})
            sid = session["id"]
            route = f"/sessions/{sid}"
            self.addCleanup(self.api.request, "DELETE", route)
            deadline = time.monotonic() + 30
            while True:
                copies = list(self.workspace.glob(f"runner-*/workspaces/{project_id}/*/worktrees/sid-{sid}"))
                events = self.api.request("GET", f"{route}/events?afterSeq=-1")
                if len(copies) == 1 and any(ev["type"] == "assistant" for ev in events):
                    return sid, route, copies[0]
                observed = [(ev["type"], (ev.get("content") or "")[:200]) for ev in events[-5:]]
                self.assertLess(time.monotonic(), deadline, f"固定工作区会话未就绪，最后事件 {observed}")
                time.sleep(0.2)

        sid, session_path, worktree = open_session(name)

        self.assertEqual("OPEN", self.api.request("GET", session_path)["workspaceState"])
        self.api.request("DELETE", session_path + "/workspace", expected=409)
        tracked = worktree / "message.txt"
        self.assertEqual(b"initial", tracked.read_bytes().strip())
        branch = git(worktree, "branch", "--show-current").decode()
        self.assertTrue(branch)
        workspace_path = session_path + "/workspace"
        tree = self.api.request("GET", workspace_path + "/tree")
        self.assertIn("message.txt", [entry["path"] for entry in tree["entries"]])
        self.assertNotIn(".git", [entry["name"] for entry in tree["entries"]])
        self.assertFalse(tree["truncated"])

        terminal_route = session_path + "/terminal/exec"
        self.assertEqual("src", self.api.request("POST", terminal_route, {"command": "cd src"})["cwd"])
        printed = self.api.request("POST", terminal_route, {"command": "cat terminal.txt", "cwd": ""})
        self.assertEqual("src", printed["cwd"])
        self.assertEqual("terminal fixture", printed["stdout"].strip())
        complete_route = session_path + "/terminal/complete"
        completed = self.api.request("POST", complete_route, {"input": "cat ter", "cwd": ""})
        self.assertEqual("ter", completed["word"])
        self.assertEqual(["terminal.txt"], completed["candidates"])
        with ThreadPoolExecutor(max_workers=1) as pool:
            running = pool.submit(self.api.request, "POST", terminal_route, {"command": f"{python} -B wait_terminal.py"})
            deadline = time.monotonic() + 5
            while not terminal_ready.is_file():
                self.assertFalse(running.done(), "终端命令在启动前已结束")
                self.assertLess(time.monotonic(), deadline, "终端命令未进入等待")
                time.sleep(0.05)
            self.assertEqual(["terminal.txt"], self.api.request("POST", complete_route,
                             {"input": "cat ter"})["candidates"])
            self.api.request("POST", session_path + "/terminal/cancel")
            cancelled = running.result(timeout=5)
            self.assertTrue(cancelled["cancelled"])
            self.assertEqual(130, cancelled["exitCode"])
        printed = self.api.request("POST", terminal_route, {"command": "cat terminal.txt"})
        self.assertEqual("terminal fixture", printed["stdout"].strip())
        missing = self.api.request("POST", terminal_route, {"command": "cat nonexistent.txt"})
        self.assertTrue(missing["ok"])
        self.assertNotEqual(0, missing["exitCode"])
        self.assertEqual("", self.api.request("POST", terminal_route, {"command": "cd .."})["cwd"])
        self.api.request("POST", terminal_route, {"command": "cd .."}, expected=409)
        self.api.request("POST", terminal_route, {"command": "git push"}, expected=409)

        attachment_name = "fixture.bin"
        attachment_bytes = b"attachment fixture\x00\xff\n"
        attachment = self.api.upload("/attachments", attachment_name, attachment_bytes)
        attachment_id = attachment["attachmentId"]
        self.addCleanup(self.api.request, "DELETE", "/attachments/" + attachment_id)
        incoming = f".devmind/incoming/{attachment_id}-{attachment_name}"
        self.api.request("POST", session_path + "/input", {
            "text": name + " attachment", "files": [{"attachmentId": attachment_id, "name": attachment_name}]})
        deadline = time.monotonic() + 15
        while True:
            events = self.api.request("GET", f"{session_path}/events?afterSeq=-1")
            if any(ev["type"] == "assistant" and incoming in (ev.get("content") or "") for ev in events):
                break
            self.assertLess(time.monotonic(), deadline, "CLI 未收到落盘附件的相对路径")
            time.sleep(0.2)
        self.assertEqual(attachment_bytes, (worktree / incoming).read_bytes())
        self.assertEqual(b"", git(worktree, "status", "--porcelain"))

        # Once the initial snapshot is cached, status changes only via runner push.
        # A live fallback would generate a new timestamp for every request.
        deadline = time.monotonic() + 25
        previous_ts = None
        while True:
            clean = self.api.request("GET", workspace_path + "/status")
            self.assertTrue(clean["gitAvailable"])
            self.assertEqual(0, clean["total"]["files"])
            self.assertEqual(branch, clean["repos"][0]["branch"])
            if clean["ts"] == previous_ts:
                break
            previous_ts = clean["ts"]
            self.assertLess(time.monotonic(), deadline, "执行节点未推送初始工作区状态")
            time.sleep(0.2)

        tracked.write_bytes(b"updated\n")
        file_route = workspace_path + "/file?path=message.txt"
        preview = self.api.request("GET", file_route)
        self.assertEqual({"content": "updated\n", "size": 8}, preview)
        diff = self.api.request("GET", workspace_path + "/diff?path=message.txt")
        self.assertFalse(diff["untracked"])
        self.assertIn("-initial", diff["diff"])
        self.assertIn("+updated", diff["diff"])
        self.api.request("GET", workspace_path + "/file?path=../outside.txt", expected=409)

        deadline = time.monotonic() + 25
        while True:
            dirty = self.api.request("GET", workspace_path + "/status")
            if dirty["ts"] != clean["ts"]:
                break
            self.assertLess(time.monotonic(), deadline, "执行节点未推送改动后的工作区状态")
            time.sleep(0.2)
        self.assertEqual({"files": 1, "adds": 1, "dels": 1}, dirty["total"])
        self.assertEqual("message.txt", dirty["repos"][0]["changes"][0]["path"])

        self.api.request("POST", session_path + "/finish")
        self._cap109_wait_status(sid, ("DONE",), timeout=30)
        self.assertEqual(preview, self.api.request("GET", file_route))
        self.assertEqual("updated", self.api.request("POST", terminal_route,
                                                     {"command": "cat message.txt"})["stdout"].strip())

        self.api.request("POST", session_path + "/finalize", {"discardChanges": False}, expected=409)
        self.assertEqual(b"updated", tracked.read_bytes().strip())
        self.assertEqual(b"initial", git(origin, "show", "main:message.txt"))
        self.assertEqual("OPEN", self.api.request("GET", session_path)["workspaceState"])

        git(worktree, "add", "message.txt")
        git(worktree, "commit", "-m", "update fixture")
        self.assertTrue(self.api.request("POST", session_path + "/finalize", {"discardChanges": False})["ok"])
        self.assertEqual("FINALIZED", self.api.request("GET", session_path)["workspaceState"])
        self.assertEqual(b"updated", git(origin, "show", "main:message.txt"))
        self.assertEqual(b"updated", git(origin, "show", f"{branch}:message.txt"))
        self.assertTrue(worktree.is_dir())
        self.assertTrue(self.api.request("POST", terminal_route, {"command": "pwd"})["ok"])

        # The Java runner keeps its Bash working directory open during release.
        # Close it explicitly for the baseline so Windows can remove the worktree.
        if not os.environ.get("E2E_GO_RUNNER"):
            self.assertTrue(self.api.request("POST", terminal_route, {"command": "exit"})["ok"])

        self.assertTrue(self.api.request("DELETE", session_path + "/workspace")["ok"])
        self.assertEqual("RELEASED", self.api.request("GET", session_path)["workspaceState"])
        self.assertFalse(worktree.exists())
        self.api.request("GET", file_route, expected=409)
        self.api.request("POST", terminal_route, {"command": "pwd"}, expected=409)
        self.assertEqual(b"updated", git(origin, "show", f"{branch}:message.txt"))

        cleanup_sid, cleanup_route, cleanup_tree = open_session(name + " delete-remote")
        cleanup_branch = git(cleanup_tree, "branch", "--show-current").decode()
        self.assertNotEqual(branch, cleanup_branch)
        (cleanup_tree / "message.txt").write_bytes(b"merged with remote cleanup\n")
        git(cleanup_tree, "add", "message.txt")
        git(cleanup_tree, "commit", "-m", "publish fixture branch")
        git(cleanup_tree, "push", origin.as_uri(), f"HEAD:refs/heads/{cleanup_branch}")
        self.assertTrue(git(origin, "for-each-ref", "--format=%(refname)", f"refs/heads/{cleanup_branch}"))
        self.api.request("POST", cleanup_route + "/finish")
        self._cap109_wait_status(cleanup_sid, ("DONE",), timeout=30)
        self.assertTrue(self.api.request("POST", cleanup_route + "/finalize", {
            "discardChanges": False, "deleteRemoteBranch": True})["ok"])
        self.assertEqual(b"merged with remote cleanup", git(origin, "show", "main:message.txt"))
        self.assertEqual(b"", git(origin, "for-each-ref", "--format=%(refname)", f"refs/heads/{cleanup_branch}"))
        self.assertEqual(b"updated", git(origin, "show", f"{branch}:message.txt"))
        self.assertEqual("FINALIZED", self.api.request("GET", cleanup_route)["workspaceState"])
        self.assertTrue(self.api.request("DELETE", cleanup_route + "/workspace")["ok"])

    def test_session_recovery_waits_for_runner_hello(self):
        """CAP-34 FR-04：后端重启后的 hello 前窗口，已打开 WS 回放 DB 并续接同一订阅。"""
        parsed = urllib.parse.urlsplit(self.api.base)
        gate = _TcpGate((parsed.hostname, parsed.port or 80))
        self.addCleanup(gate.close)
        project_id = self._cap109_project("recovery")
        node_id = self._cap104_start_runner("e2e-recovery-" + uuid.uuid4().hex[:8], go_chat=True,
                                           control_endpoint=f"ws://127.0.0.1:{gate.port}")
        session = self.api.request("POST", "/sessions", {
            "taskSpec": "before-backend-restart", "projectId": project_id,
            "agentNodeId": str(node_id)})
        sid = session["id"]
        route = f"/sessions/{sid}"
        state = {"deleted": False}

        def cleanup_session():
            if not state["deleted"]:
                self.api.request("DELETE", route)
                state["deleted"] = True

        self.addCleanup(cleanup_session)
        deadline = time.monotonic() + 45
        while True:
            events = self.api.request("GET", route + "/events?afterSeq=-1")
            if any(ev["type"] == "assistant" and "before-backend-restart" in (ev.get("content") or "")
                   for ev in events):
                break
            self.assertLess(time.monotonic(), deadline, "重启前 Claude fixture 未产生历史")
            time.sleep(0.2)

        # 关闭控制连接但保留 runner/Claude 子进程；新连接被闸门挂起，不能向后端发 hello。
        gate.pause()
        api = self.api.restart()
        gate.wait_held()
        ws = _SessionWebSocket(api.base, api.token, sid)
        self.addCleanup(ws.close)
        snapshot = ws.next_frame()
        self.assertEqual("snapshot", snapshot["type"])
        self.assertTrue(any(ev.get("type") == "assistant"
                            and "before-backend-restart" in (ev.get("content") or "")
                            for ev in snapshot["events"]), "hello 前 WS 未回放 DB 历史")

        gate.resume()
        ws.wait_event(lambda ev: ev.get("content") == "节点已重连，会话继续")
        marker = "after-backend-restart-" + uuid.uuid4().hex[:8]
        ws.send_json({"type": "input", "text": marker})
        ws.wait_event(lambda ev: ev.get("type") == "assistant" and marker in (ev.get("content") or ""))
        api.request("POST", route + "/finish")
        self._cap109_wait_status(sid, ("DONE",), timeout=30)

    def test_session_recovery_released_workspace_resume_conflict(self):
        """CAP-34：release 删除 worktree 后继续对话明确 409，不重建空目录冒充原现场。"""
        name = "e2e-released-" + uuid.uuid4().hex[:8]
        origin = self.workspace / (name + ".git")
        source = self.workspace / name

        def git(cwd, *args):
            return subprocess.check_output([
                "git", "-c", "user.name=E2E Fixture", "-c", "user.email=e2e@devmind.local",
                "-c", "commit.gpgsign=false", *args], cwd=cwd, stderr=subprocess.STDOUT).strip()

        git(self.workspace, "init", "--bare", "--initial-branch=main", str(origin))
        git(self.workspace, "init", "--initial-branch=main", str(source))
        (source / "README.md").write_text("released workspace fixture\n", encoding="utf-8")
        git(source, "add", "README.md")
        git(source, "commit", "-m", "initial fixture")
        git(source, "push", origin.as_uri(), "main")
        project = self.api.request("POST", "/projects", {
            "name": name, "sourceType": "CLONE", "remoteUrl": origin.as_uri(), "defaultBranch": "main"})
        project_id = str(project["id"])
        self.addCleanup(self.api.request, "DELETE", f"/projects/{project_id}")
        deadline = time.monotonic() + 45
        while True:
            project = self.api.request("GET", f"/projects/{project_id}")
            if project["cloneStatus"] == "READY":
                break
            self.assertLess(time.monotonic(), deadline, "测试仓库未就绪")
            time.sleep(0.2)

        # 固定工作区需要协议 v10+；Go fixture 通过 execShell 配置上报完整协议能力。
        node_id = self._cap104_start_runner(name, go_chat=True, shell_exec=True)
        session = self.api.request("POST", "/sessions", {
            "projectId": project_id, "agentNodeId": node_id, "taskSpec": name})
        sid = session["id"]
        route = f"/sessions/{sid}"
        state = {"deleted": False}

        def cleanup_session():
            if not state["deleted"]:
                self.api.request("DELETE", route)
                state["deleted"] = True

        self.addCleanup(cleanup_session)
        deadline = time.monotonic() + 45
        while True:
            events = self.api.request("GET", route + "/events?afterSeq=-1")
            if any(ev["type"] == "assistant" and name in (ev.get("content") or "") for ev in events):
                break
            self.assertLess(time.monotonic(), deadline, "固定工作区会话未产生历史")
            time.sleep(0.2)
        self.assertEqual("OPEN", self.api.request("GET", route)["workspaceState"])
        self.api.request("POST", route + "/finish")
        self._cap109_wait_status(sid, ("DONE",), timeout=30)
        self.assertTrue(self.api.request("DELETE", route + "/workspace")["ok"])
        released = self.api.request("GET", route)
        self.assertEqual("RELEASED", released["workspaceState"])
        self.api.request("POST", route + "/resume", expected=409)
        after = self.api.request("GET", route)
        self.assertEqual("DONE", after["status"])
        self.assertEqual("RELEASED", after["workspaceState"])
        # 拒绝后没有遗留 runtime 或新工作区，原删除会话清理路径仍可用。
        self.api.request("DELETE", route)
        state["deleted"] = True

    def test_session_create_attachments_in_view(self):
        # CAP-68 FR-07 补充：创建附带附件要随 SessionView 回显（开场任务气泡的数据源），
        # 列表预览版同样下发；已删附件的条目不出现在视图里（raw 链接必 404，展示无意义）。
        png = base64.b64decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==")
        # CAP-68：与 NewSessionDraft 网页上传调用一致，固定携带 session-upload 来源标签。
        att = self.api.upload("/attachments", "e2e-session-image.png", png,
                              content_type="image/png",
                              fields={"scope": "PRIVATE", "tags": "session-upload"})
        self.assertTrue(att["image"], "png 应识别为图片附件")
        self.addCleanup(self.api.request, "DELETE", "/attachments/" + att["attachmentId"])
        attachment_id = att["attachmentId"]
        detail = self.api.request("GET", "/attachments/" + attachment_id)
        tags = [tag.strip() for tag in (detail.get("tags") or "").split(",") if tag.strip()]
        self.assertIn("session-upload", tags)
        session_tagged = self.api.request("GET", "/attachments?tag=session-upload")
        self.assertIn(attachment_id, {item["attachmentId"] for item in session_tagged})
        chat_tagged = self.api.request("GET", "/attachments?tag=chat-upload")
        self.assertNotIn(attachment_id, {item["attachmentId"] for item in chat_tagged})

        project = self._cap109_project("att")
        node_id = self._cap104_start_runner("e2e-sessatt-" + uuid.uuid4().hex[:8])
        session = self.api.request("POST", "/sessions", {
            "taskSpec": "e2e-session-create-attachments", "projectId": project,
            "agentNodeId": str(node_id), "attachmentIds": [att["attachmentId"]]})
        session_id = session["id"]
        self.addCleanup(self.api.request, "DELETE", "/sessions/" + session_id)

        def assert_view(view, where):
            refs = view.get("attachments") or []
            hit = [a for a in refs if a.get("attachmentId") == att["attachmentId"]]
            self.assertTrue(hit, f"{where} 未回显创建附件: {refs}")
            self.assertEqual(hit[0].get("name"), "e2e-session-image.png")
            self.assertEqual(hit[0].get("contentType"), "image/png")

        assert_view(session, "创建响应")
        assert_view(self.api.request("GET", "/sessions/" + session_id), "详情视图")
        listed = self.api.request(
            "GET", "/sessions?statuses=RUNNING,WAITING_INPUT,WAITING_AUTH")
        assert_view(next(s for s in listed["items"] if s["id"] == session_id), "列表预览")

    # ---------------- CAP-110 全局活跃会话页 ----------------

    def _cap109_project(self, tag, client=None):
        # 会话要建 worktree，空仓库（无提交）起不了——与 _cap104_project 的差别就是先落一个初始提交
        client = client or self.api
        path = self.workspace / ("project-" + uuid.uuid4().hex)
        path.mkdir()
        env = dict(os.environ, GIT_AUTHOR_NAME="e2e", GIT_AUTHOR_EMAIL="e2e@t",
                   GIT_COMMITTER_NAME="e2e", GIT_COMMITTER_EMAIL="e2e@t")
        subprocess.run(["git", "init", "--initial-branch=master", str(path)],
                       check=True, capture_output=True)
        (path / "README.md").write_text("# e2e " + tag + "\n", encoding="utf-8")
        subprocess.run(["git", "add", "."], cwd=path, check=True, capture_output=True)
        subprocess.run(["git", "commit", "-m", "init"], cwd=path, check=True,
                       capture_output=True, env=env)
        project = client.request("POST", "/projects", {
            "name": "e2e-active-" + tag, "path": path.as_posix(),
            "defaultBranch": "master", "tags": ["e2e"], "status": "ACTIVE"})
        self.addCleanup(self.api.request, "DELETE", "/projects/" + project["id"])
        return project["id"]

    def _cap109_wait_status(self, session_id, expected, timeout=90):
        deadline = time.monotonic() + timeout
        while True:
            session = self.api.request("GET", "/sessions/" + session_id)
            if session["status"] in expected:
                return session
            self.assertLess(time.monotonic(), deadline,
                            f"session {session_id} stuck at {session['status']}, expect {expected}")
            time.sleep(1)

    def _cap109_active_ids(self):
        listed = self.api.request(
            "GET", "/sessions?statuses=RUNNING,WAITING_INPUT,WAITING_AUTH")
        for item in listed["items"]:
            self.assertIn(item["status"], ("RUNNING", "WAITING_INPUT", "WAITING_AUTH"),
                          "statuses 过滤混入非活跃会话")
        return {item["id"] for item in listed["items"]}

    def test_global_active_sessions_statuses_filter(self):
        # 两个项目各建一个会话（fake runner 显式指定节点），全局多状态清单同时命中两者；
        # suspend → 从活跃清单消失，resume → 回来，kill → 终结态不再出现。
        project_a = self._cap109_project("a")
        project_b = self._cap109_project("b")
        node_id = self._cap104_start_runner("e2e-active-" + uuid.uuid4().hex[:8])

        def create(project_id, tag):
            session = self.api.request("POST", "/sessions", {
                "taskSpec": f"e2e-global-active-{tag}", "projectId": project_id,
                "agentNodeId": str(node_id)})
            self.addCleanup(self.api.request, "DELETE", "/sessions/" + session["id"])
            return session["id"]

        session_a = create(project_a, "a")
        session_b = create(project_b, "b")
        self._cap109_wait_status(session_a, ("RUNNING", "WAITING_INPUT", "WAITING_AUTH"))
        self._cap109_wait_status(session_b, ("RUNNING", "WAITING_INPUT", "WAITING_AUTH"))

        ids = self._cap109_active_ids()
        self.assertIn(session_a, ids)
        self.assertIn(session_b, ids)

        self.api.request("POST", f"/sessions/{session_a}/suspend")
        self._cap109_wait_status(session_a, ("SUSPENDED",))
        ids = self._cap109_active_ids()
        self.assertNotIn(session_a, ids)
        self.assertIn(session_b, ids)

        self.api.request("POST", f"/sessions/{session_a}/resume")
        self._cap109_wait_status(session_a, ("RUNNING", "WAITING_INPUT", "WAITING_AUTH"))
        self.assertIn(session_a, self._cap109_active_ids())

        self.api.request("POST", f"/sessions/{session_a}/kill")
        self._cap109_wait_status(session_a, ("TERMINATED",))
        self.assertNotIn(session_a, self._cap109_active_ids())

    def test_core_authorization_boundaries(self):
        # CAP-108 M1：应用 Service 边界统一授权——ACTION 表达式 / VIEWER 只读底线 /
        # 项目成员写范围（CAP-62）/ OWNER_ONLY 在引擎一处判定，不再各自为政
        from support import Api
        code = "E2E_" + uuid.uuid4().hex[:8].upper()
        role = self.api.request("POST", "/auth/roles", {"code": code.lower(), "name": "E2E 核心授权",
                                                       "description": "临时角色", "baseRole": "DEVELOPER"})
        self.assertEqual(code, role["code"])
        self.addCleanup(self._ensure_role_absent, code)
        username = "e2e-authz-" + uuid.uuid4().hex[:10]
        password = "e2e-" + uuid.uuid4().hex
        self.api.request("POST", "/auth/users", {"username": username, "password": password,
                                                 "role": code})
        self.addCleanup(self._ensure_user_absent, username)
        client = Api(self.api.base)
        client.login(username, password)

        # 建项目走 CAP-103 既有过滤器（M1 未纳入操作目录）：预授 create-project
        self.api.request("PUT", "/auth/menus/grants",
                         {"role": code, "menuKeys": ["admin.projects.action.create-project"]})

        # 自建项目：创建者自动落 OWNER 成员行（CAP-62 FR-01）
        path = self.workspace / ("project-" + uuid.uuid4().hex)
        path.mkdir()
        subprocess.run(["git", "init", "--initial-branch=master", str(path)],
                       check=True, capture_output=True)
        own = client.request("POST", "/projects", {
            "name": "e2e-authz-own", "path": path.as_posix(), "defaultBranch": "master",
            "tags": ["e2e"], "status": "ACTIVE"})
        self.addCleanup(self.api.request, "DELETE", "/projects/" + own["id"])
        own_reqs = f"/projects/{own['id']}/requirements"

        # ACTION 未授予：即使项目 OWNER / 本人归属也被核心授权拒绝（403）
        client.request("POST", own_reqs, {"title": "未授权创建"}, expected=403)
        client.request("POST", "/worklog/entries", {
            "workDate": "2026-11-04", "title": "未授权条目", "entryType": "DEV",
            "hours": 1.0}, expected=403)
        # 授予 requirement.create / worklog manage-entry 的 ACTION 后放行（create-project 保留）
        self.api.request("PUT", "/auth/menus/grants",
                         {"role": code, "menuKeys": ["admin.projects.action.create-project",
                                                     "project.requirements.action.create",
                                                     "top.worklog.action.manage-entry"]})
        req = client.request("POST", own_reqs, {"title": "授权后创建"})
        self.assertEqual("REQ-1", req["code"])

        # CAP-62 资源范围：PUBLIC 项目非成员可读不可写（SCOPE_DENIED 403）
        admin_path = self.workspace / ("project-" + uuid.uuid4().hex)
        admin_path.mkdir()
        subprocess.run(["git", "init", "--initial-branch=master", str(admin_path)],
                       check=True, capture_output=True)
        other = self.api.request("POST", "/projects", {
            "name": "e2e-authz-other", "path": admin_path.as_posix(), "defaultBranch": "master",
            "tags": ["e2e"], "status": "ACTIVE"})
        self.addCleanup(self.api.request, "DELETE", "/projects/" + other["id"])
        client.request("POST", f"/projects/{other['id']}/requirements",
                       {"title": "非成员写"}, expected=403)
        self.assertIn("items", client.request("GET", f"/projects/{other['id']}/requirements"))

        # OWNER_ONLY：本人工作日志可建（归属=服务端身份）
        entry = client.request("POST", "/worklog/entries", {
            "workDate": "2026-11-04", "title": "e2e 条目", "entryType": "DEV", "hours": 1.0})
        self.assertTrue(entry["id"])

        # VIEWER 只读底线：baseRole 降级后，即使有 ACTION + 项目 OWNER 也写不动
        self.api.request("PUT", "/auth/roles/" + code, {"name": "E2E 核心授权", "baseRole": "VIEWER"})
        client.login(username, password)
        client.request("POST", own_reqs, {"title": "viewer 写"}, expected=403)
        client.request("POST", "/worklog/entries", {
            "workDate": "2026-11-04", "title": "viewer 条目", "entryType": "DEV",
            "hours": 1.0}, expected=403)
        self.assertIn("items", client.request("GET", own_reqs))

    # ---------------- CAP-62 数据权限：项目归属闭环 / 非成员只读 / 定向通知 ----------------

    def _cap62_user(self, tag, menu_keys):
        """造 DEVELOPER 底子用户并按需授予 ACTION，返回 (username, 已登录 client)。"""
        from support import Api
        code = "E2E_" + uuid.uuid4().hex[:8].upper()
        role = self.api.request("POST", "/auth/roles", {"code": code.lower(),
                                                       "name": "E2E 数据权限-" + tag,
                                                       "description": "临时角色", "baseRole": "DEVELOPER"})
        self.assertEqual(code, role["code"])
        self.addCleanup(self._ensure_role_absent, code)
        username = "e2e-dp-" + tag + "-" + uuid.uuid4().hex[:8]
        password = "e2e-" + uuid.uuid4().hex
        self.api.request("POST", "/auth/users", {"username": username, "password": password,
                                                 "role": code})
        self.addCleanup(self._ensure_user_absent, username)
        if menu_keys:
            self.api.request("PUT", "/auth/menus/grants", {"role": code, "menuKeys": menu_keys})
        client = Api(self.api.base)
        client.login(username, password)
        return username, client

    def _cap62_project(self, tag):
        path = self.workspace / ("project-" + uuid.uuid4().hex)
        path.mkdir()
        subprocess.run(["git", "init", "--initial-branch=master", str(path)],
                       check=True, capture_output=True)
        project = self.api.request("POST", "/projects", {
            "name": "e2e-dp-" + tag + "-" + uuid.uuid4().hex[:6], "path": path.as_posix(),
            "defaultBranch": "master", "tags": ["e2e"], "status": "ACTIVE"})
        self.addCleanup(self.api.request, "DELETE", "/projects/" + project["id"])
        return project["id"]

    def test_private_project_membership_lifecycle(self):
        # CAP-62 FR-02/03 私有项目闭环：非成员列表不可见、详情与写一律 404（不暴露存在性）；
        # 加成员后可见可写（writable 标记翻转，FR-05 的数据源），移除成员后重新隐身。
        username, client = self._cap62_user("priv", ["project.requirements.action.create"])
        pid = self._cap62_project("private")
        self.api.request("PUT", f"/projects/{pid}/visibility", {"visibility": "PRIVATE"})
        self.assertEqual("PRIVATE", self.api.request("GET", f"/projects/{pid}")["visibility"])

        self.assertNotIn(pid, {p["id"] for p in client.request("GET", "/projects")})
        client.request("GET", f"/projects/{pid}", expected=404)
        client.request("POST", f"/projects/{pid}/requirements",
                       {"title": "非成员写私有项目"}, expected=404)

        self.api.request("POST", f"/projects/{pid}/members", {"username": username})
        self.assertIn(pid, {p["id"] for p in client.request("GET", "/projects")})
        detail = client.request("GET", f"/projects/{pid}")
        self.assertEqual("PRIVATE", detail["visibility"])
        self.assertTrue(detail["writable"], "成员视图 writable 应为 true")
        req = client.request("POST", f"/projects/{pid}/requirements", {"title": "成员可写"})
        self.assertEqual("REQ-1", req["code"])

        self.api.request("DELETE", f"/projects/{pid}/members/{username}")
        client.request("GET", f"/projects/{pid}", expected=404)
        self.assertNotIn(pid, {p["id"] for p in client.request("GET", "/projects")})

    def test_public_project_non_member_readonly(self):
        # CAP-62 FR-03/05：PUBLIC 项目非成员可读（writable=false）不可写——
        # 写操作 403 且带「联系项目 OWNER 添加成员」引导；成员管理面对非成员同样关闭。
        username, client = self._cap62_user("pub", ["project.requirements.action.create"])
        pid = self._cap62_project("public")
        self.assertEqual("PUBLIC", self.api.request("GET", f"/projects/{pid}")["visibility"])

        detail = client.request("GET", f"/projects/{pid}")
        self.assertFalse(detail["writable"], "非成员视图 writable 应为 false")
        self.assertIn(pid, {p["id"] for p in client.request("GET", "/projects")})
        self.assertIn("items", client.request("GET", f"/projects/{pid}/requirements"))
        err = client.request("POST", f"/projects/{pid}/requirements",
                             {"title": "非成员写公开项目"}, expected=403)
        self.assertIn("仅项目成员可写", err["message"])
        client.request("POST", f"/projects/{pid}/members",
                       {"username": username}, expected=403)

    def test_targeted_notification_cross_user_hidden(self):
        # CAP-62 FR-04 + CAP-108 M2 OWNER_ONLY：成员变更发定向站内信（仅当事人可见）；
        # 他人（含 ADMIN，OWNER_ONLY 不因 ADMIN 扩展）标读一律 404，本人可标读。
        username, client = self._cap62_user("notice", [])
        pid = self._cap62_project("notice")
        self.api.request("POST", f"/projects/{pid}/members", {"username": username})

        deadline = time.monotonic() + 15
        note = None
        while note is None:
            notes = client.request("GET", "/notifications")
            hits = [n for n in notes if n.get("recipient") == username
                    and "你已加入项目" in (n.get("title") or "")]
            if hits:
                note = hits[0]
                break
            self.assertLess(time.monotonic(), deadline, "成员变更定向通知未送达当事人")
            time.sleep(0.5)
        self.assertEqual(pid + ":" + username, note["entityId"])

        self.assertNotIn(note["id"],
                         {n["id"] for n in self.api.request("GET", "/notifications")})
        self.api.request("POST", f"/notifications/{note['id']}/read", expected=404)

        client.request("POST", f"/notifications/{note['id']}/read")
        after = next(n for n in client.request("GET", "/notifications") if n["id"] == note["id"])
        self.assertIsNotNone(after["readAt"])

    # ---------------- CAP-127 通知用户隔离 ----------------

    def test_notification_user_isolation(self):
        # 项目事件只扇出有效成员；个人会话只归创建者；平台事件只归管理员；偏好与 WS 均按连接用户隔离。
        a_user, a_client = self._cap62_user("nia", [
            "admin.projects.action.create-project",
            "project.requirements.action.create",
            "project.requirements.action.manage-workitem",
            "project.sessions.action.create",
        ])
        b_user, b_client = self._cap62_user("nib", [])
        c_user, c_client = self._cap62_user("nic", [])
        admin_user = self.api.request("GET", "/auth/me")["username"]
        pid = self._cap109_project("notification-isolation", client=a_client)

        def wait_note(client, predicate, message):
            deadline = time.monotonic() + 20
            while True:
                for note in client.request("GET", "/notifications"):
                    if predicate(note):
                        return note
                self.assertLess(time.monotonic(), deadline, message)
                time.sleep(0.25)

        def visible_ids(client):
            return {n["id"] for n in client.request("GET", "/notifications")}

        # B 的定向成员通知先落行，供 A 的 WS 快照做反向断言。
        self.api.request("POST", f"/projects/{pid}/members", {"username": b_user})
        b_membership = wait_note(
            b_client,
            lambda n: n.get("recipient") == b_user and n.get("entityId") == pid + ":" + b_user,
            "B 未收到项目成员定向通知")

        # 真实个人域事件：A 在自己项目上起 fake-runner 会话，SESSION_STARTED 只归 A。
        node = self._cap104_start_runner("e2e-notice-" + uuid.uuid4().hex[:8])
        session = a_client.request("POST", "/sessions", {
            "projectId": pid, "taskSpec": "e2e notification user isolation", "agentNodeId": str(node)})
        session_id = session["id"]
        self.addCleanup(self.api.request, "DELETE", "/sessions/" + session_id)
        personal = wait_note(
            a_client,
            lambda n: n.get("eventType") == "SESSION_STARTED" and n.get("entityId") == session_id,
            "A 未收到本人 SESSION_STARTED 通知")
        self.assertEqual(a_user, personal["recipient"])
        for client in (b_client, c_client, self.api):
            self.assertNotIn(personal["id"], visible_ids(client), "个人会话通知串到了其他用户")

        requirement = a_client.request("POST", f"/projects/{pid}/requirements",
                                       {"title": "通知隔离项目扇出"})
        # 另一个 admin 项目只用于在 A 在线时再制造一条 B 的定向通知。
        other_pid = self._cap62_project("notice-ws")

        # 缺失/伪造 token 均在握手处 401；合法 query token 才升级 101。
        for bad_token in (None, "e2e-invalid-token"):
            query = "" if bad_token is None else "?access_token=" + urllib.parse.quote(bad_token)
            rejected = _SessionWebSocket(self.api.base, None,
                                         path="/ws/notifications/stream" + query, expected_status=401)
            rejected.close()
        ws = _SessionWebSocket(
            self.api.base, None,
            path="/ws/notifications/stream?access_token=" + urllib.parse.quote(a_client.token))
        self.addCleanup(ws.close)
        snapshot = ws.next_frame(timeout=10)
        self.assertEqual("snapshot", snapshot["type"])
        for note in snapshot["notifications"]:
            self.assertIn(note.get("recipient"), (None, a_user), "WS 快照混入他人定向通知")
        snapshot_ids = {n["id"] for n in snapshot["notifications"]}
        self.assertIn(personal["id"], snapshot_ids)
        self.assertNotIn(b_membership["id"], snapshot_ids)

        def drain_to_pong():
            # ping 是读屏障：此前若错误推入他人定向帧，必在 pong 前被读到。
            ws.send_json({"type": "ping"})
            while True:
                frame = ws.next_frame(timeout=5)
                if frame.get("type") == "pong":
                    return
                if frame.get("type") == "notification":
                    self.assertIn(frame["notification"].get("recipient"), (None, a_user),
                                  "A 的 WS 收到他人定向帧")

        self.api.request("POST", f"/projects/{other_pid}/members", {"username": b_user})
        wait_note(b_client,
                  lambda n: n.get("entityId") == other_pid + ":" + b_user,
                  "B 未收到第二条成员定向通知")
        drain_to_pong()

        # 平台级 emit 只落管理员行，且不能实时推到 A。
        marker = uuid.uuid4().hex[:10]
        platform = self.api.request("POST", "/notifications/emit", {
            "eventType": "E2E_PLATFORM_" + marker,
            "title": "平台通知隔离 " + marker,
            "body": "CAP-127", "level": "P2", "entityType": "TEST", "entityId": "em-" + marker})
        self.assertEqual(admin_user, platform["recipient"])
        drain_to_pong()

        # 项目事件在 A 在线时导入：A 收本人实时帧，A/B 各落一行，C 与非成员 admin 不可见且标读 404。
        plan = json.dumps([{"type": "DEVELOPMENT", "title": "通知隔离工作单元",
                            "spec": "e2e", "dependsOn": []}])
        a_client.request(
            "POST", f"/projects/{pid}/requirements/{requirement['id']}/work-items/import-plan",
            {"content": plan})
        live = None
        deadline = time.monotonic() + 15
        while live is None:
            frame = ws.next_frame(timeout=max(0.1, deadline - time.monotonic()))
            if frame.get("type") != "notification":
                self.assertLess(time.monotonic(), deadline, "等待 A 的项目通知实时帧超时")
                continue
            note = frame["notification"]
            self.assertIn(note.get("recipient"), (None, a_user), "项目扇出实时帧串号")
            if (note.get("eventType") or "").lower() == "flow.plan.import" \
                    and note.get("entityId") == requirement["id"]:
                live = note
        self.assertEqual(a_user, live["recipient"])
        a_project = wait_note(a_client, lambda n: n["id"] == live["id"], "A 的项目通知未落行")
        b_project = wait_note(
            b_client,
            lambda n: (n.get("eventType") or "").lower() == "flow.plan.import"
                      and n.get("entityId") == requirement["id"],
            "B 未收到项目成员扇出通知")
        self.assertEqual(a_user, a_project["recipient"])
        self.assertEqual(b_user, b_project["recipient"])
        self.assertNotEqual(a_project["id"], b_project["id"], "项目扇出应逐人落行")
        for client in (c_client, self.api):
            ids = visible_ids(client)
            self.assertNotIn(a_project["id"], ids)
            self.assertNotIn(b_project["id"], ids)
            self.assertNotIn(b_membership["id"], ids)
        for client in (a_client, b_client, c_client):
            self.assertNotIn(platform["id"], visible_ids(client), "平台通知只能发管理员")
        self.assertIn(platform["id"], visible_ids(self.api))
        c_client.request("POST", f"/notifications/{a_project['id']}/read", expected=404)
        self.api.request("POST", f"/notifications/{a_project['id']}/read", expected=404)
        a_client.request("POST", f"/notifications/{a_project['id']}/read")

        # 防打扰偏好按用户名保存：A 改免打扰/静默，B 与 admin 保持原值。
        a_original = a_client.request("GET", "/notification-prefs")
        b_original = b_client.request("GET", "/notification-prefs")
        admin_original = self.api.request("GET", "/notification-prefs")
        self.addCleanup(a_client.request, "PUT", "/notification-prefs", a_original)
        a_client.request("PUT", "/notification-prefs", {
            "mutes": {"eventTypes": ["FLOW_PLAN_IMPORT"], "entityIds": ["e2e-entity"]},
            "quietStart": "23:00", "quietEnd": "07:00", "perSessionSilence": [session_id]})
        a_prefs = a_client.request("GET", "/notification-prefs")
        self.assertEqual("23:00", a_prefs["quietStart"])
        self.assertEqual("07:00", a_prefs["quietEnd"])
        self.assertEqual(["FLOW_PLAN_IMPORT"], a_prefs["mutes"]["eventTypes"])
        self.assertEqual([session_id], a_prefs["perSessionSilence"])
        self.assertEqual(b_original, b_client.request("GET", "/notification-prefs"))
        self.assertEqual(admin_original, self.api.request("GET", "/notification-prefs"))

    # ---------------- CAP-66 安全扫描（mock 引擎 + 真 runner + 真上传链路） ----------------

    def _sec_start_runner(self, name, project_id, work_dir, bin_dirs):
        """起真 runner：项目工作区映射 + scan.<engine>.path 注入 mock 工具目录 + exec 白名单。"""
        node_id, token = self._cap104_issue_node(name)
        folder = self.workspace / ("runner-" + uuid.uuid4().hex[:8])
        folder.mkdir()
        jar_source = ROOT / "devmind-agent-runner" / "target" / "devmind-agent-runner.jar"
        self.assertTrue(jar_source.is_file(),
                        "runner jar missing; build with mvn -q install -DskipTests")
        jar = folder / "devmind-agent-runner.jar"
        shutil.copy2(jar_source, jar)
        java = shutil.which("java")
        bash = shutil.which("bash")
        curl = shutil.which("curl")
        self.assertTrue(java and bash and curl, "java/bash/curl must be on PATH")
        parsed = urllib.parse.urlsplit(self.api.base)
        port = parsed.port or (443 if parsed.scheme == "https" else 80)
        ws_scheme = "wss" if parsed.scheme == "https" else "ws"
        config = folder / "agent.properties"
        config.write_text("\n".join([
            f"serverUrl={ws_scheme}://{parsed.hostname}:{port}/ws/agent",
            f"token={token}",
            "executor=fake",
            "execAllowlist=dependency-check,curl,mvn,gradle,semgrep,mkdir,gitleaks",
            f"execShell={Path(bash).as_posix()}",
            f"workDir={(folder / 'work').as_posix()}",
            f"project.{project_id}={work_dir.as_posix()}",
            f"scan.sca.path={bin_dirs['sca'].as_posix()}",
            f"scan.sast.path={bin_dirs['sast'].as_posix()}",
            f"scan.secrets.path={bin_dirs['secrets'].as_posix()}",
            f"workspaceRoot={(folder / 'workspaces').as_posix()}",
            f"worklogRoot={(folder / 'worklog').as_posix()}",
            "gitProxyEnabled=false",
            "maxConcurrent=4",
            "gcInitialDelayMinutes=600",
            "gcIntervalMinutes=600",
            "partialMessages=false",
        ]) + "\n", encoding="utf-8")
        env = os.environ.copy()
        env["PATH"] = str(Path(bash).parent) + os.pathsep + env.get("PATH", "")
        log = (folder / "runner.log").open("w", encoding="utf-8")
        proc = subprocess.Popen([java, "-jar", str(jar), str(config)], cwd=folder, env=env,
                                stdout=log, stderr=subprocess.STDOUT,
                                start_new_session=os.name != "nt")
        stopped = {"value": False}

        def stop():
            if stopped["value"]:
                return
            stopped["value"] = True
            try:
                if os.name == "nt":
                    subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"],
                                   capture_output=True)
                    proc.wait(timeout=15)
                else:
                    try:
                        os.killpg(proc.pid, signal.SIGTERM)
                        proc.wait(timeout=10)
                    except ProcessLookupError:
                        pass
                    except subprocess.TimeoutExpired:
                        os.killpg(proc.pid, signal.SIGKILL)
                        proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                proc.kill()
            finally:
                log.close()

        self.addCleanup(stop)
        deadline = time.monotonic() + 90
        while True:
            nodes = self.api.request("GET", "/agent-nodes")
            node = next((n for n in nodes if str(n["id"]) == node_id), None)
            if node and node.get("status") == "ONLINE" and (node.get("protocolVersion") or 0) >= 24:
                return node_id
            self.assertIsNone(proc.poll(), "runner exited before ONLINE; see tmp runner.log")
            self.assertLess(time.monotonic(), deadline, "runner did not reach ONLINE within 90s")
            time.sleep(1)

    @staticmethod
    def _sec_write_tool(directory, name, body):
        path = directory / name
        path.write_text(body, encoding="utf-8", newline="\n")
        os.chmod(path, 0o755)

    def _sec_wait_scan(self, scan_id, timeout=240):
        deadline = time.monotonic() + timeout
        while True:
            detail = self.api.request("GET", f"/security/scans/{scan_id}")
            if detail["scan"]["status"] in ("SUCCESS", "FAILED", "CANCELED"):
                return detail
            self.assertLess(time.monotonic(), deadline,
                            f"scan {scan_id} not finished in {timeout}s: {detail['scan']}")
            time.sleep(2)

    @staticmethod
    def _sec_sca_report(with_junit, with_log4j):
        deps = [
            {"fileName": "internal-lib-1.0.0.jar",
             "packages": [{"id": "pkg:maven/com.apusic/internal-lib@1.0.0"}],
             "vulnerabilities": [{"name": "CVE-2023-00001", "source": "NVD",
                                  "cvssv3": {"baseScore": 7.5, "attackVector": "NETWORK"},
                                  "description": "internal noise", "cwes": ["CWE-89"]}]},
            {"fileName": "commons-text-1.9.jar", "scope": "compile",
             "packages": [{"id": "pkg:maven/org.apache.commons/commons-text@1.9"}],
             "vulnerabilities": [{"name": "CVE-2022-42889", "source": "NVD",
                                  "cvssv3": {"baseScore": 9.8, "attackVector": "NETWORK"},
                                  "description": "Text4Shell", "cwes": ["CWE-94"],
                                  "vulnerableSoftware": [{"software": {
                                      "id": "cpe:2.3:a:apache:commons-text:*:*:*:*:*:*:*:*",
                                      "versionEndExcluding": "1.10.0"}}]}]},
            {"fileName": "okio-2.8.0.jar",
             "packages": [{"id": "pkg:maven/com.squareup.okio/okio@2.8.0"}],
             "vulnerabilities": [{"name": "CVE-2023-3635", "source": "NVD",
                                  "cvssv3": {"baseScore": 5.9},
                                  "description": "GzipSource DoS", "cwes": []}]},
        ]
        if with_junit:
            deps.append({"fileName": "junit-4.12.jar", "scope": "test",
                         "packages": [{"id": "pkg:maven/junit/junit@4.12"}],
                         "vulnerabilities": [{"name": "CVE-2020-15250", "source": "NVD",
                                              "cvssv3": {"baseScore": 4.4},
                                              "description": "TemporaryFolder 信息泄露", "cwes": []}]})
        if with_log4j:
            deps.append({"fileName": "log4j-core-2.14.1.jar",
                         "packages": [{"id": "pkg:maven/org.apache.logging.log4j/log4j-core@2.14.1"}],
                         "vulnerabilities": [{"name": "CVE-2021-44228", "source": "NVD",
                                              "cvssv3": {"baseScore": 10.0, "attackVector": "NETWORK"},
                                              "description": "Log4Shell", "cwes": ["CWE-502"],
                                              "vulnerableSoftware": [{"software": {
                                                  "id": "cpe:2.3:a:apache:log4j:*:*:*:*:*:*:*:*",
                                                  "versionStartIncluding": "2.0",
                                                  "versionEndExcluding": "2.15.0"}}]}]})
        return json.dumps({"dependencies": deps})

    def test_security_scan_pipeline(self):
        # CAP-66 §9：mock 引擎（读工作区 .devmind-mock/ 的罐装报告）+ 真 runner + 真上传/归一化链路。
        # 覆盖：白名单过滤计数、引入链回填（direct/transitive/depPath）、test scope 默认不进列表、
        # 密钥脱敏、修复建议（UPGRADE_DIRECT）、二次扫描 diff（SUPPRESSED/EXISTING/FIXED/NEW）、
        # 报告附件与导出、引擎子状态、toolcheck。
        secret = "AKIAIOSFODNN7EXAMPLE"
        sast_report = json.dumps({"version": "2.1.0", "runs": [
            {"tool": {"driver": {"name": "semgrep", "rules": [
                {"id": "java.lang.security.audit.sqli"},
                {"id": "java.lang.security.weak-crypto"}]}},
             "results": [
                 {"ruleId": "java.lang.security.audit.sqli", "level": "error",
                  "message": {"text": "SQL 注入风险"},
                  "locations": [{"physicalLocation": {
                      "artifactLocation": {"uri": "src/main/java/com/example/App.java"},
                      "region": {"startLine": 42, "snippet": {"text": "stmt.executeQuery(sql)"}}}}]},
                 {"ruleId": "java.lang.security.weak-crypto", "level": "warning",
                  "message": {"text": "弱哈希 MD5"},
                  "locations": [{"physicalLocation": {
                      "artifactLocation": {"uri": "src/main/java/com/example/Crypto.java"},
                      "region": {"startLine": 10, "snippet": {"text": "md5.digest()"}}}}]}]}]})
        secrets_report = json.dumps({"version": "2.1.0", "runs": [
            {"tool": {"driver": {"name": "gitleaks", "rules": [{"id": "aws-access-token"}]}},
             "results": [
                 {"ruleId": "aws-access-token", "level": "error",
                  "message": {"text": "AWS Access Key detected"},
                  "locations": [{"physicalLocation": {
                      "artifactLocation": {"uri": "config/keys.txt"},
                      "region": {"startLine": 3, "snippet": {"text": secret}}}}]}]}]})
        dep_tree = "\n".join([
            "com.example:app:jar:1.0.0",
            "+- org.apache.commons:commons-text:jar:1.9:compile",
            "|  +- com.squareup.okio:okio:jar:2.8.0:compile",
            "+- junit:junit:jar:4.12:test",
            "\\- org.apache.logging.log4j:log4j-core:jar:2.14.1:compile",
        ])

        # 项目（本地 git 库，CAP-02 建项目自动注册主库）
        proj_path = self.workspace / ("sec-proj-" + uuid.uuid4().hex[:8])
        proj_path.mkdir()
        subprocess.run(["git", "init", "--initial-branch=master", str(proj_path)],
                       check=True, capture_output=True)
        project = self.api.request("POST", "/projects", {
            "name": "e2e-security-" + uuid.uuid4().hex[:8], "path": proj_path.as_posix(),
            "defaultBranch": "master", "tags": ["e2e"], "status": "ACTIVE"})
        project_id = project["id"]
        self.addCleanup(self.api.request, "DELETE", "/projects/" + project_id)

        # runner 项目工作区：pom.xml 触发 SCA 依赖树采集分支；.devmind-mock/ 为罐装报告源
        work = self.workspace / ("sec-work-" + uuid.uuid4().hex[:8])
        mock_src = work / ".devmind-mock"
        mock_src.mkdir(parents=True)
        (work / "pom.xml").write_text("<project/>", encoding="utf-8")
        (mock_src / "sca-report.json").write_text(
            self._sec_sca_report(with_junit=True, with_log4j=False), encoding="utf-8")
        (mock_src / "sast-report.sarif").write_text(sast_report, encoding="utf-8")
        (mock_src / "secrets-report.sarif").write_text(secrets_report, encoding="utf-8")
        (mock_src / "dep-tree.txt").write_text(dep_tree, encoding="utf-8")

        # mock 引擎（SCA 目录附带 mock mvn 产出依赖树）
        bin_sca = self.workspace / ("bin-sca-" + uuid.uuid4().hex[:8])
        bin_sast = self.workspace / ("bin-sast-" + uuid.uuid4().hex[:8])
        bin_secrets = self.workspace / ("bin-secrets-" + uuid.uuid4().hex[:8])
        for d in (bin_sca, bin_sast, bin_secrets):
            d.mkdir()
        self._sec_write_tool(bin_sca, "dependency-check", """#!/usr/bin/env bash
if [ "$1" = "--version" ]; then echo "Dependency-Check version 0.0.0-e2e"; exit 0; fi
out=""
prev=""
for a in "$@"; do
  if [ "$prev" = "--out" ]; then out="$a"; fi
  prev="$a"
done
mkdir -p "$out"
cp .devmind-mock/sca-report.json "$out/dependency-check-report.json"
echo "<html>e2e</html>" > "$out/dependency-check-report.html"
""")
        self._sec_write_tool(bin_sca, "mvn", """#!/usr/bin/env bash
for a in "$@"; do
  case "$a" in
    -DoutputFile=*) cp .devmind-mock/dep-tree.txt "${a#-DoutputFile=}" ;;
  esac
done
exit 0
""")
        self._sec_write_tool(bin_sast, "semgrep", """#!/usr/bin/env bash
if [ "$1" = "--version" ]; then echo "0.0.0-e2e"; exit 0; fi
out=""
prev=""
for a in "$@"; do
  if [ "$prev" = "--output" ]; then out="$a"; fi
  prev="$a"
done
cp .devmind-mock/sast-report.sarif "$out"
exit 1
""")
        self._sec_write_tool(bin_secrets, "gitleaks", """#!/usr/bin/env bash
if [ "$1" = "version" ]; then echo "0.0.0-e2e"; exit 0; fi
out=""
prev=""
for a in "$@"; do
  if [ "$prev" = "--report-path" ]; then out="$a"; fi
  prev="$a"
done
cp .devmind-mock/secrets-report.sarif "$out"
exit 1
""")
        node_id = self._sec_start_runner("e2e-security-" + uuid.uuid4().hex[:8],
                                         project_id, work,
                                         {"sca": bin_sca, "sast": bin_sast, "secrets": bin_secrets})

        # 工具自检（ADMIN）：三引擎 --version 真跑
        checks = self.api.request("POST", f"/security/nodes/{node_id}/toolcheck")
        self.assertEqual(3, len(checks))
        for item in checks:
            self.assertTrue(item["ok"], f"toolcheck {item['engine']}: {item['output']}")

        # 项目白名单：内部 groupId 前缀
        self.api.request("PUT", f"/security/projects/{project_id}/config",
                         {"internalGroupPrefixes": "com.apusic"})
        cfg = self.api.request("GET", f"/security/projects/{project_id}/config")
        self.assertIn("com.apusic", cfg["effectivePrefixes"])

        # ---- 扫描 1：全引擎
        scan1 = self.api.request("POST", f"/security/scans?projectId={project_id}",
                                 {"engines": ["sca", "sast", "secrets"], "agentNodeId": node_id})
        d1 = self._sec_wait_scan(scan1["id"])
        self.assertEqual("SUCCESS", d1["scan"]["status"], d1["scan"].get("errorMessage"))
        self.assertEqual("SUCCESS", d1["engineStatus"]["sca"]["status"])
        self.assertEqual("SUCCESS", d1["engineStatus"]["sast"]["status"])
        self.assertEqual("SUCCESS", d1["engineStatus"]["secrets"]["status"])
        formats = {(r["engine"], r["format"]) for r in d1["reports"]}
        self.assertIn(("sca", "json"), formats)
        self.assertIn(("sca", "html"), formats)
        self.assertIn(("sca", "deptree"), formats)
        self.assertIn(("sast", "sarif"), formats)
        self.assertIn(("secrets", "sarif"), formats)
        # 白名单过滤计数：com.apusic 内部构件被滤
        self.assertEqual(1, d1["scan"]["filteredCount"])

        all1 = self.api.request("GET", f"/security/scans/{scan1['id']}/findings"
                                       "?status=ALL&includeTestScope=true")
        self.assertNotIn(secret, json.dumps(all1, ensure_ascii=False), "密钥原文泄漏进发现响应")
        by_cve = {json.loads(f["detailJson"]).get("cve"): f for f in all1 if f["engine"] == "sca"}
        self.assertNotIn("CVE-2023-00001", by_cve, "白名单构件未过滤")
        ct = by_cve["CVE-2022-42889"]
        ct_detail = json.loads(ct["detailJson"])
        self.assertEqual("NEW", ct["status"])
        self.assertEqual("CRITICAL", ct["severity"])
        self.assertTrue(ct["directDep"])
        self.assertEqual("org.apache.commons:commons-text", ct_detail["depPath"])
        self.assertEqual("UPGRADE_DIRECT", ct_detail["remediation"]["action"])
        self.assertEqual("1.10.0", ct_detail["remediation"]["recommendedVersion"])
        okio = by_cve["CVE-2023-3635"]
        self.assertEqual("MEDIUM", okio["severity"])
        self.assertFalse(okio["directDep"])
        self.assertEqual("org.apache.commons:commons-text > com.squareup.okio:okio",
                         json.loads(okio["detailJson"])["depPath"])
        junit = by_cve["CVE-2020-15250"]
        self.assertEqual("test", junit["depScope"])
        # 默认查询滤 test scope
        default1 = self.api.request("GET", f"/security/scans/{scan1['id']}/findings")
        self.assertNotIn("CVE-2020-15250",
                         {json.loads(f["detailJson"]).get("cve") for f in default1})
        # SAST 两条 + 脱敏密钥一条
        sast_rules = {f["ruleId"]: f for f in all1 if f["engine"] == "sast"}
        self.assertEqual("HIGH", sast_rules["java.lang.security.audit.sqli"]["severity"])
        self.assertEqual("MEDIUM", sast_rules["java.lang.security.weak-crypto"]["severity"])
        secrets_rows = [f for f in all1 if f["engine"] == "secrets"]
        self.assertEqual(1, len(secrets_rows))
        # 脱敏红线：脱敏后内容只进 codeHash 哈希，响应任何字段都不得带原文（上方已全量断言），
        # detailJson 也不得回流 snippet 原文
        self.assertNotIn("snippet", json.loads(secrets_rows[0]["detailJson"]))

        # 抑制 commons-text（误报），供二扫 diff 断言 SUPPRESSED
        self.api.request("POST", "/security/suppressions",
                         {"findingId": ct["id"], "type": "FALSE_POSITIVE",
                          "reason": "e2e 误报：不使用 StringSubstitutor"})

        # ---- 扫描 2：换 v2 报告（去 junit、加 log4j）
        (mock_src / "sca-report.json").write_text(
            self._sec_sca_report(with_junit=False, with_log4j=True), encoding="utf-8")
        scan2 = self.api.request("POST", f"/security/scans?projectId={project_id}",
                                 {"engines": ["sca", "sast", "secrets"], "agentNodeId": node_id})
        d2 = self._sec_wait_scan(scan2["id"])
        self.assertEqual("SUCCESS", d2["scan"]["status"], d2["scan"].get("errorMessage"))
        all2 = self.api.request("GET", f"/security/scans/{scan2['id']}/findings"
                                       "?status=ALL&includeTestScope=true")
        self.assertNotIn(secret, json.dumps(all2, ensure_ascii=False))
        by_cve2 = {json.loads(f["detailJson"]).get("cve"): f for f in all2 if f["engine"] == "sca"}
        self.assertEqual("SUPPRESSED", by_cve2["CVE-2022-42889"]["status"], "抑制未在 diff 生效")
        self.assertEqual("EXISTING", by_cve2["CVE-2023-3635"]["status"])
        self.assertEqual("FIXED", by_cve2["CVE-2020-15250"]["status"])
        log4j = by_cve2["CVE-2021-44228"]
        self.assertEqual("NEW", log4j["status"])
        self.assertEqual("CRITICAL", log4j["severity"])
        self.assertEqual("org.apache.logging.log4j:log4j-core",
                         json.loads(log4j["detailJson"])["depPath"])
        # EXISTING 的 firstSeen 延续首扫
        self.assertEqual(scan1["id"], by_cve2["CVE-2023-3635"]["firstSeenScanId"])
        # 导出 CSV：行数与内容
        exported = self.api.request("GET", f"/security/scans/{scan2['id']}/export?format=csv")
        self.assertGreater(exported["count"], 0)
        csv_text = self.api.download(f"/attachments/{exported['attachmentId']}/raw").decode("utf-8")
        self.assertIn("CVE-2021-44228", csv_text)
        self.assertNotIn(secret, csv_text)

    def test_security_intel_admin(self):
        # 漏洞情报后台（/api/security/intel）：手工增改查删 + 过滤分页 + 统计。
        # 不触发真实 EPSS/KEV 同步（外网依赖），sync 端点只验冲突分支由单测覆盖。
        cve = "CVE-2099-" + uuid.uuid4().hex[:6].upper()
        created = self.api.request("POST", "/security/intel",
                                   {"cve": cve.lower(), "epssScore": 0.42,
                                    "epssPercentile": 0.9, "kev": True,
                                    "kevDueDate": "2026-12-01"})
        self.assertEqual(cve, created["cve"], "cve 未归一化为大写")
        self.assertTrue(created["kev"])

        def _cleanup_intel():
            try:
                self.api.request("DELETE", f"/security/intel/{cve}")
            except AssertionError:
                pass  # 用例末段已删除
        self.addCleanup(_cleanup_intel)

        # 重复建 → 409；非法分数 → 400
        self.api.request("POST", "/security/intel", {"cve": cve, "kev": False}, expected=409)
        self.api.request("POST", "/security/intel",
                         {"cve": cve + "X", "epssScore": 1.5}, expected=400)

        # 过滤：关键字 + KEV + EPSS 下限
        page = self.api.request("GET", "/security/intel?keyword="
                                + cve[8:].lower() + "&kev=true&epssMin=0.1")
        self.assertEqual([cve], [r["cve"] for r in page["items"]])
        self.assertGreaterEqual(page["total"], 1)
        empty = self.api.request("GET", f"/security/intel?keyword={cve}&epssMin=0.9")
        self.assertEqual(0, empty["total"])
        not_kev = self.api.request("GET", f"/security/intel?keyword={cve}&kev=false")
        self.assertEqual(0, not_kev["total"])

        # 编辑：分数改 0.5、KEV 撤标
        updated = self.api.request("PUT", f"/security/intel/{cve}",
                                   {"epssScore": 0.5, "epssPercentile": 0.95, "kev": False})
        self.assertEqual(0.5, updated["epssScore"])
        self.assertFalse(updated["kev"])
        self.api.request("PUT", "/security/intel/CVE-2099-NOPE", {"kev": False}, expected=404)

        # 统计（含 NVD 同步 running 标志，FR-10-5）
        stats = self.api.request("GET", "/security/intel/stats")
        self.assertGreaterEqual(stats["total"], 1)
        self.assertIn("epssSyncRunning", stats)
        self.assertIn("nvdSyncRunning", stats)

        # FR-10-6：同步开关设置（隔离环境 intel-enabled=false = 配置层硬关，优先级高于界面开关）
        settings = self.api.request("GET", "/security/intel/settings")
        self.assertFalse(settings["enabled"], "配置硬关时同步不得生效")
        self.assertFalse(settings["configEnabled"])
        self.assertIn("switchEnabled", settings)
        self.assertIn("updatedAt", settings)
        # 界面不得越过配置硬关开启同步；显式停止幂等且必须落库
        self.api.request("PUT", "/security/intel/settings", {"enabled": True}, expected=409)
        stopped = self.api.request("PUT", "/security/intel/settings", {"enabled": False})
        self.assertFalse(stopped["enabled"])
        self.assertFalse(stopped["switchEnabled"])
        self.assertIsNotNone(stopped["updatedAt"])
        reread = self.api.request("GET", "/security/intel/settings")
        self.assertFalse(reread["switchEnabled"], "停止设置须落库持久化（重启后保持）")
        self.api.request("PUT", "/security/intel/settings", {"enabled": False})  # 幂等重放
        self.api.request("PUT", "/security/intel/settings", {}, expected=400)   # 缺 enabled 400

        # FR-10-5/10-6：隔离环境 intel-enabled=false（且界面已停止），NVD 同步/补拉一律 409
        # （外网依赖不落 E2E；界面开关的停止/开启往返由 Java 单测覆盖）
        self.api.request("POST", "/security/intel/sync-nvd", expected=409)
        self.api.request("POST", f"/security/intel/{cve}/enrich", expected=409)

        # 删除 → 再删 404
        self.api.request("DELETE", f"/security/intel/{cve}")
        self.api.request("DELETE", f"/security/intel/{cve}", expected=404)

    # ---------------- CAP-112 Jira 手动关联 + REQ-27 同步自愈（jira-mock） ----------------

    def _start_jira_mock(self):
        """起 fixtures/jira-mock.py（随机空端口），就绪后轮候返回其 Api 客户端；随用例清理杀进程树。"""
        from support import Api
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        log = (self.workspace / "jira-mock.log").open("w", encoding="utf-8")
        proc = subprocess.Popen([sys.executable, str(ROOT / "tests" / "fixtures" / "jira-mock.py"),
                                 str(port)], stdout=log, stderr=subprocess.STDOUT,
                                start_new_session=os.name != "nt")

        def stop():
            try:
                if os.name == "nt":
                    subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"], capture_output=True)
                else:
                    try:
                        os.killpg(proc.pid, signal.SIGTERM)
                    except ProcessLookupError:
                        pass
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
            finally:
                log.close()

        self.addCleanup(stop)
        client = Api(f"http://127.0.0.1:{port}")
        deadline = time.monotonic() + 30
        while True:
            self.assertIsNone(proc.poll(), "jira-mock exited before ready; see jira-mock.log")
            try:
                client.request("GET", "/rest/api/2/myself")
                return client
            except (OSError, AssertionError):
                self.assertLess(time.monotonic(), deadline, "jira-mock not ready in 30s")
                time.sleep(0.2)

    @staticmethod
    def _jira_create_issue(mock, summary, description="", priority=None):
        fields = {"project": {"key": "PROJ"}, "issuetype": {"id": "10001"},
                  "summary": summary, "description": description}
        if priority:
            fields["priority"] = {"name": priority}
        return mock.request("POST", "/rest/api/2/issue", {"fields": fields}, expected=201)["key"]

    def test_jira_manual_link_and_sync_reimport(self):
        # CAP-112 M1：LOCAL 需求手动关联已有 Jira issue——关联即托管（标题/描述等被 Jira 值
        # 覆盖、source 翻 JIRA），与推送/同步终态一致；幂等 409 / 非法 key 400 / issue 不存在 404 /
        # 跨需求同 key 409。REQ-27：删除 Jira 来源需求后下一轮同步经残留清理重新导入为新需求
        # （删除 ≠ 屏蔽）；enabled=False 的配置不进调度 tick，手动 run 不受其影响。
        mock = self._start_jira_mock()
        project_id = self._cap104_project()
        integration = self.api.request("POST", "/integrations", {
            "type": "JIRA", "name": "e2e-jira-" + uuid.uuid4().hex[:8],
            "baseUrl": mock.base, "authType": "PAT", "token": "e2e-jira-token"})
        integration_id = integration["id"]

        summary = "e2e 关联目标：对账单导出"
        key = self._jira_create_issue(mock, summary, "Jira 原文描述", "High")
        self.assertEqual("PROJ-101", key, "jira-mock 序号从 101 起")

        def new_requirement(title):
            return self.api.request("POST", f"/projects/{project_id}/requirements",
                                    {"title": title, "description": "本地描述"})["id"]

        rid_a, rid_b, rid_c = (new_requirement("e2e 待关联 " + tag) for tag in "ABC")

        def link(rid, issue_key, expected=200):
            return self.api.request(
                "POST", f"/projects/{project_id}/requirements/{rid}/jira/link",
                {"integrationId": integration_id, "issueKey": issue_key}, expected=expected)

        # 关联成功：issueKey 归一化（小写 + 空白）、登记 link、转 Jira 托管并立即套用托管字段
        linked = link(rid_a, " proj-1 ")
        self.assertEqual(key, linked["externalKey"])
        view = self.api.request("GET", f"/projects/{project_id}/requirements/{rid_a}")
        self.assertEqual("JIRA", view["source"])
        self.assertEqual(key, view["externalKey"])
        self.assertEqual(summary, view["title"], "关联即托管：标题应被 Jira summary 覆盖")
        self.assertEqual("Jira 原文描述", view["description"])
        self.assertTrue(view["externalUrl"].endswith("/browse/" + key))
        self.assertEqual("To Do", view["remoteStatus"])

        # 详情页「Jira 操作」入口的数据源（关联后可用）
        transitions = self.api.request(
            "GET", f"/projects/{project_id}/requirements/{rid_a}/jira/transitions")
        self.assertIsInstance(transitions, list)
        self.assertTrue(transitions, "已关联 issue 的可用转换不应为空")

        # 护栏：重复关联 409；同一 key 已挂其他存活需求 409；非法 key 400（不发起远端调用）；
        # issue 不存在 → 连接器统一包装 BAD_REQUEST 透出 Jira 原文（含 HTTP 404），失败均不落本地状态
        link(rid_a, key, expected=409)
        link(rid_b, key, expected=409)
        link(rid_b, "abc", expected=400)
        link(rid_c, "PROJ-999", expected=400)
        for rid in (rid_b, rid_c):
            untouched = self.api.request("GET", f"/projects/{project_id}/requirements/{rid}")
            self.assertEqual("LOCAL", untouched["source"])
            self.assertFalse(untouched.get("externalKey"))

        # 同步：已关联的 issue 不重复建需求（updated=1）；新 issue 导入为新需求（imported=1）
        cfg = self.api.request("POST", f"/projects/{project_id}/jira-sync", {
            "integrationId": integration_id, "jiraProjectKey": "PROJ",
            "enabled": False, "pollIntervalSec": 300})
        cfg_path = f"/projects/{project_id}/jira-sync/{cfg['id']}"
        self.addCleanup(self.api.request, "DELETE", cfg_path)
        run1 = self.api.request("POST", cfg_path + "/run")
        self.assertFalse(run1.get("error"))
        self.assertEqual(0, run1["imported"], run1)
        self.assertEqual(1, run1["updated"], run1)

        key2 = self._jira_create_issue(mock, "e2e 同步导入的需求", "由同步导入", "Medium")
        run2 = self.api.request("POST", cfg_path + "/run")
        self.assertEqual(1, run2["imported"], run2)

        def linked_ids(external_key):
            links = self.api.request(
                "GET", f"/projects/{project_id}/external-links?internalType=REQUIREMENT")
            return [row["internalId"] for row in links if row.get("externalKey") == external_key]

        imported_ids = linked_ids(key2)
        self.assertEqual(1, len(imported_ids), "同步导入应登记 REQUIREMENT↔ISSUE link")
        imported_view = self.api.request(
            "GET", f"/projects/{project_id}/requirements/{imported_ids[0]}")
        self.assertEqual("JIRA", imported_view["source"])
        self.assertEqual("e2e 同步导入的需求", imported_view["title"])

        # REQ-27：删除该需求 → 下轮同步自愈重新导入为新需求（新 id，删除 ≠ 屏蔽）
        self.api.request("DELETE", f"/projects/{project_id}/requirements/{imported_ids[0]}")
        self.assertEqual([], linked_ids(key2), "删除需求应连带清掉其 external_links")
        run3 = self.api.request("POST", cfg_path + "/run")
        self.assertEqual(1, run3["imported"], run3)
        reimported_ids = linked_ids(key2)
        self.assertEqual(1, len(reimported_ids))
        self.assertNotEqual(imported_ids[0], reimported_ids[0])

    # ---------------- CAP-113 代码库提交文件 diff 与原文 ----------------

    def test_repo_commit_file_diff_and_content(self):
        path = self.workspace / ("repo-" + uuid.uuid4().hex[:8])
        path.mkdir()
        env = dict(os.environ)
        for key in [k for k in env if k.startswith("GIT_AUTHOR") or k.startswith("GIT_COMMITTER")]:
            del env[key]
        env.update({"GIT_AUTHOR_NAME": "e2e", "GIT_AUTHOR_EMAIL": "e2e@devmind.local",
                    "GIT_COMMITTER_NAME": "e2e", "GIT_COMMITTER_EMAIL": "e2e@devmind.local"})

        def git(*args):
            subprocess.run(["git", *args], cwd=path, check=True, capture_output=True, env=env)

        git("init", "--initial-branch=main")
        (path / "a.txt").write_text("l1\nl2\nl3\n", encoding="utf-8")
        (path / "gone.txt").write_text("bye\n", encoding="utf-8")
        git("add", ".")
        git("commit", "-q", "-m", "init")
        (path / "a.txt").write_text("l1\nl2x\nl4\n", encoding="utf-8")
        git("rm", "-q", "gone.txt")
        git("add", "a.txt")
        git("commit", "-q", "-m", "modify a delete gone")

        repo = self.api.request("POST", "/repos", {
            "name": "e2e-repo-" + uuid.uuid4().hex[:8], "sourceType": "LOCAL",
            "localPath": path.as_posix(), "defaultBranch": "main"})
        repo_id = str(repo["id"])
        self.addCleanup(self.api.request, "DELETE", "/repos/" + repo_id)

        page = self.api.request("GET", f"/repos/{repo_id}/commits")
        self.assertEqual(2, page["total"])
        head = page["items"][0]["sha"]
        detail = self.api.request("GET", f"/repos/{repo_id}/commits/{head}")
        files = {f["path"]: f for f in detail["files"]}
        self.assertEqual("M", files["a.txt"]["status"])
        self.assertEqual("D", files["gone.txt"]["status"])

        # 单文件 diff：patch 含增删行，numstat 统计正确
        diff = self.api.request("GET", f"/repos/{repo_id}/commits/{head}/file-diff?path=a.txt")
        self.assertEqual(2, diff["additions"])
        self.assertEqual(2, diff["deletions"])
        self.assertFalse(diff["binary"])
        self.assertFalse(diff["truncated"])
        self.assertIn("+l2x", diff["patch"])
        self.assertIn("-l2", diff["patch"])
        deleted_diff = self.api.request(
            "GET", f"/repos/{repo_id}/commits/{head}/file-diff?path=gone.txt")
        self.assertEqual(1, deleted_diff["deletions"])

        # 原文：当前提交全文；删除文件 parent=true 取父提交版本
        content = self.api.request(
            "GET", f"/repos/{repo_id}/commits/{head}/file-content?path=a.txt")
        self.assertEqual("l1\nl2x\nl4\n", content["content"])
        self.assertFalse(content["binary"])
        self.assertFalse(content["truncated"])
        gone = self.api.request(
            "GET", f"/repos/{repo_id}/commits/{head}/file-content?path=gone.txt&parent=true")
        self.assertEqual("bye\n", gone["content"])
        # 已删除文件不带 parent → 400；非法 sha → 400
        self.api.request("GET", f"/repos/{repo_id}/commits/{head}/file-content?path=gone.txt",
                         expected=400)
        self.api.request("GET", f"/repos/{repo_id}/commits/--help/file-diff?path=a.txt",
                         expected=400)

    # ---------------- CAP-119 知识收集与分析 ----------------

    def _kn_submit(self, key, title, content, *, client=None, record=None, source_revision=None,
                   fmt="MD", domains=("TECH",), types=("GUIDE",), sensitivity="NORMAL",
                   access_mode="PRIVATE", project_id=None, maintainer=None,
                   analysis_template_version_id=None, expected=200):
        body = {"protocolVersion": "1", "submissionKey": key, "title": title, "format": fmt,
                "content": content, "businessDomains": list(domains),
                "contentTypes": list(types), "sensitivity": sensitivity,
                "accessMode": access_mode}
        if record is not None:
            body["sourceRecordId"] = record
        if source_revision is not None:
            body["sourceRevision"] = source_revision
        if project_id is not None:
            body["projectId"] = project_id
        if maintainer is not None:
            body["maintainer"] = maintainer
        if analysis_template_version_id is not None:
            body["analysisTemplateVersionId"] = analysis_template_version_id
        return (client or self.api).request("POST", "/knowledge-ingest/submissions", body,
                                            expected=expected)

    def _kn_upload(self, key, title, filename, content, *, client=None, fields=None, expected=200):
        payload = {"protocolVersion": "1", "submissionKey": key, "title": title}
        payload.update(fields or {})
        return (client or self.api).upload("/knowledge-ingest/submissions/upload", filename,
                                           content, fields=payload, expected=expected)

    def _kn_wait_analysis_run(self, run_id, timeout=90):
        deadline = time.monotonic() + timeout
        while True:
            run = self.api.request("GET", "/knowledge-ingest/analysis-runs/" + run_id)
            if run["status"] not in ("QUEUED", "RUNNING"):
                return run
            self.assertLess(time.monotonic(), deadline,
                            f"分析运行 {run_id} 未在 {timeout}s 内结束")
            time.sleep(1)

    @staticmethod
    def _kn_evidence(revision_id, locator="L1", quote=None):
        return {"materialRevisionId": revision_id, "locatorType": "SECTION",
                "locator": locator, "quote": quote}

    def _kn_item(self, title, conclusion, *, client=None, evidence=None, applicability=None,
                 summary=None, domains=("TECH",), primary_domain="TECH", types=("GUIDE",),
                 primary_type="GUIDE", expected=200):
        body = {"title": title, "conclusion": conclusion,
                "businessDomains": list(domains), "primaryBusinessDomain": primary_domain,
                "contentTypes": list(types), "primaryContentType": primary_type}
        if summary is not None:
            body["applicabilitySummary"] = summary
        if evidence is not None:
            body["evidence"] = evidence
        if applicability is not None:
            body["applicability"] = applicability
        return (client or self.api).request("POST", "/knowledge-ingest/items", body,
                                            expected=expected)

    def _kn_publish(self, revision_id, *, client=None, comment=None):
        client = client or self.api
        client.request("POST", f"/knowledge-ingest/item-revisions/{revision_id}/submit")
        body = {"action": "PUBLISH"}
        if comment is not None:
            body["comment"] = comment
        return client.request("POST",
                              f"/knowledge-ingest/item-revisions/{revision_id}/review", body)

    def _kn_search(self, keyword, *, client=None, size=None, filters=None):
        params = {"keyword": keyword}
        if size is not None:
            params["size"] = str(size)
        for key, value in (filters or {}).items():
            if value is not None:
                params[key] = str(value)
        path = "/knowledge-ingest/search?" + urllib.parse.urlencode(params)
        return (client or self.api).request("GET", path)

    def _kn_user(self, role="VIEWER"):
        from support import Api
        username = "e2e-kn-" + uuid.uuid4().hex[:10]
        password = "e2e-" + uuid.uuid4().hex
        self.api.request("POST", "/auth/users",
                         {"username": username, "password": password, "role": role})
        self.addCleanup(self._ensure_user_absent, username)
        client = Api(self.api.base)
        client.login(username, password)
        return client, username

    def _kn_custom_user(self, actions):
        from support import Api
        code = "E2E_KN_" + uuid.uuid4().hex[:8].upper()
        # baseRole 必须 DEVELOPER：VIEWER 只读底线会拦下所有写操作（CAP-108），与 ACTION 授权无关
        self.api.request("POST", "/auth/roles",
                         {"code": code.lower(), "name": "E2E 知识角色", "baseRole": "DEVELOPER"})
        self.addCleanup(self._ensure_role_absent, code)
        username = "e2e-kn-" + uuid.uuid4().hex[:10]
        password = "e2e-" + uuid.uuid4().hex
        self.api.request("POST", "/auth/users",
                         {"username": username, "password": password, "role": code})
        self.addCleanup(self._ensure_user_absent, username)
        self.api.request("PUT", "/auth/menus/grants", {"role": code, "menuKeys": list(actions)})
        client = Api(self.api.base)
        client.login(username, password)
        return client, username

    def test_knowledge_ingest_revisions(self):
        token = "E2E-KN-ING-" + uuid.uuid4().hex[:8].upper()
        classifications = self.api.request("GET", "/knowledge-ingest/classifications")
        self.assertIn("TECH", {c["code"] for c in classifications["businessDomains"]})
        self.assertIn("GUIDE", {c["code"] for c in classifications["contentTypes"]})

        record = "rec-" + uuid.uuid4().hex[:10]
        content1 = f"# 知识说明\n\n{token} 第一版内容。\n"
        key1 = token + "-k1"
        first = self._kn_submit(key1, token + " 资料", content1, record=record)
        self.assertEqual("REGISTERED", first["status"])
        self.assertFalse(first["replay"])
        self.assertEqual(1, first["revisionNo"])
        self.assertEqual("PARSED", first["parseStatus"])
        self.assertEqual(record, first["sourceRecordId"])
        material_id = first["materialId"]
        revision1 = first["revisionId"]

        replay = self._kn_submit(key1, token + " 资料", content1, record=record)
        self.assertTrue(replay["replay"])
        self.assertEqual(material_id, replay["materialId"])
        self.assertEqual(revision1, replay["revisionId"])

        # 相同幂等键不同请求内容 → 409，不覆盖已有接收结果
        self._kn_submit(key1, token + " 资料", content1 + "改写", record=record, expected=409)

        submission = self.api.request("GET", "/knowledge-ingest/submissions/" + first["submissionId"])
        self.assertEqual("REGISTERED", submission["status"])
        self.assertEqual(material_id, submission["materialId"])
        self.assertEqual(revision1, submission["revisionId"])
        self.assertIsNone(submission["error"])

        revision_view = self.api.request("GET",
                                         "/knowledge-ingest/material-revisions/" + revision1)
        self.assertEqual(hashlib.sha256(content1.encode("utf-8")).hexdigest(),
                         revision_view["contentDigest"])
        self.assertEqual("MD", revision_view["format"])
        self.assertIsNone(revision_view["attachmentId"])
        self.assertEqual("PARSED", revision_view["parseStatus"])
        self.api.request("GET", f"/knowledge-ingest/material-revisions/{revision1}/original",
                         expected=404)

        # 稳定记录源修订号：新号追加修订；同号同内容复用；同号异内容记异常且不覆盖
        content_r1 = f"# 知识说明\n\n{token} r1 内容。\n"
        r1 = self._kn_submit(token + "-r1", token + " 资料", content_r1, record=record,
                             source_revision="r1")
        self.assertEqual(2, r1["revisionNo"])
        self.assertEqual(material_id, r1["materialId"])
        content_r2 = f"# 知识说明\n\n{token} r2 内容。\n"
        r2 = self._kn_submit(token + "-r2", token + " 资料", content_r2, record=record,
                             source_revision="r2")
        self.assertEqual(3, r2["revisionNo"])
        reuse = self._kn_submit(token + "-r1-reuse", token + " 资料", content_r1, record=record,
                                source_revision="r1")
        self.assertFalse(reuse["replay"])
        self.assertEqual(2, reuse["revisionNo"])
        self.assertEqual(r1["revisionId"], reuse["revisionId"])

        anomaly_key = token + "-r1-conflict"
        self._kn_submit(anomaly_key, token + " 资料", content_r1 + "冲突", record=record,
                        source_revision="r1", expected=409)
        # 异常键永久 409（重复提交不再新增异常）
        self._kn_submit(anomaly_key, token + " 资料", content_r1 + "冲突", record=record,
                        source_revision="r1", expected=409)

        anomalies = self.api.request("GET", "/knowledge-ingest/anomalies?status=OPEN")
        matched = [a for a in anomalies if a["sourceRecordId"] == record]
        self.assertEqual(1, len(matched))
        anomaly = matched[0]
        self.assertEqual("OPEN", anomaly["status"])
        self.assertEqual("r1", anomaly["sourceRevision"])
        self.assertEqual(r1["revisionId"], anomaly["existingRevisionId"])
        resolved = self.api.request("POST",
                                    f"/knowledge-ingest/anomalies/{anomaly['id']}/resolve")
        self.assertEqual("RESOLVED", resolved["status"])
        self.assertEqual("admin", resolved["resolvedBy"])
        remaining = self.api.request("GET", "/knowledge-ingest/anomalies?status=OPEN")
        self.assertNotIn(anomaly["id"], {a["id"] for a in remaining})

        detail = self.api.request("GET", "/knowledge-ingest/materials/" + material_id)
        self.assertEqual(3, detail["material"]["latestRevisionNo"])
        self.assertEqual("NORMAL", detail["material"]["sensitivity"])
        self.assertEqual([3, 2, 1], [r["revisionNo"] for r in detail["revisions"]])
        self.assertEqual(r1["revisionId"], detail["revisions"][1]["id"])
        self.assertEqual(hashlib.sha256(content_r1.encode("utf-8")).hexdigest(),
                         detail["revisions"][1]["contentDigest"])

        # 无源修订号：内容与最新修订不同则追号，A→B→A 内容回到首位也追加新号
        record2 = "rec-" + uuid.uuid4().hex[:10]
        content_a = f"# 说明\n\n{token} A 版。\n"
        content_b = f"# 说明\n\n{token} B 版。\n"
        a1 = self._kn_submit(token + "-a1", token + " A", content_a, record=record2)
        b2 = self._kn_submit(token + "-b1", token + " A", content_b, record=record2)
        a3 = self._kn_submit(token + "-a2", token + " A", content_a, record=record2)
        self.assertEqual([1, 2, 3], [a1["revisionNo"], b2["revisionNo"], a3["revisionNo"]])
        self.assertNotEqual(a1["revisionId"], a3["revisionId"])
        same_key = self._kn_submit(token + "-b1", token + " A", content_b, record=record2)
        self.assertTrue(same_key["replay"])
        self.assertEqual(b2["revisionId"], same_key["revisionId"])
        detail2 = self.api.request("GET", "/knowledge-ingest/materials/" + a1["materialId"])
        digests = {r["id"]: r["contentDigest"] for r in detail2["revisions"]}
        self.assertEqual(digests[a1["revisionId"]], digests[a3["revisionId"]])

        # 文件提交：托管原件可原样下载，解析产物成功
        file_text = f"# 文件资料\n\n{token} 文件正文。\n"
        file_bytes = file_text.encode("utf-8")
        upload_fields = {"businessDomains": "TECH", "contentTypes": "GUIDE"}
        uploaded = self._kn_upload(token + "-file", token + " 文件资料", token + ".md",
                                   file_bytes, fields=upload_fields)
        self.assertEqual("REGISTERED", uploaded["status"])
        self.assertEqual(1, uploaded["revisionNo"])
        self.assertEqual("PARSED", uploaded["parseStatus"])
        upload_replay = self._kn_upload(token + "-file", token + " 文件资料", token + ".md",
                                        file_bytes, fields=upload_fields)
        self.assertTrue(upload_replay["replay"])
        self.assertEqual(uploaded["revisionId"], upload_replay["revisionId"])
        file_revision = self.api.request(
            "GET", "/knowledge-ingest/material-revisions/" + uploaded["revisionId"])
        self.assertIsNotNone(file_revision["attachmentId"])
        original = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{uploaded['revisionId']}/original",
            response_bytes=True)
        self.assertEqual(file_bytes, original)
        artifacts = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{uploaded['revisionId']}/artifacts")
        self.assertEqual(1, len(artifacts))
        self.assertEqual("PARSED_TEXT", artifacts[0]["artifactType"])
        self.assertEqual("SUCCEEDED", artifacts[0]["status"])
        self.assertEqual(1, artifacts[0]["attemptCount"])

        # 接收参数校验
        base = {"protocolVersion": "1", "title": token + " 校验", "format": "MD",
                "content": "# 校验\n"}
        self.api.request("POST", "/knowledge-ingest/submissions", base, expected=400)
        self.api.request("POST", "/knowledge-ingest/submissions",
                         {**base, "submissionKey": token + "-v1", "sourceType": "JIRA"},
                         expected=400)
        self.api.request("POST", "/knowledge-ingest/submissions",
                         {**base, "submissionKey": token + "-v2", "format": "PDF"}, expected=400)
        self.api.request("POST", "/knowledge-ingest/submissions",
                         {**base, "submissionKey": token + "-v3", "accessMode": "PUBLIC"},
                         expected=400)
        self.api.request("POST", "/knowledge-ingest/submissions",
                         {**base, "submissionKey": token + "-v4", "accessMode": "PROJECT"},
                         expected=400)
        self.api.request("POST", "/knowledge-ingest/submissions",
                         {**base, "submissionKey": token + "-v5", "sensitivity": "SECRET"},
                         expected=400)
        self.api.request("POST", "/knowledge-ingest/submissions",
                         {**base, "submissionKey": token + "-v6",
                          "businessDomains": ["NOPE"]}, expected=400)
        self.api.request("POST", "/knowledge-ingest/submissions",
                         {**base, "submissionKey": token + "-v7",
                          "contentTypes": ["NOPE"]}, expected=400)
        self.api.request("POST", "/knowledge-ingest/submissions",
                         {**base, "submissionKey": token + "-v8", "content": ""}, expected=400)
        self._kn_upload(token + "-v9", token + " 伪 PDF", token + ".pdf", b"not a pdf",
                        expected=400)
        self._kn_upload(token + "-v10", token + " 旧格式", token + ".doc", b"legacy",
                        expected=400)

    def test_knowledge_analysis_chain(self):
        token = "E2E-KN-ANALYSIS-" + uuid.uuid4().hex[:8].upper()
        content = f"# 安装步骤\n\n执行 {token} 命令完成安装。\n第二行用于分页。\n"
        receipt = self._kn_submit(token + "-src", token + " 来源资料", content,
                                  record="rec-" + uuid.uuid4().hex[:10])
        self.assertEqual("REGISTERED", receipt["status"])
        self.assertEqual("PARSED", receipt["parseStatus"])
        revision_id = receipt["revisionId"]

        outline = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/outline")
        self.assertEqual("SUCCEEDED", outline["status"])
        self.assertEqual(1, len(outline["sections"]))
        self.assertEqual("L1", outline["sections"][0]["ref"])
        self.assertEqual("HEADING", outline["sections"][0]["kind"])
        self.assertEqual(0, outline["sections"][0]["start"])
        self.assertEqual(len(content), outline["sections"][0]["end"])

        section = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/sections/L1")
        self.assertEqual(content, section["body"])
        self.assertEqual(len(content), section["totalChars"])
        self.assertEqual(len(content), section["returnedChars"])
        self.assertFalse(section["truncated"])
        self.assertIsNone(section["nextOffset"])

        page = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/sections/L1?limit=5")
        self.assertEqual(content[:5], page["body"])
        self.assertEqual(5, page["returnedChars"])
        self.assertTrue(page["truncated"])
        self.assertEqual(5, page["nextOffset"])
        rest = self.api.request(
            "GET",
            f"/knowledge-ingest/material-revisions/{revision_id}/sections/L1?offset=5&limit=100000")
        self.assertEqual(content[5:], rest["body"])
        self.assertFalse(rest["truncated"])
        self.assertIsNone(rest["nextOffset"])
        self.api.request(
            "GET",
            f"/knowledge-ingest/material-revisions/{revision_id}/sections/L1"
            f"?offset={len(content) + 1}", expected=400)
        self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/sections/L1?limit=0",
            expected=400)
        self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/sections/L99",
            expected=404)

        evidence = [self._kn_evidence(revision_id, quote=f"执行 {token} 命令完成安装。")]
        applicability = [{"dimension": "VERSION", "operator": "EQ", "value": "9.1",
                          "confirmed": True}]
        created = self._kn_item(token + " 知识标题", token + " 结论：按步骤安装。",
                                evidence=evidence, summary="适用于 9.x",
                                applicability=applicability)
        item = created["item"]
        irev = created["revisions"][0]
        self.assertEqual("DRAFT", item["status"])
        self.assertEqual("NORMAL", item["sensitivity"])
        self.assertFalse(item["needsVerification"])
        self.assertIsNone(item["primaryBusinessDomain"])
        self.assertEqual(1, irev["revisionNo"])
        self.assertEqual("DRAFT", irev["status"])
        self.assertTrue(irev["evidenceVisible"])
        self.assertEqual(1, len(irev["evidence"]))
        self.assertEqual(revision_id, irev["evidence"][0]["materialRevisionId"])
        self.assertEqual("SECTION", irev["evidence"][0]["locatorType"])
        self.assertEqual("L1", irev["evidence"][0]["locator"])
        self.assertEqual("TECH", irev["primaryBusinessDomain"])
        self.assertEqual("GUIDE", irev["primaryContentType"])
        self.assertEqual([("TECH", "CONFIRMED", True)],
                         [(c["code"], c["valueSource"], c["primary"])
                          for c in irev["businessDomains"]])
        self.assertEqual(1, len(irev["applicability"]))
        self.assertEqual("9.1", irev["applicability"][0]["value"])
        self.assertTrue(irev["applicability"][0]["confirmed"])
        item_id = item["id"]
        irev_id = irev["id"]

        updated_body = {"title": irev["title"],
                        "conclusion": f"{token} 结论：按步骤安装（已核对）。",
                        "businessDomains": ["TECH"], "primaryBusinessDomain": "TECH",
                        "contentTypes": ["GUIDE"], "primaryContentType": "GUIDE",
                        "applicabilitySummary": "适用于 9.x", "evidence": evidence,
                        "applicability": applicability}
        saved = self.api.request("PUT", f"/knowledge-ingest/item-revisions/{irev_id}/draft",
                                 updated_body)
        self.assertEqual(f"{token} 结论：按步骤安装（已核对）。", saved["conclusion"])

        # 审核发布闸门
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev_id}/review",
                         {"action": "PUBLISH"}, expected=409)
        submitted = self.api.request("POST",
                                     f"/knowledge-ingest/item-revisions/{irev_id}/submit")
        self.assertEqual("PENDING_REVIEW", submitted["status"])
        self.assertIsNotNone(submitted["submittedAt"])
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev_id}/submit",
                         expected=409)
        self.api.request("PUT", f"/knowledge-ingest/item-revisions/{irev_id}/draft",
                         updated_body, expected=409)
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev_id}/review",
                         {"action": "NOPE"}, expected=400)
        published = self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev_id}/review",
                                     {"action": "PUBLISH", "comment": "初审通过"})
        self.assertEqual("PUBLISHED", published["status"])
        self.assertIsNotNone(published["publishedAt"])
        self.assertEqual("admin", published["reviewedBy"])
        self.assertEqual("初审通过", published["reviewComment"])
        self.assertEqual(1, len(published["evidence"]))
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev_id}/review",
                         {"action": "PUBLISH"}, expected=409)
        detail = self.api.request("GET", "/knowledge-ingest/items/" + item_id)
        self.assertEqual("PUBLISHED", detail["item"]["status"])
        self.assertEqual("TECH", detail["item"]["primaryBusinessDomain"])
        self.assertEqual("GUIDE", detail["item"]["primaryContentType"])
        self.assertEqual(irev_id, detail["item"]["currentPublishedRevisionId"])
        self.assertFalse(detail["item"]["evidenceStale"])

        hits = self._kn_search(token)
        kinds = {h["kind"] for h in hits["hits"]}
        self.assertIn("MATERIAL", kinds)
        self.assertIn("ITEM", kinds)
        item_hits = [h for h in hits["hits"] if h["kind"] == "ITEM"]
        self.assertEqual(1, len(item_hits))
        self.assertEqual(item_id, item_hits[0]["itemId"])
        self.assertEqual(irev_id, item_hits[0]["itemRevisionId"])
        self.assertIsNone(item_hits[0]["materialTitle"])
        self.assertIn(token, item_hits[0]["snippet"])
        self.assertIn("ITEM", {h["kind"] for h in self._kn_search(token.lower())["hits"]})

        # 已发布修订 → 新草稿：证据/适用性/主分类复制，可改结论、退回、再提交发布
        draft2 = self.api.request("POST",
                                  f"/knowledge-ingest/item-revisions/{irev_id}/drafts")
        self.assertEqual("DRAFT", draft2["status"])
        self.assertEqual(2, draft2["revisionNo"])
        self.assertTrue(draft2["evidenceVisible"])
        self.assertEqual(1, len(draft2["evidence"]))
        self.assertEqual("9.1", draft2["applicability"][0]["value"])
        self.assertTrue(draft2["applicability"][0]["confirmed"])
        self.assertEqual("TECH", draft2["primaryBusinessDomain"])
        self.assertEqual("GUIDE", draft2["primaryContentType"])
        irev2 = draft2["id"]
        detail = self.api.request("GET", "/knowledge-ingest/items/" + item_id)
        self.assertEqual("DRAFT", detail["item"]["status"])
        self.assertEqual(2, detail["item"]["latestRevisionNo"])

        body2 = dict(updated_body)
        body2["conclusion"] = f"{token} 第二版结论。"
        saved2 = self.api.request("PUT", f"/knowledge-ingest/item-revisions/{irev2}/draft",
                                  body2)
        self.assertEqual(f"{token} 第二版结论。", saved2["conclusion"])
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev2}/submit")
        returned = self.api.request("POST",
                                    f"/knowledge-ingest/item-revisions/{irev2}/review",
                                    {"action": "RETURN", "comment": "请补充适用版本"})
        self.assertEqual("DRAFT", returned["status"])
        self.assertEqual("请补充适用版本", returned["reviewComment"])
        self.assertIsNone(returned["submittedAt"])
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev2}/submit")
        published2 = self.api.request(
            "POST", f"/knowledge-ingest/item-revisions/{irev2}/review", {"action": "PUBLISH"})
        self.assertEqual("PUBLISHED", published2["status"])
        detail = self.api.request("GET", "/knowledge-ingest/items/" + item_id)
        self.assertEqual(irev2, detail["item"]["currentPublishedRevisionId"])
        self.assertEqual("PUBLISHED", detail["item"]["status"])

        # 关系：提出 → 校验 → 确认 → 重复审核 409
        relation = self.api.request(
            "POST", f"/knowledge-ingest/item-revisions/{irev2}/relations",
            {"targetItemRevisionId": irev_id, "type": "SUPPLEMENT", "comment": "第二版补充第一版"})
        self.assertEqual("PROPOSED", relation["status"])
        self.assertEqual(irev2, relation["sourceItemRevisionId"])
        self.assertEqual(irev_id, relation["targetItemRevisionId"])
        self.assertEqual("SUPPLEMENT", relation["relationType"])
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev2}/relations",
                         {"targetItemRevisionId": irev2, "type": "SUPPLEMENT"}, expected=400)
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev2}/relations",
                         {"targetItemRevisionId": irev_id, "type": "NOPE"}, expected=400)
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev2}/relations",
                         {"type": "SUPPLEMENT"}, expected=400)
        listed = self.api.request("GET", f"/knowledge-ingest/items/{item_id}/relations")
        self.assertEqual([relation["id"]], [r["id"] for r in listed])
        confirmed = self.api.request("POST",
                                     f"/knowledge-ingest/relations/{relation['id']}/review",
                                     {"action": "CONFIRM", "comment": "关系成立"})
        self.assertEqual("CONFIRMED", confirmed["status"])
        self.assertEqual("admin", confirmed["confirmedBy"])
        self.api.request("POST", f"/knowledge-ingest/relations/{relation['id']}/review",
                         {"action": "CONFIRM"}, expected=409)

        # 结论授权只作用于已发布修订；重复授权幂等；跨修订撤权 404
        draft3 = self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev2}/drafts")
        irev3 = draft3["id"]
        self.assertEqual(3, draft3["revisionNo"])
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev3}/grants",
                         {"subjectType": "USER", "subjectId": "e2e-nobody"}, expected=409)
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev2}/grants",
                         {"subjectType": "DEPT", "subjectId": "e2e-dept"}, expected=400)
        grant = self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev2}/grants",
                                 {"subjectType": "USER", "subjectId": "e2e-nobody"})
        self.assertEqual("ACTIVE", grant["status"])
        duplicate = self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev2}/grants",
                                     {"subjectType": "USER", "subjectId": "e2e-nobody"})
        self.assertEqual(grant["id"], duplicate["id"])
        grants = self.api.request("GET", f"/knowledge-ingest/item-revisions/{irev2}/grants")
        self.assertEqual(1, len(grants))
        self.api.request(
            "DELETE", f"/knowledge-ingest/item-revisions/{irev_id}/grants/{grant['id']}",
            expected=404)
        revoked = self.api.request(
            "DELETE", f"/knowledge-ingest/item-revisions/{irev2}/grants/{grant['id']}")
        self.assertEqual("REVOKED", revoked["status"])
        self.assertEqual("admin", revoked["revokedBy"])
        again = self.api.request(
            "DELETE", f"/knowledge-ingest/item-revisions/{irev2}/grants/{grant['id']}")
        self.assertEqual("REVOKED", again["status"])

    def test_knowledge_analysis_templates(self):
        """CAP-119 FR-10：分析插件目录、模板版本化、草稿/发布双阶段校验。"""
        token = "E2E-KN-TPL-" + uuid.uuid4().hex[:8].upper()
        key = token.lower()
        plugins = self.api.request("GET", "/knowledge-ingest/analysis-plugins")
        by_ref = {(p["pluginId"], p["version"]): p for p in plugins}
        self.assertIn(("structure-basic", "1"), by_ref)
        self.assertIn(("ai-summary", "1"), by_ref)
        structured_plugin = by_ref[("structure-basic", "1")]
        ai_plugin = by_ref[("ai-summary", "1")]
        self.assertEqual("STRUCTURED", structured_plugin["type"])
        self.assertEqual("AI", ai_plugin["type"])
        self.assertTrue(structured_plugin["latest"])
        self.assertTrue(ai_plugin["latest"])
        self.assertIn("prompt", {f["key"] for f in ai_plugin["configSchema"]})

        structure_step = {"stepKey": "structure", "name": "结构整理",
                          "pluginId": "structure-basic", "pluginVersion": "1",
                          "config": {"maxSections": "50"}}
        created = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key, "name": token + " 分析模板", "description": "E2E 模板",
            "businessDomains": ["TECH"], "contentTypes": ["GUIDE"],
            "steps": [structure_step]})
        template_id = created["template"]["id"]
        self.assertEqual(key, created["template"]["templateKey"])
        self.assertEqual(1, created["template"]["latestVersion"])
        self.assertIsNone(created["template"]["publishedVersion"])
        v1 = created["versions"][0]
        v1_id = v1["id"]
        self.assertEqual(1, v1["version"])
        self.assertEqual("DRAFT", v1["status"])
        self.assertEqual(1, len(v1["steps"]))
        self.assertEqual(1, v1["steps"][0]["order"])
        self.assertEqual("STRUCTURED", v1["steps"][0]["pluginType"])
        self.assertEqual(300, v1["steps"][0]["timeoutSeconds"])
        self.assertEqual(1, v1["steps"][0]["maxAttempts"])
        self.assertEqual("50", v1["steps"][0]["config"]["maxSections"])
        self.assertEqual(["TECH"], v1["businessDomains"])
        self.assertEqual(["GUIDE"], v1["contentTypes"])

        # 模板标识冲突/非法、未注册插件、未声明配置、未知分类 → 创建即拒
        self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key, "name": token + " 重复", "steps": [structure_step]},
            expected=409)
        self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": "Bad_Key", "name": token + " 非法", "steps": [structure_step]},
            expected=400)
        self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-nope", "name": token + " 未注册",
            "steps": [{**structure_step, "pluginId": "no-such-plugin"}]}, expected=400)
        self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-cfg", "name": token + " 坏配置",
            "steps": [{**structure_step, "config": {"nope": "x"}}]}, expected=400)
        self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-cls", "name": token + " 坏分类",
            "businessDomains": ["NOPE"], "steps": [structure_step]}, expected=400)
        # RUNNER 路由草稿可建（FR-17 起执行端能力只在发布时校验，发布门禁由
        # knowledge-analysis-runner 覆盖）；M2 时 RUNNER 未支持、建草稿即 400
        runner_tpl = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-runner", "name": token + " RUNNER",
            "steps": [{"stepKey": "ai", "pluginId": "ai-summary", "pluginVersion": "1",
                       "aiRoute": "RUNNER"}]})
        self.assertEqual("RUNNER", runner_tpl["versions"][0]["steps"][0]["aiRoute"])

        # AI 步骤结构校验通过即可起草；执行端能力只在发布时校验
        ai_step = {"stepKey": "ai", "name": "AI 摘要", "pluginId": "ai-summary",
                   "pluginVersion": "1", "config": {"prompt": "请输出摘要", "maxTokens": "800"},
                   "timeoutSeconds": 120, "maxAttempts": 2, "aiRoute": "MODEL"}
        v2 = self.api.request("POST",
                              f"/knowledge-ingest/analysis-templates/{template_id}/versions", {
                                  "businessDomains": ["TECH"], "contentTypes": ["GUIDE"],
                                  "steps": [structure_step, ai_step], "note": "加入 AI 摘要"})
        self.assertEqual(2, v2["version"])
        self.assertEqual("DRAFT", v2["status"])
        self.assertEqual(2, len(v2["steps"]))
        self.assertEqual("AI", v2["steps"][1]["pluginType"])
        self.assertEqual("MODEL", v2["steps"][1]["aiRoute"])
        self.assertEqual(2, v2["steps"][1]["maxAttempts"])
        self.assertEqual("加入 AI 摘要", v2["note"])

        # 未配置默认对话端点 → 发布失败，版本保持 DRAFT
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v2['id']}/publish",
            {"note": "首次发布"}, expected=400)
        detail = self.api.request("GET", "/knowledge-ingest/analysis-templates/" + template_id)
        self.assertIsNone(detail["template"]["publishedVersion"])

        # 结构化模板不受模型端点影响，可单独发布
        published_v1 = self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v1_id}/publish",
            {"note": "基础版"})
        self.assertEqual("PUBLISHED", published_v1["status"])
        self.assertEqual("admin", published_v1["publishedBy"])
        self.assertIsNotNone(published_v1["publishedAt"])

        # 配置默认对话端点后 AI 版本可发布；重复发布幂等
        endpoint = self.api.request("POST", "/model-endpoints", {
            "kind": "CHAT", "name": token + " 对话端点",
            "provider": "openai-compatible", "baseUrl": "http://127.0.0.1:9",
            "model": "e2e-chat", "timeoutSeconds": 5})
        endpoint_id = endpoint["id"]
        self.addCleanup(lambda: self.api.request(
            "DELETE", f"/model-endpoints/{endpoint_id}", expected=200))
        self.api.request("PUT", f"/model-endpoints/{endpoint_id}/default")
        published_v2 = self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v2['id']}/publish",
            {"note": "首次发布"})
        self.assertEqual("PUBLISHED", published_v2["status"])
        self.assertEqual("首次发布", published_v2["note"])
        again = self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v2['id']}/publish")
        self.assertEqual("admin", again["publishedBy"])
        self.assertEqual(published_v2["publishedAt"], again["publishedAt"])

        detail = self.api.request("GET", "/knowledge-ingest/analysis-templates/" + template_id)
        self.assertEqual(2, detail["template"]["publishedVersion"])
        self.assertEqual([2, 1], [v["version"] for v in detail["versions"]])
        self.assertEqual(["PUBLISHED", "PUBLISHED"],
                         [v["status"] for v in detail["versions"]])

        # 追加版本取 max+1；已发布模板引用未注册插件版本不可见（启动校验在单测覆盖）
        v3 = self.api.request("POST",
                              f"/knowledge-ingest/analysis-templates/{template_id}/versions", {
                                  "steps": [structure_step], "note": "回归基础版"})
        self.assertEqual(3, v3["version"])
        self.assertEqual("DRAFT", v3["status"])
        versions = self.api.request(
            "GET", f"/knowledge-ingest/analysis-templates/{template_id}/versions")
        self.assertEqual([3, 2, 1], [v["version"] for v in versions])

    def test_knowledge_analysis_selection(self):
        """CAP-119 FR-11：选链推荐（内容类型优先）、提交固化、重新选链留史、基础解析默认。"""
        token = "E2E-KN-SEL-" + uuid.uuid4().hex[:8].upper()
        key = token.lower()
        structure_step = {"stepKey": "structure", "name": "结构整理",
                          "pluginId": "structure-basic", "pluginVersion": "1",
                          "config": {"maxSections": "50"}}

        generic = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-generic", "name": token + " 通用链",
            "steps": [structure_step]})
        generic_version_id = generic["versions"][0]["id"]
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{generic_version_id}/publish")

        guide = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-guide", "name": token + " 指南链",
            "businessDomains": ["TECH"], "contentTypes": ["GUIDE"],
            "steps": [structure_step]})
        guide_template_id = guide["template"]["id"]
        guide_version_id = guide["versions"][0]["id"]
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{guide_version_id}/publish")

        # 推荐：内容类型命中优先于通用模板；分类不兼容的模板不出现
        rec = self.api.request("GET", "/knowledge-ingest/analysis-recommendations"
                                    "?businessDomains=TECH&contentTypes=GUIDE")
        mine = [r for r in rec if r["templateKey"].startswith(key)]
        self.assertEqual([key + "-guide", key + "-generic"],
                         [r["templateKey"] for r in mine])
        self.assertEqual(1, mine[0]["contentTypeMatches"])
        self.assertEqual(1, mine[0]["businessDomainMatches"])
        self.assertEqual(["GUIDE"], mine[0]["matchedContentTypes"])
        rec_faq = self.api.request("GET", "/knowledge-ingest/analysis-recommendations"
                                        "?businessDomains=TECH&contentTypes=FAQ")
        self.assertNotIn(key + "-guide", {r["templateKey"] for r in rec_faq})

        # 显式选链提交：修订与提交记录固化选链，分析任务快照步骤
        receipt = self._kn_submit(token + "-src", token + " 指南资料",
                                  f"# 安装\n\n{token} 指南正文。\n",
                                  analysis_template_version_id=guide_version_id)
        self.assertEqual("TEMPLATE", receipt["analysisMode"])
        self.assertEqual(key + "-guide", receipt["analysisTemplateKey"])
        self.assertEqual(1, receipt["analysisTemplateVersion"])
        revision_id = receipt["revisionId"]
        run_id = receipt["analysisRunId"]
        self.assertTrue(run_id)

        revision = self.api.request(
            "GET", "/knowledge-ingest/material-revisions/" + revision_id)
        self.assertEqual("TEMPLATE", revision["analysisMode"])
        self.assertEqual(guide_template_id, revision["analysisTemplateId"])
        self.assertEqual(guide_version_id, revision["analysisTemplateVersionId"])
        self.assertEqual(run_id, revision["analysisRunId"])
        submission = [s for s in self.api.request("GET", "/knowledge-ingest/submissions")
                      if s["id"] == receipt["submissionId"]][0]
        self.assertEqual("TEMPLATE", submission["analysisMode"])
        self.assertEqual(run_id, submission["analysisRunId"])

        runs = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/analysis-runs")
        self.assertEqual([run_id], [r["id"] for r in runs])
        run = self._kn_wait_analysis_run(run_id)
        self.assertEqual("TEMPLATE", run["mode"])
        self.assertEqual("SUCCEEDED", run["status"])
        self.assertEqual("MANUAL", run["selectionSource"])
        self.assertEqual([revision_id], run["inputRevisionIds"])
        self.assertEqual("admin", run["createdBy"])
        self.assertEqual(1, len(run["steps"]))
        step = run["steps"][0]
        self.assertEqual("structure", step["stepKey"])
        self.assertEqual("structure-basic", step["pluginId"])
        self.assertEqual("STRUCTURED", step["pluginType"])
        self.assertEqual("SUCCEEDED", step["status"])
        self.assertEqual(1, step["attempts"])
        self.assertTrue(step["artifactId"])
        self.assertEqual(64, len(step["inputFingerprint"]))
        self.assertEqual("50", step["config"]["maxSections"])
        self.assertEqual(300, step["timeoutSeconds"])

        # 不兼容分类 / 未选类型 / 草稿版本选链 → 400
        self._kn_submit(token + "-bad", token + " 坏选链", f"# x\n\n{token}\n",
                        types=("FAQ",), analysis_template_version_id=guide_version_id,
                        expected=400)
        self._kn_submit(token + "-notype", token + " 未选类型", f"# x\n\n{token}\n",
                        types=(), analysis_template_version_id=guide_version_id,
                        expected=400)
        draft_version = self.api.request(
            "POST", f"/knowledge-ingest/analysis-templates/{guide_template_id}/versions",
            {"steps": [structure_step]})
        self._kn_submit(token + "-draft", token + " 草稿选链", f"# x\n\n{token}\n",
                        analysis_template_version_id=draft_version["id"], expected=400)

        # 重新选链：新建运行、修订指针切换、历史保留
        reselected = self.api.request(
            "POST", f"/knowledge-ingest/material-revisions/{revision_id}/analysis-runs",
            {"templateVersionId": generic_version_id})
        self.assertNotEqual(run_id, reselected["id"])
        self.assertEqual("RESELECT", reselected["selectionSource"])
        self.assertEqual(key + "-generic", reselected["templateKey"])
        history = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/analysis-runs")
        self.assertEqual(2, len(history))
        self.assertIn(run_id, {r["id"] for r in history})
        revision = self.api.request(
            "GET", "/knowledge-ingest/material-revisions/" + revision_id)
        self.assertEqual(reselected["id"], revision["analysisRunId"])
        self.assertEqual(generic_version_id, revision["analysisTemplateVersionId"])

        # 手工提交未显式选链 → 基础解析，不创建运行
        basic = self._kn_submit(token + "-basic", token + " 基础资料",
                                f"# 基础\n\n{token} 基础正文。\n")
        self.assertEqual("BASIC", basic["analysisMode"])
        self.assertIsNone(basic["analysisRunId"])
        basic_revision = self.api.request(
            "GET", "/knowledge-ingest/material-revisions/" + basic["revisionId"])
        self.assertEqual("BASIC", basic_revision["analysisMode"])
        self.assertIsNone(basic_revision["analysisTemplateKey"])
        self.assertEqual([], self.api.request(
            "GET",
            f"/knowledge-ingest/material-revisions/{basic['revisionId']}/analysis-runs"))

    def test_knowledge_analysis_execution(self):
        """CAP-119 FR-12：顺序执行落产物、必要失败暂停、非必要跳过理由、重试复用成功步骤。"""
        token = "E2E-KN-RUN-" + uuid.uuid4().hex[:8].upper()
        key = token.lower()
        text = (f"# 第一节\n\n{token} 内容一。\n\n"
                f"## 子节\n\n{token} 内容二。\n\n"
                f"# 第三节\n\n{token} 内容三。\n")

        def create_template(suffix, steps):
            tpl = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
                "templateKey": key + suffix, "name": token + suffix, "steps": steps})
            version_id = tpl["versions"][0]["id"]
            self.api.request(
                "POST", f"/knowledge-ingest/analysis-template-versions/{version_id}/publish")
            return version_id

        ok_step = {"stepKey": "structure", "name": "结构整理",
                   "pluginId": "structure-basic", "pluginVersion": "1",
                   "config": {"maxSections": "2"}}

        # 顺序执行：两步都成功，逐步落产物与输入指纹
        version_ok = create_template("-ok", [
            ok_step,
            {"stepKey": "structure2", "name": "二次整理", "pluginId": "structure-basic",
             "pluginVersion": "1", "config": {"maxSections": "1"}, "maxAttempts": 2},
        ])
        receipt = self._kn_submit(token + "-ok", token + " 顺序资料", text,
                                  analysis_template_version_id=version_ok)
        run = self._kn_wait_analysis_run(receipt["analysisRunId"])
        self.assertEqual("SUCCEEDED", run["status"])
        self.assertEqual(["SUCCEEDED", "SUCCEEDED"], [s["status"] for s in run["steps"]])
        for step in run["steps"]:
            self.assertEqual(1, step["attempts"])
            self.assertTrue(step["artifactId"])
            self.assertEqual(64, len(step["inputFingerprint"]))
            self.assertIsNone(step["error"])
        # 分析步骤产物按步骤单独读取，不混入基础解析产物
        artifacts = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{receipt['revisionId']}/artifacts")
        self.assertEqual(["PARSED_TEXT"], [a["artifactType"] for a in artifacts])
        self.api.request("POST", f"/knowledge-ingest/analysis-runs/{run['id']}/retry", expected=409)

        # 必要步骤失败：重试达上限后失败，运行失败
        version_fail = create_template("-fail", [
            {"stepKey": "structure", "name": "结构整理", "pluginId": "structure-basic",
             "pluginVersion": "1", "config": {"maxSections": "2"}},
            {"stepKey": "broken", "name": "坏步骤", "pluginId": "structure-basic",
             "pluginVersion": "1", "config": {"maxSections": "abc"}, "maxAttempts": 2},
        ])
        receipt_fail = self._kn_submit(token + "-fail", token + " 失败资料", text,
                                       analysis_template_version_id=version_fail)
        failed = self._kn_wait_analysis_run(receipt_fail["analysisRunId"])
        self.assertEqual("FAILED", failed["status"])
        self.assertIn("必要步骤", failed["error"])
        first, broken = failed["steps"]
        self.assertEqual("SUCCEEDED", first["status"])
        self.assertEqual(1, first["attempts"])
        self.assertEqual("FAILED", broken["status"])
        self.assertEqual(2, broken["attempts"])
        self.assertIn("maxSections", broken["error"])

        # 重试：已成功步骤复用（尝试次数与产物不变），坏步骤从未完成状态继续
        retried = self.api.request(
            "POST", f"/knowledge-ingest/analysis-runs/{failed['id']}/retry")
        self.assertEqual("QUEUED", retried["status"])
        self.assertEqual("SUCCEEDED", retried["steps"][0]["status"])
        self.assertEqual("PENDING", retried["steps"][1]["status"])
        retried_done = self._kn_wait_analysis_run(failed["id"])
        self.assertEqual("FAILED", retried_done["status"])
        self.assertEqual(1, retried_done["steps"][0]["attempts"])
        self.assertEqual(first["artifactId"], retried_done["steps"][0]["artifactId"])
        self.assertGreater(retried_done["steps"][1]["attempts"], 2)

        # 非必要步骤失败：记跳过理由并继续后续步骤
        version_optional = create_template("-opt", [
            {"stepKey": "structure", "name": "结构整理", "pluginId": "structure-basic",
             "pluginVersion": "1", "config": {"maxSections": "2"}},
            {"stepKey": "optional", "name": "可选项", "pluginId": "structure-basic",
             "pluginVersion": "1", "config": {"maxSections": "x"}, "required": False},
            {"stepKey": "tail", "name": "收尾", "pluginId": "structure-basic",
             "pluginVersion": "1", "config": {"maxSections": "1"}},
        ])
        receipt_opt = self._kn_submit(token + "-opt", token + " 可选资料", text,
                                      analysis_template_version_id=version_optional)
        optional_run = self._kn_wait_analysis_run(receipt_opt["analysisRunId"])
        self.assertEqual("SUCCEEDED", optional_run["status"])
        self.assertEqual(["SUCCEEDED", "SKIPPED", "SUCCEEDED"],
                         [s["status"] for s in optional_run["steps"]])
        self.assertIn("非必要步骤执行失败", optional_run["steps"][1]["error"])
        self.assertTrue(optional_run["steps"][2]["artifactId"])

    def test_knowledge_analysis_fingerprint(self):
        """CAP-119 FR-18：输入全一致复用历史产物不重跑；模板/配置变化失效上游并重算下游、记录原因。"""
        token = "E2E-KN-FP-" + uuid.uuid4().hex[:8].upper()
        key = token.lower()
        text = (f"# 第一节\n\n{token} 内容一。\n\n"
                f"# 第二节\n\n{token} 内容二。\n\n"
                f"# 第三节\n\n{token} 内容三。\n")

        def create_template(suffix, steps):
            tpl = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
                "templateKey": key + suffix, "name": token + suffix, "steps": steps})
            version_id = tpl["versions"][0]["id"]
            self.api.request(
                "POST", f"/knowledge-ingest/analysis-template-versions/{version_id}/publish")
            return tpl["template"]["id"], version_id

        step_one = {"stepKey": "structure", "name": "结构整理",
                    "pluginId": "structure-basic", "pluginVersion": "1",
                    "config": {"maxSections": "2"}}
        step_two = {"stepKey": "tail", "name": "收尾", "pluginId": "structure-basic",
                    "pluginVersion": "1", "config": {"maxSections": "1"}}
        template_id, version_id = create_template("-fp", [step_one, step_two])
        receipt = self._kn_submit(token + "-fp", token + " 指纹资料", text,
                                  analysis_template_version_id=version_id)
        first = self._kn_wait_analysis_run(receipt["analysisRunId"])
        self.assertEqual("SUCCEEDED", first["status"])
        for step in first["steps"]:
            self.assertIsNone(step["reuseSourceStepRunId"])
            self.assertIsNone(step["invalidatedReason"])

        # 同模板版本重新选链：输入指纹全部一致 → 两步都复用历史产物，不重跑、不记失效
        again = self.api.request(
            "POST", f"/knowledge-ingest/material-revisions/{receipt['revisionId']}/analysis-runs",
            {"templateVersionId": version_id})
        second = self._kn_wait_analysis_run(again["id"])
        self.assertEqual("SUCCEEDED", second["status"])
        for old, reused in zip(first["steps"], second["steps"]):
            self.assertEqual(old["id"], reused["reuseSourceStepRunId"])
            self.assertIsNone(reused["invalidatedReason"])
            self.assertEqual(old["inputFingerprint"], reused["inputFingerprint"])
            self.assertEqual(0, reused["attempts"])  # 复用不执行插件、不计尝试
            self.assertTrue(reused["artifactId"])
            self.assertNotEqual(old["artifactId"], reused["artifactId"])

        # 追加版本只改步骤一配置并发布：步骤一失效重算，步骤二因上游产物变化受影响重算
        changed = dict(step_one)
        changed["config"] = {"maxSections": "1"}
        version_two = self.api.request(
            "POST", f"/knowledge-ingest/analysis-templates/{template_id}/versions",
            {"steps": [changed, step_two], "note": "缩小章节数"})
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{version_two['id']}/publish")
        third_receipt = self.api.request(
            "POST", f"/knowledge-ingest/material-revisions/{receipt['revisionId']}/analysis-runs",
            {"templateVersionId": version_two["id"]})
        third = self._kn_wait_analysis_run(third_receipt["id"])
        self.assertEqual("SUCCEEDED", third["status"])
        upstream, downstream = third["steps"]
        self.assertIsNone(upstream["reuseSourceStepRunId"])
        self.assertIn("步骤配置", upstream["invalidatedReason"])
        self.assertIn("模板版本", upstream["invalidatedReason"])
        self.assertNotEqual(second["steps"][0]["inputFingerprint"], upstream["inputFingerprint"])
        self.assertIsNone(downstream["reuseSourceStepRunId"])
        self.assertIn("上游产物", downstream["invalidatedReason"])
        self.assertNotEqual(second["steps"][1]["inputFingerprint"],
                            downstream["inputFingerprint"])
        self.assertEqual(["SUCCEEDED", "SUCCEEDED"], [s["status"] for s in third["steps"]])

    def test_knowledge_analysis_batch(self):
        """CAP-119 FR-19：批量发起按资料最新修订去重、发起前逐项记跳过原因；部分失败落
        PARTIAL 不包装成全量成功；逐项/整体重试只复位失败与跳过条目。"""
        token = "E2E-KN-BATCH-" + uuid.uuid4().hex[:8].upper()
        key = token.lower()
        text = (f"# 第一节\n\n{token} 内容一。\n\n"
                f"# 第二节\n\n{token} 内容二。\n")
        step = {"stepKey": "structure", "name": "结构整理",
                "pluginId": "structure-basic", "pluginVersion": "1",
                "config": {"maxSections": "2"}}
        tpl = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-batch", "name": token + " 批量模板",
            "businessDomains": ["TECH"], "contentTypes": ["GUIDE"], "steps": [step]})
        version_id = tpl["versions"][0]["id"]
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{version_id}/publish")

        def submit(suffix, types=("GUIDE",), with_template=True):
            receipt = self._kn_submit(
                token + suffix, token + " " + suffix, text, types=types,
                analysis_template_version_id=version_id if with_template else None)
            if with_template:
                run = self._kn_wait_analysis_run(receipt["analysisRunId"])
                self.assertEqual("SUCCEEDED", run["status"])
            return receipt

        first = submit("-甲")
        second = submit("-乙")
        mismatch = submit("-丙", types=("PARAM",), with_template=False)

        def wait_batch(batch_id, timeout=120):
            deadline = time.monotonic() + timeout
            while True:
                detail = self.api.request(
                    "GET", f"/knowledge-ingest/analysis-batches/{batch_id}")
                if detail["batch"]["status"] not in ("QUEUED", "RUNNING"):
                    return detail
                self.assertLess(time.monotonic(), deadline,
                                f"批量分析 {batch_id} 未在 {timeout}s 内结束")
                time.sleep(1)

        # 发起：重复目标去重（materialIds 与 revisionIds 指向同一修订只留一条），
        # 不存在的修订/资料与分类不兼容条目直接记 SKIPPED，不阻断整批
        created = self.api.request("POST", "/knowledge-ingest/analysis-batches", {
            "templateVersionId": version_id,
            "materialIds": [first["materialId"], second["materialId"],
                            first["materialId"], mismatch["materialId"], "mat-missing"],
            "revisionIds": [first["revisionId"], second["revisionId"], "rev-missing"],
            "name": token + " 批量分析",
            "concurrency": 2,
        })
        batch = created["batch"]
        batch_id = batch["id"]
        self.assertEqual("QUEUED", batch["status"])
        self.assertEqual(2, batch["concurrency"])
        self.assertEqual(5, batch["total"])
        self.assertEqual(2, batch["pending"])
        self.assertEqual(3, batch["skipped"])
        by_revision = {i["revisionId"]: i for i in created["items"] if i["revisionId"]}
        self.assertEqual("PENDING", by_revision[first["revisionId"]]["status"])
        self.assertEqual("PENDING", by_revision[second["revisionId"]]["status"])
        self.assertEqual("SKIPPED", by_revision["rev-missing"]["status"])
        self.assertIn("无权读取", by_revision["rev-missing"]["reason"])
        mismatch_item = next(i for i in created["items"]
                             if i["materialId"] == mismatch["materialId"])
        self.assertEqual("SKIPPED", mismatch_item["status"])
        self.assertIn("不匹配", mismatch_item["reason"])
        missing_material = next(i for i in created["items"] if i["materialId"] == "mat-missing")
        self.assertEqual("SKIPPED", missing_material["status"])

        # 执行结束：2 成功 3 跳过 → PARTIAL，绝不包装为全量成功；成功条目有运行与产物
        detail = wait_batch(batch_id)
        batch = detail["batch"]
        self.assertEqual("PARTIAL", batch["status"])
        self.assertNotEqual("SUCCEEDED", batch["status"])
        self.assertEqual(2, batch["succeeded"])
        self.assertEqual(0, batch["failed"])
        self.assertEqual(3, batch["skipped"])
        self.assertEqual(0, batch["pending"] + batch["running"])
        self.assertTrue(batch["retryable"])
        self.assertIn("部分失败", batch["error"])
        self.assertIn("成功 2/5", batch["error"])
        succeeded_items = [i for i in detail["items"] if i["status"] == "SUCCEEDED"]
        skipped_items = [i for i in detail["items"] if i["status"] == "SKIPPED"]
        self.assertEqual(2, len(succeeded_items))
        self.assertEqual(3, len(skipped_items))
        for item in succeeded_items:
            self.assertTrue(item["runId"])
            self.assertEqual("SUCCEEDED", item["runStatus"])
            self.assertGreaterEqual(item["attempts"], 1)
        for item in skipped_items:
            self.assertIsNone(item["runId"])
            self.assertTrue(item["reason"])

        listed = self.api.request("GET", "/knowledge-ingest/analysis-batches")
        self.assertIn(batch_id, [b["id"] for b in listed])

        # 成功条目不可重试；失败/跳过条目可逐项重试，批次重新排队
        self.api.request("POST", f"/knowledge-ingest/analysis-batches/{batch_id}/retry",
                         {"itemIds": [succeeded_items[0]["id"]]}, expected=409)
        retried = self.api.request(
            "POST", f"/knowledge-ingest/analysis-batches/{batch_id}/retry",
            {"itemIds": [i["id"] for i in skipped_items]})
        self.assertEqual("QUEUED", retried["batch"]["status"])
        self.assertEqual(3, retried["batch"]["pending"])
        self.assertEqual(2, retried["batch"]["succeeded"])
        again = wait_batch(batch_id)
        self.assertEqual("PARTIAL", again["batch"]["status"])
        self.assertEqual(2, again["batch"]["succeeded"])
        self.assertEqual(3, again["batch"]["skipped"])

        # 整体重试（空 itemIds = 全部失败/跳过条目）同样只影响可重试条目
        retry_all = self.api.request(
            "POST", f"/knowledge-ingest/analysis-batches/{batch_id}/retry")
        self.assertEqual("QUEUED", retry_all["batch"]["status"])
        final = wait_batch(batch_id)
        self.assertEqual("PARTIAL", final["batch"]["status"])
        self.assertEqual(2, final["batch"]["succeeded"])
        self.assertEqual(3, final["batch"]["skipped"])

    def _start_chat_mock(self):
        """起 fixtures/chat-mock.py（随机空端口），就绪后返回其 Api 客户端；随用例清理杀进程树。"""
        from support import Api
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        log = (self.workspace / "chat-mock.log").open("w", encoding="utf-8")
        proc = subprocess.Popen([sys.executable, str(ROOT / "tests" / "fixtures" / "chat-mock.py"),
                                 str(port)], stdout=log, stderr=subprocess.STDOUT,
                                start_new_session=os.name != "nt")

        def stop():
            try:
                if os.name == "nt":
                    subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"], capture_output=True)
                else:
                    try:
                        os.killpg(proc.pid, signal.SIGTERM)
                    except ProcessLookupError:
                        pass
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
            finally:
                log.close()

        self.addCleanup(stop)
        client = Api(f"http://127.0.0.1:{port}")
        deadline = time.monotonic() + 30
        while True:
            self.assertIsNone(proc.poll(), "chat-mock exited before ready; see chat-mock.log")
            try:
                client.request("GET", "/__state")
                return client
            except (OSError, AssertionError):
                self.assertLess(time.monotonic(), deadline, "chat-mock not ready in 30s")
                time.sleep(0.2)

    def test_knowledge_analysis_model(self):
        """CAP-119 FR-13：AI 步骤模型直连（端点/模型/参数落库）、章节选择、结构化结果校验；
        端点缺失与超预算直接失败，不静默降级、不截断正文。"""
        token = "E2E-KN-MODEL-" + uuid.uuid4().hex[:8].upper()
        key = token.lower()
        text = (f"# 总览\n\n{token} 第一段 ALPHA。\n\n"
                f"# 配置\n\n{token} 第二段 BETA。\n\n"
                f"# 附录\n\n{token} 第三段 GAMMA。\n")
        mock = self._start_chat_mock()

        def tool_reply(locator="$firstRef", revision="$revisionId", **overrides):
            reply = {"summary": token + " 摘要",
                     "classification": {"businessDomains": ["TECH"],
                                        "contentTypes": ["GUIDE"]},
                     "candidates": [{
                         "title": token + " 候选", "conclusion": token + " 结论",
                         "evidence": [{"revisionId": revision, "locatorType": "SECTION",
                                       "locator": locator,
                                       "quote": token + " 第一段 ALPHA。"}]}],
                     "pendingReview": []}
            reply.update(overrides)
            mock.request("POST", "/__tool_reply", {"reply": reply})

        def endpoint(name):
            created = self.api.request("POST", "/model-endpoints", {
                "kind": "CHAT", "name": token + " " + name, "provider": "openai-compatible",
                "baseUrl": mock.base, "apiKey": "sk-e2e-kn", "model": "e2e-kn-chat",
                "timeoutSeconds": 10})

            def cleanup():
                try:
                    self.api.request("DELETE", f"/model-endpoints/{created['id']}")
                except AssertionError:  # 用例内主动删过的端点
                    pass

            self.addCleanup(cleanup)
            return created["id"]

        def create_template(suffix, config, endpoint_id):
            step = {"stepKey": "ai", "name": "AI 摘要", "pluginId": "ai-summary",
                    "pluginVersion": "1", "aiRoute": "MODEL", "config": config,
                    "modelEndpointId": endpoint_id, "timeoutSeconds": 30, "maxAttempts": 1}
            tpl = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
                "templateKey": key + suffix, "name": token + suffix,
                "businessDomains": ["TECH"], "contentTypes": ["GUIDE"], "steps": [step]})
            version_id = tpl["versions"][0]["id"]
            self.api.request(
                "POST", f"/knowledge-ingest/analysis-template-versions/{version_id}/publish")
            return version_id

        def submit(suffix, version_id):
            receipt = self._kn_submit(token + suffix, token + " 模型资料", text,
                                      analysis_template_version_id=version_id)
            return receipt, self._kn_wait_analysis_run(receipt["analysisRunId"])

        endpoint_id = endpoint("主端点")
        tool_reply()

        # 成功：工具调用结果通过校验，步骤记录实际端点/模型/调用参数
        version_ok = create_template("-ok", {"maxTokens": "800", "temperature": "0.1"},
                                     endpoint_id)
        receipt_ok, run_ok = submit("-ok", version_ok)
        self.assertEqual("SUCCEEDED", run_ok["status"])
        step_ok = run_ok["steps"][0]
        self.assertEqual("SUCCEEDED", step_ok["status"])
        self.assertEqual(endpoint_id, step_ok["aiEndpointId"])
        self.assertEqual("e2e-kn-chat", step_ok["aiModel"])
        params_ok = json.loads(step_ok["aiParams"])
        self.assertEqual(endpoint_id, params_ok["endpointId"])
        self.assertEqual("e2e-kn-chat", params_ok["model"])
        self.assertEqual(0.1, params_ok["temperature"])
        self.assertEqual(800, params_ok["maxOutputTokens"])
        self.assertEqual([], params_ok["sectionRefs"])
        self.assertEqual(receipt_ok["revisionId"], params_ok["inputRevisionId"])
        self.assertEqual("tool", params_ok["structuredVia"])
        self.assertEqual("tool_calls", params_ok["finishReason"])
        self.assertGreater(params_ok["inputChars"], 0)
        # 请求确实带 function calling 工具，提示词含授权修订与目录引用
        request = mock.request("GET", "/__state")["requests"][-1]
        self.assertTrue(request["hasTools"])
        self.assertIn("emit_analysis", request["toolNames"])
        user = request["messages"][-1]["content"]
        self.assertTrue(user.startswith("资料修订：" + receipt_ok["revisionId"]))
        self.assertIn("- L1 总览", user)
        self.assertIn(token + " 第一段 ALPHA。", user)

        # 空工具参数但正文是合法 JSON：直接采用正文，不多调一次模型
        content_result = {"summary": token + " 正文摘要",
                          "classification": {"businessDomains": ["TECH"],
                                             "contentTypes": ["GUIDE"]},
                          "candidates": [], "pendingReview": []}
        content_json = json.dumps(content_result, ensure_ascii=False)
        mock.request("POST", "/__tool_reply", {
            "reply": content_result, "arguments": "", "content": content_json})
        request_count = len(mock.request("GET", "/__state")["requests"])
        _, run_content = submit("-empty-content",
                                create_template("-empty-content", {}, endpoint_id))
        self.assertEqual("SUCCEEDED", run_content["status"])
        params_content = json.loads(run_content["steps"][0]["aiParams"])
        self.assertEqual("content", params_content["structuredVia"])
        self.assertEqual(1, params_content["modelCalls"])
        requests = mock.request("GET", "/__state")["requests"]
        self.assertEqual(request_count + 1, len(requests))

        # 空工具参数且正文为空：同一资料去掉 tools 重试一次，改收纯 JSON 正文
        mock.request("POST", "/__tool_reply", {
            "reply": content_result, "arguments": "", "content": ""})
        mock.request("POST", "/__reply", {"reply": content_json})
        request_count = len(requests)
        _, run_retry = submit("-empty-retry",
                              create_template("-empty-retry", {}, endpoint_id))
        self.assertEqual("SUCCEEDED", run_retry["status"])
        params_retry = json.loads(run_retry["steps"][0]["aiParams"])
        self.assertEqual("content-retry", params_retry["structuredVia"])
        self.assertEqual(2, params_retry["modelCalls"])
        self.assertEqual("empty-tool-arguments", params_retry["fallbackReason"])
        self.assertEqual("tool_calls", params_retry["initialFinishReason"])
        self.assertEqual("stop", params_retry["finishReason"])
        self.assertEqual(4, params_retry["promptTokens"])
        self.assertEqual(3, params_retry["completionTokens"])
        requests = mock.request("GET", "/__state")["requests"]
        self.assertEqual(request_count + 2, len(requests))
        retry_request = requests[-1]
        self.assertFalse(retry_request["hasTools"])
        self.assertIn("不要调用工具", retry_request["messages"][0]["content"])
        self.assertNotIn("必须调用工具", retry_request["messages"][0]["content"])

        # 章节选择：只把所选章节正文送模型，参数记录所选 ref
        tool_reply(locator="L5")
        version_sel = create_template("-sel", {"sectionRefs": "L5"}, endpoint_id)
        _, run_sel = submit("-sel", version_sel)
        self.assertEqual("SUCCEEDED", run_sel["status"])
        params_sel = json.loads(run_sel["steps"][0]["aiParams"])
        self.assertEqual(["L5"], params_sel["sectionRefs"])
        self.assertLess(params_sel["inputChars"], params_ok["inputChars"])
        user_sel = mock.request("GET", "/__state")["requests"][-1]["messages"][-1]["content"]
        self.assertIn("[L5] 配置", user_sel)
        self.assertIn(token + " 第二段 BETA。", user_sel)
        self.assertNotIn("ALPHA", user_sel)
        self.assertNotIn("GAMMA", user_sel)

        # 授权范围：证据指向本次任务之外的修订 → 步骤失败
        tool_reply(revision="rev-not-authorized")
        _, run_rev = submit("-rev", create_template("-rev", {}, endpoint_id))
        self.assertEqual("FAILED", run_rev["status"])
        self.assertIn("超出本次任务授权范围", run_rev["steps"][0]["error"])

        # 引用存在性：locator 不是目录 ref → 步骤失败
        tool_reply(locator="L999")
        _, run_loc = submit("-loc", create_template("-loc", {"sectionRefs": "L5"},
                                                    endpoint_id))
        self.assertEqual("FAILED", run_loc["status"])
        self.assertIn("locator 引用了不存在的章节: L999", run_loc["steps"][0]["error"])

        # 输入预算：超预算直接失败并提示缩小章节/提高预算，正文不截断
        _, run_budget = submit("-budget",
                               create_template("-budget", {"maxInputTokens": "10"},
                                               endpoint_id))
        self.assertEqual("FAILED", run_budget["status"])
        error_budget = run_budget["steps"][0]["error"]
        self.assertIn("超过步骤预算 10 tokens", error_budget)
        self.assertIn("正文未截断", error_budget)

        # 步骤指定端点被删 → 失败，不回落默认端点
        disabled_id = endpoint("停用端点")
        version_off = create_template("-off", {}, disabled_id)
        self.api.request("DELETE", f"/model-endpoints/{disabled_id}")
        _, run_off = submit("-off", version_off)
        self.assertEqual("FAILED", run_off["status"])
        self.assertIn(f"步骤指定的模型端点不存在或已停用: {disabled_id}",
                      run_off["steps"][0]["error"])

    def test_knowledge_analysis_multi(self):
        """CAP-119 FR-14：多资料分析——授权修订全部参与提示、结果聚合、跨修订证据、
        越权修订 404 与少于两份 400。"""
        token = "E2E-KN-MULTI-" + uuid.uuid4().hex[:8].upper()
        key = token.lower()
        text1 = f"# 主资料总览\n\n{token} 主资料 ALPHA。\n\n# 主资料配置\n\n{token} 主配置 BETA。\n"
        text2 = f"# 协同资料总览\n\n{token} 协同资料 GAMMA。\n\n# 协同资料配置\n\n{token} 协配置 DELTA。\n"
        text3 = f"# 第三资料总览\n\n{token} 第三资料 EPSILON。\n"
        mock = self._start_chat_mock()

        def tool_reply(revision="$revisionId", locator="$firstRef"):
            mock.request("POST", "/__tool_reply", {"reply": {
                "summary": token + " 多资料摘要",
                "classification": {"businessDomains": ["TECH"], "contentTypes": ["GUIDE"]},
                "candidates": [{
                    "title": token + " 多资料候选", "conclusion": token + " 结论",
                    "evidence": [{"revisionId": revision, "locatorType": "SECTION",
                                  "locator": locator, "quote": token + " 主资料 ALPHA。"}]}],
                "differences": [{"type": "VERSION", "description": token + " 版本差异"}],
                "conflicts": [{"description": token + " 同条件冲突"}],
                "evidenceGaps": [], "pendingReview": []}})

        created = self.api.request("POST", "/model-endpoints", {
            "kind": "CHAT", "name": token + " 多资料端点", "provider": "openai-compatible",
            "baseUrl": mock.base, "apiKey": "sk-e2e-kn", "model": "e2e-kn-chat",
            "timeoutSeconds": 10})
        self.addCleanup(lambda: self.api.request(
            "DELETE", f"/model-endpoints/{created['id']}"))
        step = {"stepKey": "ai", "name": "AI 摘要", "pluginId": "ai-summary",
                "pluginVersion": "1", "aiRoute": "MODEL", "config": {},
                "modelEndpointId": created["id"], "timeoutSeconds": 30, "maxAttempts": 1}
        tpl = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-multi", "name": token + " 多资料模板",
            "businessDomains": ["TECH"], "contentTypes": ["GUIDE"], "steps": [step]})
        version_id = tpl["versions"][0]["id"]
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{version_id}/publish")

        def submit(suffix, text):
            tool_reply()
            receipt = self._kn_submit(token + suffix, token + " " + suffix, text,
                                      analysis_template_version_id=version_id)
            run = self._kn_wait_analysis_run(receipt["analysisRunId"])
            self.assertEqual("SUCCEEDED", run["status"])
            return receipt["revisionId"]

        rev1 = submit("-主资料", text1)
        rev2 = submit("-协同资料", text2)

        # 多资料分析：首项为主资料，全部修订写入任务快照，提示词包含两份资料
        tool_reply()
        run = self.api.request("POST", "/knowledge-ingest/analysis-runs", {
            "templateVersionId": version_id, "revisionIds": [rev1, rev2]})
        self.assertEqual(rev1, run["revisionId"])
        self.assertEqual([rev1, rev2], run["inputRevisionIds"])
        run = self._kn_wait_analysis_run(run["id"])
        self.assertEqual("SUCCEEDED", run["status"])
        params = json.loads(run["steps"][0]["aiParams"])
        self.assertEqual(rev1, params["inputRevisionId"])
        self.assertEqual([rev1, rev2], params["inputRevisionIds"])
        user = mock.request("GET", "/__state")["requests"][-1]["messages"][-1]["content"]
        self.assertIn(f"资料修订：{rev1}\n角色：主资料", user)
        self.assertIn(f"资料修订：{rev2}\n角色：协同资料", user)
        self.assertIn(token + " 主资料 ALPHA。", user)
        self.assertIn(token + " 协同资料 GAMMA。", user)

        # 结果聚合：摘要/候选/差异/冲突按步骤产物汇总
        result = self.api.request("GET", f"/knowledge-ingest/analysis-runs/{run['id']}/result")
        self.assertEqual([rev1, rev2], result["inputRevisionIds"])
        self.assertEqual(token + " 多资料摘要", result["summary"])
        self.assertEqual(1, len(result["candidates"]))
        self.assertEqual("VERSION", result["differences"][0]["type"])
        self.assertEqual(1, len(result["conflicts"]))
        self.assertEqual("SUCCEEDED", result["status"])

        # 证据可指向本次授权的协同资料修订。换一份新主资料再跑：相同修订集合的重跑会
        # 命中 FR-18 指纹复用、直接复制上一运行的成功步骤产物而不真正执行，新回复不会生效
        rev3 = submit("-第三资料", text3)
        tool_reply(revision=rev2, locator="L1")
        run2 = self.api.request("POST", "/knowledge-ingest/analysis-runs", {
            "templateVersionId": version_id, "revisionIds": [rev3, rev2]})
        run2 = self._kn_wait_analysis_run(run2["id"])
        self.assertEqual("SUCCEEDED", run2["status"])
        result2 = self.api.request("GET", f"/knowledge-ingest/analysis-runs/{run2['id']}/result")
        evidence = result2["candidates"][0]["evidence"][0]
        self.assertEqual(rev2, evidence["revisionId"])

        # 越权/不存在的修订按 404 拒绝，不泄露存在性；少于两份直接 400
        self.api.request("POST", "/knowledge-ingest/analysis-runs", {
            "templateVersionId": version_id,
            "revisionIds": [rev1, "rev-not-authorized"]}, expected=404)
        self.api.request("POST", "/knowledge-ingest/analysis-runs", {
            "templateVersionId": version_id, "revisionIds": [rev1]}, expected=400)

    def test_knowledge_analysis_runner(self):
        """CAP-119 FR-17：AI 步骤改走 Agent Runner——发布前校验平台默认节点在线；one-shot
        只读执行、记录会话 ID，结果仍按 FR-13 校验；Runner 不可用即失败，不回落模型直连。"""
        token = "E2E-KN-RUNNER-" + uuid.uuid4().hex[:8].upper()
        key = token.lower()
        # 证据必须引用服务端生成的修订 ID 与目录 ref，随资料正文上传时未知：fake 在 EOF
        # 产出阶段按提示词替换 {{revisionId}} / {{firstRef}}（CAP-119 FR-17 E2E 钩子）
        directive = "__FAKE_EOF_RESULT__=" + json.dumps({
            "summary": token + " Runner 摘要",
            "classification": {"businessDomains": ["TECH"], "contentTypes": ["GUIDE"]},
            "candidates": [{
                "title": token + " Runner 候选", "conclusion": token + " Runner 结论",
                "evidence": [{"revisionId": "{{revisionId}}", "locatorType": "SECTION",
                              "locator": "{{firstRef}}",
                              "quote": token + " 第一段 ALPHA。"}]}],
            "pendingReview": []}, ensure_ascii=False)
        text = (f"# 总览\n\n{token} 第一段 ALPHA。\n\n{directive}\n\n"
                f"# 配置\n\n{token} 第二段 BETA。\n")

        def create_template(suffix, **step_overrides):
            step = {"stepKey": "ai", "name": "AI 摘要", "pluginId": "ai-summary",
                    "pluginVersion": "1", "aiRoute": "RUNNER", "config": {},
                    "timeoutSeconds": 60, "maxAttempts": 1}
            step.update(step_overrides)
            tpl = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
                "templateKey": key + suffix, "name": token + suffix,
                "businessDomains": ["TECH"], "contentTypes": ["GUIDE"], "steps": [step]})
            return tpl["versions"][0]["id"]

        def publish(version_id, expected=200):
            return self.api.request(
                "POST", f"/knowledge-ingest/analysis-template-versions/{version_id}/publish",
                expected=expected)

        # 路由互斥：Runner 路由不能同时钉模型端点
        self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-mix", "name": token + "-mix",
            "businessDomains": ["TECH"], "contentTypes": ["GUIDE"],
            "steps": [{"stepKey": "ai", "name": "AI 摘要", "pluginId": "ai-summary",
                       "pluginVersion": "1", "aiRoute": "RUNNER", "config": {},
                       "modelEndpointId": 1, "timeoutSeconds": 60, "maxAttempts": 1}]},
            expected=400)

        # 清零平台默认节点：未配置默认节点发布即失败（不静默切模型直连）
        for node in self.api.request("GET", "/agent-nodes"):
            self.api.request("POST", f"/agent-nodes/{node['id']}/unset-default")
        publish(create_template("-no-node"), expected=400)
        # 离线节点做默认：同样拒绝发布
        offline = self._cap104_create_node("e2e-kn-offline-" + uuid.uuid4().hex[:8])
        self.api.request("POST", f"/agent-nodes/{offline}/default")
        publish(create_template("-offline"), expected=400)

        # 起 fake runner 并设为平台默认：发布通过
        node_id = self._cap104_start_runner("e2e-kn-runner-" + uuid.uuid4().hex[:8])
        self.api.request("POST", f"/agent-nodes/{node_id}/default")
        self.addCleanup(self.api.request, "POST", f"/agent-nodes/{node_id}/unset-default")
        version_id = create_template("-ok")
        publish(version_id)

        receipt = self._kn_submit(token + "-ok", token + " Runner 资料", text,
                                  analysis_template_version_id=version_id)
        run = self._kn_wait_analysis_run(receipt["analysisRunId"])
        self.assertEqual("SUCCEEDED", run["status"])
        step = run["steps"][0]
        self.assertEqual("SUCCEEDED", step["status"])
        self.assertEqual("RUNNER", step["aiRoute"])
        self.assertTrue(step["aiSessionId"], "Runner 步骤必须记录 one-shot 会话 ID")
        self.assertIsNone(step["aiEndpointId"])
        self.assertIsNone(step["aiModel"])
        params = json.loads(step["aiParams"])
        self.assertEqual("RUNNER", params["route"])
        self.assertEqual(step["aiSessionId"], params["sessionId"])
        self.assertEqual(60, params["timeoutSeconds"])
        self.assertEqual([], params["sectionRefs"])
        self.assertEqual("runner-content", params["structuredVia"])
        self.assertEqual(receipt["revisionId"], params["inputRevisionId"])
        # 执行痕迹可回溯：one-shot 会话在会话域里查得到
        session = self.api.request("GET", "/sessions/" + step["aiSessionId"])
        self.assertEqual(step["aiSessionId"], session["id"])
        # 结果仍按 FR-13 校验：占位符已替换为真实修订与章节 ref
        result = self.api.request(
            "GET", f"/knowledge-ingest/analysis-runs/{receipt['analysisRunId']}/result")
        self.assertEqual(token + " Runner 摘要", result["summary"])
        evidence = result["candidates"][0]["evidence"][0]
        self.assertEqual(receipt["revisionId"], evidence["revisionId"])
        self.assertEqual("L1", evidence["locator"])

    def test_knowledge_analysis_flowback(self):
        """CAP-119 FR-15：分析成果回流——选中候选生成新草稿并保留上游任务、证据与授权
        输入清单；AI 分类只落建议值，草稿仍走 FR-05 审核发布；重跑只新增草稿不改历史。"""
        token = "E2E-KN-FLOW-" + uuid.uuid4().hex[:8].upper()
        key = token.lower()
        text1 = f"# 主资料总览\n\n{token} 主资料 ALPHA。\n"
        text2 = f"# 协同资料配置\n\n{token} 协同资料 BETA。\n"
        mock = self._start_chat_mock()

        def tool_reply():
            mock.request("POST", "/__tool_reply", {"reply": {
                "summary": token + " 回流摘要",
                "classification": {"businessDomains": ["TECH"], "contentTypes": ["GUIDE"]},
                "candidates": [{
                    "title": token + " 回流候选", "conclusion": token + " 回流结论",
                    "applicability": [{"dimension": "VERSION", "operator": "EQ", "value": "E2E"}],
                    "needsVerification": True,
                    "evidence": [{"revisionId": "$revisionId", "locatorType": "SECTION",
                                  "locator": "L1", "quote": token + " 主资料 ALPHA。"}]}],
                "differences": [], "conflicts": [], "evidenceGaps": [], "pendingReview": []}})

        created = self.api.request("POST", "/model-endpoints", {
            "kind": "CHAT", "name": token + " 回流端点", "provider": "openai-compatible",
            "baseUrl": mock.base, "apiKey": "sk-e2e-kn", "model": "e2e-kn-chat",
            "timeoutSeconds": 10})
        self.addCleanup(lambda: self.api.request(
            "DELETE", f"/model-endpoints/{created['id']}"))
        step = {"stepKey": "ai", "name": "AI 摘要", "pluginId": "ai-summary",
                "pluginVersion": "1", "aiRoute": "MODEL", "config": {},
                "modelEndpointId": created["id"], "timeoutSeconds": 30, "maxAttempts": 1}
        tpl = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-flow", "name": token + " 回流模板",
            "businessDomains": ["TECH"], "contentTypes": ["GUIDE"], "steps": [step]})
        version_id = tpl["versions"][0]["id"]
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{version_id}/publish")

        def submit(text):
            tool_reply()
            receipt = self._kn_submit(token + "-" + uuid.uuid4().hex[:6], token + " 资料",
                                      text, analysis_template_version_id=version_id)
            run = self._kn_wait_analysis_run(receipt["analysisRunId"])
            self.assertEqual("SUCCEEDED", run["status"])
            return receipt["revisionId"]

        rev1 = submit(text1)
        rev2 = submit(text2)

        # 先跑一次多资料分析，回流的草稿必须绑定该任务与授权输入清单
        tool_reply()
        run = self.api.request("POST", "/knowledge-ingest/analysis-runs", {
            "templateVersionId": version_id, "revisionIds": [rev1, rev2]})
        run = self._kn_wait_analysis_run(run["id"])
        self.assertEqual("SUCCEEDED", run["status"])

        drafts = self.api.request(
            "POST", f"/knowledge-ingest/analysis-runs/{run['id']}/drafts",
            {"candidateIndexes": []})
        self.assertEqual(1, len(drafts))
        draft = drafts[0]
        self.assertEqual("DRAFT", draft["status"])
        self.assertTrue(draft["needsVerification"])
        self.assertEqual(run["id"], draft["upstreamAnalysisRunId"])
        self.assertEqual([rev1, rev2], draft["upstreamInputRevisionIds"])
        self.assertEqual(rev1, draft["evidence"][0]["materialRevisionId"])
        self.assertEqual("L1", draft["evidence"][0]["locator"])
        # AI 分类只写建议值，人工确认留到审核环节
        self.assertEqual(["TECH"], [d["code"] for d in draft["businessDomains"]])
        self.assertEqual({"SUGGESTED"},
                         {d["valueSource"] for d in draft["businessDomains"]})
        self.assertEqual({"SUGGESTED"},
                         {c["valueSource"] for c in draft["contentTypes"]})
        # 适用性由 AI 给出但未确认
        self.assertEqual("VERSION", draft["applicability"][0]["dimension"])
        self.assertFalse(draft["applicability"][0]["confirmed"])

        # 越界候选下标直接 400，不生成任何草稿
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-runs/{run['id']}/drafts",
            {"candidateIndexes": [5]}, expected=400)

        # 重跑分析只新增结果与草稿，已生成的草稿不被覆盖
        tool_reply()
        run2 = self.api.request("POST", "/knowledge-ingest/analysis-runs", {
            "templateVersionId": version_id, "revisionIds": [rev1, rev2]})
        run2 = self._kn_wait_analysis_run(run2["id"])
        self.assertEqual("SUCCEEDED", run2["status"])
        drafts2 = self.api.request(
            "POST", f"/knowledge-ingest/analysis-runs/{run2['id']}/drafts", {})
        self.assertEqual(1, len(drafts2))
        self.assertNotEqual(draft["id"], drafts2[0]["id"])
        self.assertEqual(run2["id"], drafts2[0]["upstreamAnalysisRunId"])
        kept = self.api.request("GET", "/knowledge-ingest/items/" + draft["itemId"])
        self.assertEqual("DRAFT", kept["item"]["status"])
        self.assertEqual(draft["id"], kept["revisions"][0]["id"])
        self.assertEqual(draft["title"], kept["revisions"][0]["title"])

        # 草稿走 FR-05：先以 AI 建议值提交发布必然被拦（无人工确认主分类）
        self.api.request(
            "POST", f"/knowledge-ingest/item-revisions/{draft['id']}/submit")
        self.api.request(
            "POST", f"/knowledge-ingest/item-revisions/{draft['id']}/review",
            {"action": "PUBLISH"}, expected=409)
        self.api.request(
            "POST", f"/knowledge-ingest/item-revisions/{draft['id']}/review",
            {"action": "RETURN", "comment": token + " 需人工确认分类与版本"})

        # 作者确认分类与适用版本，并保留上游任务/授权输入清单后重新提交发布
        body = {
            "title": draft["title"], "conclusion": draft["conclusion"],
            "businessDomains": ["TECH"], "primaryBusinessDomain": "TECH",
            "contentTypes": ["GUIDE"], "primaryContentType": "GUIDE",
            "evidence": [{"materialRevisionId": e["materialRevisionId"],
                          "locatorType": e["locatorType"], "locator": e["locator"],
                          "quote": e["quote"]} for e in draft["evidence"]],
            "applicability": [{"dimension": a["dimension"], "operator": a["operator"],
                               "value": a["value"], "startValue": a["startValue"],
                               "endValue": a["endValue"], "unit": a["unit"],
                               "confirmed": True} for a in draft["applicability"]],
            "upstreamAnalysisRunId": draft["upstreamAnalysisRunId"],
            "upstreamInputRevisionIds": draft["upstreamInputRevisionIds"],
            "suggestedBusinessDomains": [d["code"] for d in draft["businessDomains"]
                                         if d["valueSource"] == "SUGGESTED"],
            "suggestedContentTypes": [c["code"] for c in draft["contentTypes"]
                                      if c["valueSource"] == "SUGGESTED"],
            "needsVerification": False,
        }
        saved = self.api.request(
            "PUT", f"/knowledge-ingest/item-revisions/{draft['id']}/draft", body)
        self.assertEqual(run["id"], saved["upstreamAnalysisRunId"])
        self.assertEqual([rev1, rev2], saved["upstreamInputRevisionIds"])
        self.assertIn("TECH", {d["code"] for d in saved["businessDomains"]
                               if d["valueSource"] == "CONFIRMED"})
        self.assertTrue(saved["applicability"][0]["confirmed"])

        published = self._kn_publish(draft["id"])
        self.assertEqual("PUBLISHED", published["status"])
        self.assertEqual(run["id"], published["upstreamAnalysisRunId"])
        self.assertEqual([rev1, rev2], published["upstreamInputRevisionIds"])

        # 已发布修订不可改写：再次保存草稿被 409 拒绝
        self.api.request(
            "PUT", f"/knowledge-ingest/item-revisions/{draft['id']}/draft",
            body, expected=409)
        item = self.api.request("GET", "/knowledge-ingest/items/" + draft["itemId"])
        self.assertEqual("PUBLISHED", item["item"]["status"])
        self.assertEqual(draft["id"], item["item"]["currentPublishedRevisionId"])

    def test_knowledge_item_delete(self):
        """CAP-119 FR-22：知识条目删除——草稿修订可删且删除最后一版连条目一并移除；
        待审核须先退回、已发布永不删（走归档）；新草稿删除后条目回到已发布且修订号
        不复用；已归档修订可删；条目级删除要求无已发布/待审核修订并级联关系行。"""
        token = "E2E-KN-DEL-" + uuid.uuid4().hex[:8].upper()
        receipt = self._kn_submit(token + "-m1", token + " 证据资料",
                                  f"# 证据\n\n{token} 证据原文。\n")
        rev_id = receipt["revisionId"]

        # 草稿修订可删；删除最后一版修订连条目一并移除
        created = self._kn_item(token + " 草稿条目", token + " 草稿结论",
                                evidence=[self._kn_evidence(rev_id, quote=token + " 证据原文。")])
        item_id = created["item"]["id"]
        draft_id = created["revisions"][0]["id"]
        self.api.request("DELETE", f"/knowledge-ingest/item-revisions/{draft_id}")
        self.api.request("GET", "/knowledge-ingest/items/" + item_id, expected=404)

        # 待审核修订删除 409，退回为草稿后可删；条目级删除同样被待审核阻断
        created = self._kn_item(token + " 流程条目", token + " 流程结论",
                                evidence=[self._kn_evidence(rev_id, quote=token + " 证据原文。")])
        item_id = created["item"]["id"]
        irev_id = created["revisions"][0]["id"]
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev_id}/submit")
        self.api.request("DELETE", f"/knowledge-ingest/item-revisions/{irev_id}", expected=409)
        self.api.request("DELETE", "/knowledge-ingest/items/" + item_id, expected=409)
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev_id}/review",
                         {"action": "RETURN", "comment": token + " 退回后再删"})
        self.api.request("DELETE", f"/knowledge-ingest/item-revisions/{irev_id}")
        self.api.request("GET", "/knowledge-ingest/items/" + item_id, expected=404)

        # 已发布修订永不删；新草稿删除后条目回到已发布，修订号不复用
        created = self._kn_item(
            token + " 发布条目", token + " 发布结论",
            evidence=[self._kn_evidence(rev_id, quote=token + " 证据原文。")],
            applicability=[{"dimension": "VERSION", "operator": "EQ", "value": "E2E",
                            "startValue": None, "endValue": None, "unit": None,
                            "confirmed": True}])
        item_id = created["item"]["id"]
        irev_id = created["revisions"][0]["id"]
        self._kn_publish(irev_id)
        self.api.request("DELETE", f"/knowledge-ingest/item-revisions/{irev_id}", expected=409)
        self.api.request("DELETE", "/knowledge-ingest/items/" + item_id, expected=409)
        draft2 = self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev_id}/drafts")
        self.api.request("DELETE", f"/knowledge-ingest/item-revisions/{draft2['id']}")
        detail = self.api.request("GET", "/knowledge-ingest/items/" + item_id)
        self.assertEqual("PUBLISHED", detail["item"]["status"])
        self.assertEqual(irev_id, detail["item"]["currentPublishedRevisionId"])
        self.assertEqual(2, detail["item"]["latestRevisionNo"])
        self.assertEqual([irev_id], [r["id"] for r in detail["revisions"]])

        # 关系行随修订删除级联（源侧删除后目标侧不再残留）
        created = self._kn_item(token + " 关系条目", token + " 关系结论",
                                evidence=[self._kn_evidence(rev_id, quote=token + " 证据原文。")])
        rel_draft = created["revisions"][0]["id"]
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{rel_draft}/relations",
                         {"targetItemRevisionId": irev_id, "type": "SUPPLEMENT",
                          "comment": token + " 补充"})
        self.assertEqual(1, len(self.api.request(
            "GET", f"/knowledge-ingest/items/{item_id}/relations")))
        self.api.request("DELETE", f"/knowledge-ingest/item-revisions/{rel_draft}")
        self.assertEqual([], self.api.request(
            "GET", f"/knowledge-ingest/items/{item_id}/relations"))

        # 归档后审核人可删修订；删后条目无已发布/待审核修订，条目级删除放行
        archived = self.api.request(
            "POST", f"/knowledge-ingest/item-revisions/{irev_id}/review",
            {"action": "ARCHIVE", "comment": token + " 下线"})
        self.assertEqual("ARCHIVED", archived["status"])
        self.api.request("DELETE", f"/knowledge-ingest/item-revisions/{irev_id}")
        # 归档修订是唯一修订，删除后条目已一并移除
        self.api.request("GET", "/knowledge-ingest/items/" + item_id, expected=404)

        # 条目级删除：多草稿条目整体删除后 404
        created = self._kn_item(token + " 条目级删除", token + " 结论",
                                evidence=[self._kn_evidence(rev_id, quote=token + " 证据原文。")])
        item_id = created["item"]["id"]
        self.api.request("DELETE", "/knowledge-ingest/items/" + item_id)
        self.api.request("GET", "/knowledge-ingest/items/" + item_id, expected=404)

    def test_knowledge_analysis_run_delete(self):
        """CAP-119 FR-23：分析运行删除——终态运行由创建人删除并级联步骤/产物；当前选链
        指针引用的运行 409；非创建人且无 manage-analysis 授权 404；删除后从历史消失。"""
        token = "E2E-KN-RDEL-" + uuid.uuid4().hex[:8].upper()
        key = token.lower()
        step = {"stepKey": "structure", "name": "结构解析", "pluginId": "structure-basic",
                "pluginVersion": "1", "config": {}, "timeoutSeconds": 30, "maxAttempts": 1}
        tpl = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-del", "name": token + " 删除模板",
            "businessDomains": ["TECH"], "contentTypes": ["GUIDE"], "steps": [step]})
        version_id = tpl["versions"][0]["id"]
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{version_id}/publish")

        text1 = f"# 主资料\n\n{token} 主资料 ALPHA。\n"
        text2 = f"# 协同资料\n\n{token} 协同资料 BETA。\n"
        r1 = self._kn_submit(token + "-r1", token + " 主资料", text1,
                             analysis_template_version_id=version_id)
        rev1 = r1["revisionId"]
        pointer_run = self._kn_wait_analysis_run(r1["analysisRunId"])
        self.assertEqual("SUCCEEDED", pointer_run["status"])
        r2 = self._kn_submit(token + "-r2", token + " 协同资料", text2,
                             analysis_template_version_id=version_id)
        rev2 = r2["revisionId"]
        self._kn_wait_analysis_run(r2["analysisRunId"])

        # 多资料分析运行不是任何修订的当前选链：非创建人无管理授权 404，创建人可删
        multi = self.api.request("POST", "/knowledge-ingest/analysis-runs", {
            "templateVersionId": version_id, "revisionIds": [rev1, rev2]})
        multi = self._kn_wait_analysis_run(multi["id"])
        self.assertEqual("SUCCEEDED", multi["status"])
        other, _ = self._kn_custom_user(["admin.knowledge.action.contribute"])
        other.request("DELETE", f"/knowledge-ingest/analysis-runs/{multi['id']}", expected=404)
        self.api.request("DELETE", f"/knowledge-ingest/analysis-runs/{multi['id']}")
        self.api.request("GET", f"/knowledge-ingest/analysis-runs/{multi['id']}", expected=404)
        remaining = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{rev1}/analysis-runs")
        self.assertNotIn(multi["id"], {r["id"] for r in remaining})

        # 当前选链指针引用的运行：删除 409，运行与步骤保留
        self.api.request("DELETE",
                         f"/knowledge-ingest/analysis-runs/{pointer_run['id']}", expected=409)
        kept = self.api.request(
            "GET", f"/knowledge-ingest/analysis-runs/{pointer_run['id']}")
        self.assertEqual("SUCCEEDED", kept["status"])
        self.assertTrue(kept["steps"])

        # 重新选链移动指针后，原运行解除引用可删
        moved = self.api.request(
            "POST", f"/knowledge-ingest/material-revisions/{rev1}/analysis-runs",
            {"templateVersionId": version_id})
        moved = self._kn_wait_analysis_run(moved["id"])
        self.assertEqual("SUCCEEDED", moved["status"])
        self.api.request("DELETE", f"/knowledge-ingest/analysis-runs/{pointer_run['id']}")
        self.api.request("GET", f"/knowledge-ingest/analysis-runs/{pointer_run['id']}",
                         expected=404)

    def test_knowledge_template_governance(self):
        """CAP-119 FR-16：模板版本治理——任意状态版本可试跑（样本输入/产物/相对现版本
        差异）且不进入资料修订的分析历史；停用后推荐回落到更低发布版本；回退复制历史
        版本生成新发布版本；已发布/停用状态流转与删除保护。"""
        token = "E2E-KN-GOV-" + uuid.uuid4().hex[:8].upper()
        key = token.lower()
        text = (f"# 总览\n\n{token} 治理样本 ALPHA。\n\n"
                f"# 配置\n\n{token} 治理样本 BETA。\n")
        receipt = self._kn_submit(token + "-sample", token + " 治理样本", text)
        revision_id = receipt["revisionId"]

        def step(key_, config, **overrides):
            body = {"stepKey": key_, "name": key_ + " 步骤", "pluginId": "structure-basic",
                    "pluginVersion": "1", "config": config,
                    "timeoutSeconds": 30, "maxAttempts": 1}
            body.update(overrides)
            return body

        tpl = self.api.request("POST", "/knowledge-ingest/analysis-templates", {
            "templateKey": key + "-gov", "name": token + " 治理模板",
            "businessDomains": ["TECH"], "contentTypes": ["GUIDE"],
            "steps": [step("structure", {"maxSections": "2"})]})
        template_id = tpl["template"]["id"]
        v1_id = tpl["versions"][0]["id"]
        self.assertEqual("DRAFT", tpl["versions"][0]["status"])

        def trial(version_id, revision_ids):
            return self.api.request(
                "POST", f"/knowledge-ingest/analysis-template-versions/{version_id}/trial",
                {"revisionIds": revision_ids})

        # 草稿试跑：同步执行并返回样本输入与产物；尚无发布基线时差异为空
        trial_v1 = trial(v1_id, [revision_id])
        self.assertEqual(v1_id, trial_v1["templateVersionId"])
        self.assertEqual(1, trial_v1["templateVersion"])
        self.assertEqual("DRAFT", trial_v1["versionStatus"])
        self.assertEqual("SUCCEEDED", trial_v1["status"])
        self.assertEqual([revision_id], trial_v1["inputRevisionIds"])
        self.assertEqual("SUCCEEDED", trial_v1["result"]["status"])
        self.assertEqual([revision_id], trial_v1["result"]["inputRevisionIds"])
        self.assertTrue(trial_v1["result"]["steps"])
        self.assertIsNone(trial_v1["diff"]["baseVersion"])
        self.assertEqual([], trial_v1["diff"]["steps"])

        # 试跑不进入资料修订分析历史，但任务本身可按 runId 查看
        history = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/analysis-runs")
        self.assertEqual([], history)
        trial_run = self.api.request(
            "GET", "/knowledge-ingest/analysis-runs/" + trial_v1["runId"])
        self.assertEqual("TRIAL", trial_run["selectionSource"])

        # 无样本资料直接 400
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v1_id}/trial",
            {"revisionIds": []}, expected=400)

        v1 = self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v1_id}/publish")
        self.assertEqual("PUBLISHED", v1["status"])
        self.assertTrue(v1["publishedAt"])

        # v2 草稿：结构步骤配置变更 + 新增可选步骤，试跑差异指向当前发布版本 v1
        v2 = self.api.request(
            "POST", f"/knowledge-ingest/analysis-templates/{template_id}/versions", {
                "businessDomains": ["TECH"], "contentTypes": ["GUIDE"],
                "steps": [step("structure", {"maxSections": "3"}, timeoutSeconds=60),
                          step("optional", {}, required=False)],
                "note": token + " v2 调整"})
        v2_id = v2["id"]
        self.assertEqual(2, v2["version"])
        self.assertEqual("DRAFT", v2["status"])
        trial_v2 = trial(v2_id, [revision_id])
        self.assertEqual("SUCCEEDED", trial_v2["status"])
        self.assertEqual("DRAFT", trial_v2["versionStatus"])
        diff = trial_v2["diff"]
        self.assertEqual(v1_id, diff["baseVersionId"])
        self.assertEqual(1, diff["baseVersion"])
        self.assertEqual("PUBLISHED", diff["baseStatus"])
        self.assertFalse(diff["businessDomainsChanged"])
        self.assertFalse(diff["contentTypesChanged"])
        changes = {s["stepKey"]: s for s in diff["steps"]}
        self.assertEqual("CHANGED", changes["structure"]["change"])
        self.assertIn("config", changes["structure"]["changedFields"])
        self.assertIn("timeoutSeconds", changes["structure"]["changedFields"])
        self.assertEqual("ADDED", changes["optional"]["change"])

        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v2_id}/publish")

        def recommended_version_id():
            recs = self.api.request(
                "GET", "/knowledge-ingest/analysis-recommendations"
                       "?businessDomains=TECH&contentTypes=GUIDE")
            matched = [r for r in recs if r["templateId"] == template_id]
            self.assertEqual(1, len(matched))
            return matched[0]["templateVersionId"]

        self.assertEqual(v2_id, recommended_version_id())

        # 停用 v2（幂等）：推荐自动回落到更低发布版本 v1；已停用版本不可再发布
        disabled = self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v2_id}/disable")
        self.assertEqual("DISABLED", disabled["status"])
        self.assertTrue(disabled["disabledAt"])
        again = self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v2_id}/disable")
        self.assertEqual("DISABLED", again["status"])
        self.assertEqual(disabled["disabledAt"], again["disabledAt"])
        self.assertEqual(v1_id, recommended_version_id())
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v2_id}/publish",
            expected=409)

        # 回退 v2：复制内容生成新的发布版本 v3，历史版本状态与内容不变
        v3 = self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v2_id}/rollback", {})
        self.assertEqual(2, len(v3["steps"]))
        self.assertEqual(3, v3["version"])
        self.assertEqual("PUBLISHED", v3["status"])
        self.assertIn("回退自 v2", v3["note"])
        self.assertEqual(v3["id"], recommended_version_id())
        detail = self.api.request(
            "GET", "/knowledge-ingest/analysis-templates/" + template_id)
        by_version = {v["version"]: v for v in detail["versions"]}
        self.assertEqual("DISABLED", by_version[2]["status"])
        self.assertEqual("PUBLISHED", by_version[3]["status"])
        self.assertEqual(["structure", "optional"],
                         [s["stepKey"] for s in by_version[3]["steps"]])

        # 已停用版本也能试跑；与当前发布版本 v3 内容一致 → 全部无变化
        trial_disabled = trial(v2_id, [revision_id])
        self.assertEqual("DISABLED", trial_disabled["versionStatus"])
        self.assertEqual(3, trial_disabled["diff"]["baseVersion"])
        self.assertEqual({"UNCHANGED"},
                         {s["change"] for s in trial_disabled["diff"]["steps"]})

        # 删除保护与状态校验
        self.api.request(
            "DELETE", f"/knowledge-ingest/analysis-template-versions/{v3['id']}",
            expected=409)  # 已发布版本是模板启用版本
        v4 = self.api.request(
            "POST", f"/knowledge-ingest/analysis-templates/{template_id}/versions", {
                "businessDomains": ["TECH"], "contentTypes": ["GUIDE"],
                "steps": [step("structure", {"maxSections": "4"})]})
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v4['id']}/disable",
            expected=409)  # 草稿不可停用
        self.api.request(
            "POST", f"/knowledge-ingest/analysis-template-versions/{v4['id']}/rollback",
            {}, expected=409)  # 草稿不可作回退目标
        self.api.request(
            "DELETE", f"/knowledge-ingest/analysis-template-versions/{v4['id']}")
        self.api.request(
            "DELETE", f"/knowledge-ingest/analysis-template-versions/{v2_id}")
        self.api.request(
            "DELETE", f"/knowledge-ingest/analysis-template-versions/{v1_id}",
            expected=409)  # v1 仍为发布版本
        detail = self.api.request(
            "GET", "/knowledge-ingest/analysis-templates/" + template_id)
        self.assertEqual({1, 3}, {v["version"] for v in detail["versions"]})
        self.assertEqual(3, detail["template"]["publishedVersion"])

    def test_knowledge_evidence_access(self):
        token = "E2E-KN-ACCESS-" + uuid.uuid4().hex[:8].upper()
        text = (f"# 配置章节 {token}\n\n执行 {token} 命令完成配置，然后重启服务。\n"
                f"第二段内容用于章节分页与摘要验证。\n")
        file_bytes = text.encode("utf-8")
        receipt = self._kn_upload(token + "-file", token + " 配置手册", token + ".md",
                                  file_bytes,
                                  fields={"businessDomains": "TECH",
                                          "contentTypes": "STANDARD"})
        self.assertEqual("REGISTERED", receipt["status"])
        self.assertEqual("PARSED", receipt["parseStatus"])
        material_id = receipt["materialId"]
        revision_id = receipt["revisionId"]

        evidence = [self._kn_evidence(revision_id, quote=f"执行 {token} 命令完成配置。")]
        created = self._kn_item(token + " 已发布结论", f"{token} 结论：按文档配置。",
                                evidence=evidence, types=("STANDARD",),
                                primary_type="STANDARD")
        item_id = created["item"]["id"]
        irev = created["revisions"][0]["id"]
        published = self._kn_publish(irev)
        self.assertEqual("PUBLISHED", published["status"])

        draft = self._kn_item(token + " 内部草稿", f"{token} 草稿结论仅作者可见。",
                              types=("STANDARD",), primary_type="STANDARD")
        draft_item_id = draft["item"]["id"]
        self.assertTrue(draft["item"]["needsVerification"])
        self.assertEqual("DRAFT", draft["item"]["status"])

        viewer, username = self._kn_user("VIEWER")
        # 未授权：条目、资料、正文、原件、检索全部不可见
        viewer.request("GET", "/knowledge-ingest/items/" + item_id, expected=404)
        viewer.request("GET", "/knowledge-ingest/item-revisions/" + irev, expected=404)
        viewer.request("GET", "/knowledge-ingest/items/" + draft_item_id, expected=404)
        viewer.request("GET", "/knowledge-ingest/materials/" + material_id, expected=404)
        viewer.request("GET", "/knowledge-ingest/material-revisions/" + revision_id,
                       expected=404)
        viewer.request("GET",
                       f"/knowledge-ingest/material-revisions/{revision_id}/outline", expected=404)
        viewer.request("GET",
                       f"/knowledge-ingest/material-revisions/{revision_id}/original", expected=404)
        self.assertNotIn(material_id,
                         {m["id"] for m in viewer.request("GET", "/knowledge-ingest/materials")})
        self.assertNotIn(item_id,
                         {i["id"] for i in viewer.request("GET", "/knowledge-ingest/items")})
        self.assertEqual(0, self._kn_search(token, client=viewer)["total"])

        # 结论授权：只看到结论，证据与原文位置仍然隐藏
        grant = self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev}/grants",
                                 {"subjectType": "USER", "subjectId": username})
        self.assertEqual("ACTIVE", grant["status"])
        visible = viewer.request("GET", "/knowledge-ingest/items/" + item_id)
        self.assertEqual("PUBLISHED", visible["item"]["status"])
        self.assertEqual(irev, visible["revisions"][0]["id"])
        self.assertFalse(visible["revisions"][0]["evidenceVisible"])
        self.assertEqual([], visible["revisions"][0]["evidence"])
        viewer.request("GET", "/knowledge-ingest/materials/" + material_id, expected=404)
        granted_hits = self._kn_search(token, client=viewer)
        self.assertEqual(1, granted_hits["total"])
        self.assertEqual(["ITEM"], [h["kind"] for h in granted_hits["hits"]])

        # 资料 READ 授权：证据与正文转为可见，可读原件
        material_grant = self.api.request(
            "POST", f"/knowledge-ingest/materials/{material_id}/grants",
            {"subjectType": "USER", "subjectId": username, "permission": "READ"})
        self.assertEqual("READ", material_grant["permission"])
        material_view = viewer.request("GET", "/knowledge-ingest/materials/" + material_id)
        self.assertEqual(material_id, material_view["material"]["id"])
        self.assertEqual(revision_id, material_view["revisions"][0]["id"])
        self.assertIn(material_id,
                      {m["id"] for m in viewer.request("GET", "/knowledge-ingest/materials")})

        item_view = viewer.request("GET", "/knowledge-ingest/items/" + item_id)
        self.assertTrue(item_view["revisions"][0]["evidenceVisible"])
        self.assertEqual(1, len(item_view["revisions"][0]["evidence"]))
        self.assertEqual(revision_id,
                         item_view["revisions"][0]["evidence"][0]["materialRevisionId"])

        outline = viewer.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/outline")
        self.assertEqual(1, len(outline["sections"]))
        self.assertEqual("L1", outline["sections"][0]["ref"])
        section = viewer.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/sections/L1")
        self.assertEqual(text, section["body"])
        self.assertEqual(len(text), section["totalChars"])
        page = viewer.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/sections/L1?limit=8")
        self.assertEqual(text[:8], page["body"])
        self.assertTrue(page["truncated"])
        self.assertEqual(8, page["nextOffset"])
        rest = viewer.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/sections/L1?offset=8")
        self.assertEqual(text[8:], rest["body"])
        self.assertFalse(rest["truncated"])
        viewer.request(
            "GET",
            f"/knowledge-ingest/material-revisions/{revision_id}/sections/L1"
            f"?offset={len(text) + 1}", expected=400)
        viewer.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/sections/L1?limit=0",
            expected=400)
        viewer.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/sections/NOPE",
            expected=404)
        self.assertEqual(file_bytes, viewer.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/original",
            response_bytes=True))

        both_hits = self._kn_search(token, client=viewer)
        self.assertEqual(2, both_hits["total"])
        self.assertEqual({"MATERIAL", "ITEM"}, {h["kind"] for h in both_hits["hits"]})
        self.assertEqual(revision_id,
                         [h for h in both_hits["hits"] if h["kind"] == "MATERIAL"][0]["revisionId"])

        # READ 授权不等于管理权：授权列表 404、写授权被过滤器 403
        viewer.request("GET", f"/knowledge-ingest/materials/{material_id}/grants", expected=404)
        viewer.request("POST", f"/knowledge-ingest/materials/{material_id}/grants",
                       {"subjectType": "USER", "subjectId": username, "permission": "READ"},
                       expected=403)

        # 撤掉资料授权：证据重新隐藏，仅剩结论命中
        self.api.request(
            "DELETE", f"/knowledge-ingest/materials/{material_id}/grants/{material_grant['id']}")
        hidden = viewer.request("GET", "/knowledge-ingest/items/" + item_id)
        self.assertFalse(hidden["revisions"][0]["evidenceVisible"])
        self.assertEqual([], hidden["revisions"][0]["evidence"])
        viewer.request("GET", "/knowledge-ingest/materials/" + material_id, expected=404)
        only_item = self._kn_search(token, client=viewer)
        self.assertEqual(1, only_item["total"])
        self.assertEqual(["ITEM"], [h["kind"] for h in only_item["hits"]])

        # 撤掉结论授权：条目不再可读
        revoked = self.api.request(
            "DELETE", f"/knowledge-ingest/item-revisions/{irev}/grants/{grant['id']}")
        self.assertEqual("REVOKED", revoked["status"])
        viewer.request("GET", "/knowledge-ingest/items/" + item_id, expected=404)
        viewer.request("GET", "/knowledge-ingest/item-revisions/" + irev, expected=404)
        self.assertEqual(0, self._kn_search(token, client=viewer)["total"])

        # ROLE 主体按基础角色匹配（知识 ACL 使用 users.role，而非自定义角色码）
        role_item_grant = self.api.request(
            "POST", f"/knowledge-ingest/item-revisions/{irev}/grants",
            {"subjectType": "ROLE", "subjectId": "VIEWER"})
        role_material_grant = self.api.request(
            "POST", f"/knowledge-ingest/materials/{material_id}/grants",
            {"subjectType": "ROLE", "subjectId": "VIEWER", "permission": "READ"})
        self.assertEqual("VIEWER", role_item_grant["subjectId"])
        self.assertEqual("VIEWER", role_material_grant["subjectId"])
        role_view = viewer.request("GET", "/knowledge-ingest/items/" + item_id)
        self.assertTrue(role_view["revisions"][0]["evidenceVisible"])
        self.assertEqual(2, self._kn_search(token, client=viewer)["total"])

    def test_knowledge_access_guard(self):
        token = "E2E-KN-GUARD-" + uuid.uuid4().hex[:8].upper()
        content = f"# 守卫资料\n\n{token} 私有内容，仅供授权账号。\n"
        receipt = self._kn_submit(token + "-private", token + " 私有资料", content)
        self.assertEqual("REGISTERED", receipt["status"])
        material_id = receipt["materialId"]
        revision_id = receipt["revisionId"]
        submission_id = receipt["submissionId"]

        viewer, username = self._kn_user("VIEWER")
        # 普通 VIEWER：读不到私有资料，写接口被过滤器拦，接收异常仅管理员
        viewer.request("GET", "/knowledge-ingest/materials/" + material_id, expected=404)
        viewer.request("GET", "/knowledge-ingest/material-revisions/" + revision_id,
                       expected=404)
        viewer.request("GET",
                       f"/knowledge-ingest/material-revisions/{revision_id}/artifacts",
                       expected=404)
        viewer.request("GET",
                       f"/knowledge-ingest/material-revisions/{revision_id}/outline", expected=404)
        viewer.request("GET", f"/knowledge-ingest/materials/{material_id}/grants", expected=404)
        viewer.request("GET", "/knowledge-ingest/submissions/" + submission_id, expected=404)
        self.assertNotIn(submission_id, {s["id"] for s in
                                         viewer.request("GET", "/knowledge-ingest/submissions")})
        viewer.request("GET", "/knowledge-ingest/anomalies", expected=403)
        viewer.request("POST", "/knowledge-ingest/anomalies/1/resolve", expected=403)
        viewer.request("POST", "/knowledge-ingest/submissions",
                       {"protocolVersion": "1", "submissionKey": token + "-denied",
                        "title": "x", "format": "MD", "content": "x"}, expected=403)
        viewer.upload("/knowledge-ingest/submissions/upload", "denied.md", b"x",
                      fields={"protocolVersion": "1", "submissionKey": token + "-denied-up",
                              "title": "x"}, expected=403)
        viewer.request("POST", "/knowledge-ingest/items",
                       {"title": "x", "conclusion": "x"}, expected=403)
        viewer.request("POST", f"/knowledge-ingest/materials/{material_id}/grants",
                       {"subjectType": "USER", "subjectId": username, "permission": "READ"},
                       expected=403)
        viewer.request("DELETE",
                       f"/knowledge-ingest/materials/{material_id}/grants/1", expected=403)
        self.assertEqual(0, self._kn_search(token, client=viewer)["total"])

        # 显式 USER READ 授权后可见；授权入口仍只有管理权可访问
        read_grant = self.api.request(
            "POST", f"/knowledge-ingest/materials/{material_id}/grants",
            {"subjectType": "USER", "subjectId": username, "permission": "READ"})
        self.assertEqual(material_id, read_grant["materialId"])
        self.assertEqual(username, read_grant["subjectId"])
        self.assertEqual("READ", read_grant["permission"])
        self.assertEqual("admin", read_grant["grantedBy"])
        self.assertEqual(material_id,
                         viewer.request("GET", "/knowledge-ingest/materials/" + material_id)
                         ["material"]["id"])
        viewer.request("GET", f"/knowledge-ingest/materials/{material_id}/grants", expected=404)
        viewer.request("POST", f"/knowledge-ingest/materials/{material_id}/grants",
                       {"subjectType": "USER", "subjectId": username, "permission": "READ"},
                       expected=403)
        self.api.request(
            "DELETE", f"/knowledge-ingest/materials/{material_id}/grants/{read_grant['id']}")
        viewer.request("GET", "/knowledge-ingest/materials/" + material_id, expected=404)

        # ROLE 授权按基础角色匹配
        role_grant = self.api.request(
            "POST", f"/knowledge-ingest/materials/{material_id}/grants",
            {"subjectType": "ROLE", "subjectId": "VIEWER", "permission": "READ"})
        self.assertEqual("ROLE", role_grant["subjectType"])
        self.assertEqual(material_id,
                         viewer.request("GET", "/knowledge-ingest/materials/" + material_id)
                         ["material"]["id"])
        self.api.request(
            "DELETE", f"/knowledge-ingest/materials/{material_id}/grants/{role_grant['id']}")

        # 项目范围资料：无项目可见性检查器时 fail-closed；显式 USER 授权可越过项目检查
        project_id = self._cap104_project()
        project_token = token + "-PROJ"
        project_receipt = self._kn_submit(
            token + "-project", token + " 项目资料",
            f"# 项目资料\n\n{project_token} 项目范围内容。\n",
            access_mode="PROJECT", project_id=project_id)
        self.assertEqual("REGISTERED", project_receipt["status"])
        project_material = project_receipt["materialId"]
        project_detail = self.api.request(
            "GET", "/knowledge-ingest/materials/" + project_material)
        self.assertEqual("PROJECT", project_detail["material"]["accessMode"])
        self.assertEqual(project_id, project_detail["material"]["projectId"])
        viewer.request("GET", "/knowledge-ingest/materials/" + project_material, expected=404)
        self.assertEqual(0, self._kn_search(project_token, client=viewer)["total"])
        project_grant = self.api.request(
            "POST", f"/knowledge-ingest/materials/{project_material}/grants",
            {"subjectType": "USER", "subjectId": username, "permission": "READ"})
        self.assertEqual(project_material,
                         viewer.request("GET", "/knowledge-ingest/materials/" + project_material)
                         ["material"]["id"])
        self.api.request(
            "DELETE", f"/knowledge-ingest/materials/{project_material}/grants/"
                      f"{project_grant['id']}")

        # 自定义角色：contribute + manage-grant 即可提交并管理自有资料，但无审核/异常权限
        owner, owner_name = self._kn_custom_user(
            ["admin.knowledge.action.contribute", "admin.knowledge.action.manage-grant"])
        owner_receipt = self._kn_submit(
            token + "-owner", token + " 维护人资料", f"# 维护人\n\n{token} 自有资料。\n",
            client=owner)
        self.assertEqual("REGISTERED", owner_receipt["status"])
        owner_material = owner_receipt["materialId"]
        owner_revision = owner_receipt["revisionId"]
        owner_detail = owner.request("GET", "/knowledge-ingest/materials/" + owner_material)
        self.assertEqual(owner_name, owner_detail["material"]["maintainer"])
        parse_run = owner.request(
            "POST", f"/knowledge-ingest/material-revisions/{owner_revision}/parse-runs")
        self.assertEqual(2, parse_run["artifact"]["attemptCount"])

        self.assertEqual([], owner.request(
            "GET", f"/knowledge-ingest/materials/{owner_material}/grants"))
        share = owner.request("POST", f"/knowledge-ingest/materials/{owner_material}/grants",
                              {"subjectType": "USER", "subjectId": username,
                               "permission": "READ"})
        self.assertEqual("READ", share["permission"])
        self.assertEqual(owner_name, share["grantedBy"])
        self.assertEqual(owner_material,
                         viewer.request("GET", "/knowledge-ingest/materials/" + owner_material)
                         ["material"]["id"])
        owner.request("DELETE",
                      f"/knowledge-ingest/materials/{owner_material}/grants/{share['id']}")
        viewer.request("GET", "/knowledge-ingest/materials/" + owner_material, expected=404)

        owner.request("GET", "/knowledge-ingest/anomalies", expected=403)
        owner.request("POST", "/knowledge-ingest/anomalies/1/resolve", expected=403)
        owner.request("GET", "/knowledge-ingest/materials/" + material_id, expected=404)
        owner.request("POST", "/knowledge-ingest/items",
                      {"title": "x", "conclusion": "x"}, expected=403)
        second = self._kn_submit(
            token + "-owner-2", token + " 维护人资料二", f"# 维护人二\n\n{token} 第二份。\n",
            client=owner)
        self.assertEqual("REGISTERED", second["status"])
        owner_submissions = owner.request("GET", "/knowledge-ingest/submissions")
        owner_ids = {s["id"] for s in owner_submissions}
        self.assertIn(owner_receipt["submissionId"], owner_ids)
        self.assertIn(second["submissionId"], owner_ids)
        self.assertNotIn(submission_id, owner_ids)
        self.assertTrue(all(s["submittedBy"] == owner_name for s in owner_submissions))

    # ---------------- CAP-119 M1 来源实例与同步运行 ----------------

    def _kn_wait_run(self, source_id, run_id, timeout=90):
        deadline = time.monotonic() + timeout
        while True:
            run = self.api.request(
                "GET", f"/knowledge-ingest/sources/{source_id}/runs/{run_id}")
            if run["status"] != "RUNNING":
                return run
            self.assertLess(time.monotonic(), deadline,
                            f"同步运行 {run_id} 未在 {timeout}s 内结束")
            time.sleep(1)

    def _kn_update_source(self, source_id, source_key, name, config, status=None):
        # PUT 是全量更新：mapping/maintainer 缺省会清空，重放时请求指纹就对不上了
        body = {"pluginId": "e2e-collect", "pluginVersion": "1", "sourceKey": source_key,
                "name": name, "maintainer": "admin", "cursorPolicy": "KEEP",
                "mapping": {"businessDomains": ["TECH"], "contentTypes": ["GUIDE"]},
                "config": config}
        if status is not None:
            body["status"] = status
        return self.api.request("PUT", f"/knowledge-ingest/sources/{source_id}", body)

    def test_knowledge_source_runs(self):
        token = "E2E-KN-SRC-" + uuid.uuid4().hex[:8].upper()
        source_key = "E2E-" + uuid.uuid4().hex[:10]
        name = token + " 来源"
        items = [
            {"recordId": f"{token}-r1", "revision": "1",
             "title": f"{token} 文档一", "content": f"# 文档一\n\n{token} 内容一。\n"},
            {"recordId": f"{token}-r2", "revision": "1",
             "title": f"{token} 文档二", "content": f"# 文档二\n\n{token} 内容二。\n"},
            {"recordId": f"{token}-r3", "revision": "1",
             "title": f"{token} 文档三", "content": f"# 文档三\n\n{token} 内容三。\n"},
        ]
        r4 = {"recordId": f"{token}-r4", "revision": "1",
              "title": f"{token} 文档四", "content": f"# 文档四\n\n{token} 内容四。\n"}

        plugins = self.api.request("GET", "/knowledge-ingest/plugins")
        e2e_plugin = next(p for p in plugins if p["pluginId"] == "e2e-collect")
        self.assertTrue(e2e_plugin["supportsCollect"])
        self.assertIn("token", {f["key"] for f in e2e_plugin["configSchema"]})

        secret = "tok-" + uuid.uuid4().hex[:12]
        created = self.api.request("POST", "/knowledge-ingest/sources", {
            "pluginId": "e2e-collect", "pluginVersion": "1", "sourceKey": source_key,
            "name": name, "maintainer": "admin",
            "mapping": {"businessDomains": ["TECH"], "contentTypes": ["GUIDE"]},
            "config": {"itemsJson": json.dumps(items, ensure_ascii=False),
                       "token": secret, "expectToken": secret}})
        source_id = created["id"]
        # 凭据加密落库、视图脱敏（token 掩码；expectToken 是普通字段，明文出现属预期）
        self.assertTrue(created["hasSecrets"])
        config_view = json.loads(created["configJson"])
        self.assertEqual("******", config_view.get("token"))
        # 同插件同 sourceKey → 409
        self.api.request("POST", "/knowledge-ingest/sources", {
            "pluginId": "e2e-collect", "pluginVersion": "1", "sourceKey": source_key,
            "name": "dup", "config": {"itemsJson": "[]"}}, expected=409)

        # 连接测试（expectToken 断言解密凭据到达插件）+ 预览
        test = self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/test")
        self.assertTrue(test["ok"], test.get("message"))
        preview = self.api.request(
            "POST", f"/knowledge-ingest/sources/{source_id}/preview?limit=2")
        self.assertEqual(2, len(preview["items"]))
        self.assertEqual(f"{token}-r1", preview["items"][0]["sourceRecordId"])

        # 首次同步：3 条全接收，游标推进到 2；来源级分类映射按 SUGGESTED 套用
        run1 = self._kn_wait_run(
            source_id,
            self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs")["id"])
        self.assertEqual("SUCCESS", run1["status"])
        self.assertEqual(3, run1["totalCount"])
        self.assertEqual(3, run1["receivedCount"])
        self.assertEqual(0, run1["failedCount"])
        self.assertEqual("2", run1["cursorAfter"])
        revision_id = run1["items"][0]["revisionId"]
        revision = self.api.request(
            "GET", "/knowledge-ingest/material-revisions/" + revision_id)
        domains = {d["code"]: d["valueSource"] for d in revision["businessDomains"]}
        self.assertEqual("SUGGESTED", domains.get("TECH"))

        # 再次同步：游标在 2，插件只回增量 → 空跑 SUCCESS，不产生重复修订
        run2 = self._kn_wait_run(
            source_id,
            self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs")["id"])
        self.assertEqual("SUCCESS", run2["status"])
        self.assertEqual(0, run2["totalCount"])
        self.assertEqual(0, run2["receivedCount"])
        self.assertEqual(0, run2["replayCount"])
        self.assertEqual("2", run2["cursorAfter"])

        # 追加 r4 且标题置空 → 条目接收 400：PARTIAL，游标停在连续确认位置 2
        # 更新须回传 token（SECRET 键缺省=清除，传掩码=保留；这里直接重传原值）
        config_r4_bad = {"itemsJson": json.dumps(items + [r4], ensure_ascii=False),
                         "token": secret, "expectToken": secret,
                         "failRecordId": r4["recordId"]}
        self._kn_update_source(source_id, source_key, name, config_r4_bad)
        run3 = self._kn_wait_run(
            source_id,
            self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs")["id"])
        self.assertEqual("PARTIAL", run3["status"])
        self.assertEqual(1, run3["failedCount"])
        self.assertEqual("2", run3["cursorAfter"])
        self.assertEqual("FAILED", run3["items"][0]["status"])

        # 修复配置后重试：从游标 2 继续，r4 接收成功，游标推进 3
        config_r4_ok = {"itemsJson": json.dumps(items + [r4], ensure_ascii=False),
                        "token": secret, "expectToken": secret}
        self._kn_update_source(source_id, source_key, name, config_r4_ok)
        run4 = self._kn_wait_run(
            source_id,
            self.api.request(
                "POST",
                f"/knowledge-ingest/sources/{source_id}/runs/{run3['id']}/retry")["id"])
        self.assertEqual("SUCCESS", run4["status"])
        self.assertEqual("RETRY", run4["triggerMode"])
        self.assertEqual("2", run4["cursorBefore"])
        self.assertEqual("3", run4["cursorAfter"])
        self.assertEqual(1, run4["receivedCount"])
        instance = self.api.request("GET", f"/knowledge-ingest/sources/{source_id}")
        self.assertEqual("3", instance["syncCursor"])

        # 整体拉取失败 → FAILED，游标不动
        self._kn_update_source(source_id, source_key, name,
                               {**config_r4_ok, "failCollect": "true"})
        run5 = self._kn_wait_run(
            source_id,
            self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs")["id"])
        self.assertEqual("FAILED", run5["status"])
        self.assertEqual("3", run5["cursorAfter"])
        self._kn_update_source(source_id, source_key, name, config_r4_ok)

        # 游标显式调整：reason 必填；回拨到 0 后同步重放 r2~r4
        self.api.request("PUT", f"/knowledge-ingest/sources/{source_id}/cursor",
                         {"cursor": "0"}, expected=400)
        rewound = self.api.request("PUT", f"/knowledge-ingest/sources/{source_id}/cursor",
                                   {"cursor": "0", "reason": "E2E 回拨验证"})
        self.assertEqual("0", rewound["syncCursor"])
        run6 = self._kn_wait_run(
            source_id,
            self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs")["id"])
        self.assertEqual("SUCCESS", run6["status"])
        self.assertEqual(3, run6["replayCount"])
        self.assertEqual("3", run6["cursorAfter"])

        # 删除保护：已有资料 → 409；manual 内置来源删除/停用 → 409
        self.api.request("DELETE", f"/knowledge-ingest/sources/{source_id}", expected=409)
        self.api.request("DELETE", "/knowledge-ingest/sources/manual", expected=409)
        self.api.request("PUT", "/knowledge-ingest/sources/manual",
                         {"pluginId": "manual", "pluginVersion": "1",
                          "sourceKey": "MANUAL", "name": "手工提交",
                          "status": "DISABLED", "cursorPolicy": "KEEP"},
                         expected=409)

        # 停用后触发同步 → 409
        self._kn_update_source(source_id, source_key, name, None, status="DISABLED")
        self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs", expected=409)

    def _start_web_mock(self):
        """起 fixtures/web-mock.py（随机空端口），就绪轮候返回其 Api 客户端；随用例清理杀进程树。"""
        from support import Api
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        log = (self.workspace / "web-mock.log").open("w", encoding="utf-8")
        proc = subprocess.Popen([sys.executable, str(ROOT / "tests" / "fixtures" / "web-mock.py"),
                                 str(port)], stdout=log, stderr=subprocess.STDOUT,
                                start_new_session=os.name != "nt")

        def stop():
            try:
                if os.name == "nt":
                    subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"], capture_output=True)
                else:
                    try:
                        os.killpg(proc.pid, signal.SIGTERM)
                    except ProcessLookupError:
                        pass
                proc.wait(timeout=10)
            except subprocess.TimeoutExpired:
                proc.kill()
            finally:
                log.close()

        self.addCleanup(stop)
        client = Api(f"http://127.0.0.1:{port}")
        deadline = time.monotonic() + 30
        while True:
            self.assertIsNone(proc.poll(), "web-mock exited before ready; see web-mock.log")
            try:
                client.request("GET", "/__ready", response_text=True)
                return client
            except (OSError, AssertionError):
                self.assertLess(time.monotonic(), deadline, "web-mock not ready in 30s")
                time.sleep(0.2)

    def test_knowledge_link_collect(self):
        # CAP-119 FR-20：link/1 链接采集——HTML 转 Markdown 登记、ETag 源修订号、
        # 重定向手工复验（/jump 在清单内可达；/jump-foreign 跳清单外主机 → 逐项预失败，
        # PARTIAL 且游标停在连续确认位置）、凭据走 FR-07 SECRET 受控配置。
        mock = self._start_web_mock()
        base = mock.base
        seed_jump = base + "/jump"
        seed_runbook = base + "/runbook"
        seed_foreign = base + "/jump-foreign"

        plugins = self.api.request("GET", "/knowledge-ingest/plugins")
        link = next(p for p in plugins if p["pluginId"] == "link")
        self.assertTrue(link["supportsCollect"])
        self.assertIn("seedUrls", {f["key"] for f in link["configSchema"]})

        secret = "lnk-" + uuid.uuid4().hex[:12]
        source_key = "E2E-LINK-" + uuid.uuid4().hex[:8]
        created = self.api.request("POST", "/knowledge-ingest/sources", {
            "pluginId": "link", "pluginVersion": "1", "sourceKey": source_key,
            "name": "E2E 链接来源", "maintainer": "admin",
            "mapping": {"businessDomains": ["TECH"], "contentTypes": ["GUIDE"]},
            "config": {"seedUrls": seed_jump + "\n" + seed_runbook,
                       "allowedHosts": "127.0.0.1", "token": secret}})
        source_id = created["id"]
        config_view = json.loads(created["configJson"])
        self.assertEqual("******", config_view.get("token"))

        test = self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/test")
        self.assertTrue(test["ok"], test.get("message"))
        preview = self.api.request("POST",
                                   f"/knowledge-ingest/sources/{source_id}/preview?limit=1")
        self.assertEqual(1, len(preview["items"]))
        self.assertEqual(seed_jump, preview["items"][0]["sourceRecordId"])

        # 首次同步：两条全接收（/jump 经清单内重定向落地 /guide），游标=最后一条种子链接
        run1 = self._kn_wait_run(
            source_id,
            self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs")["id"])
        self.assertEqual("SUCCESS", run1["status"])
        self.assertEqual(2, run1["receivedCount"])
        self.assertEqual(seed_runbook, run1["cursorAfter"])
        revision = self.api.request(
            "GET", "/knowledge-ingest/material-revisions/"
                   + run1["items"][0]["revisionId"])
        self.assertEqual("e2e-v1", revision["sourceRevision"])
        self.assertEqual("E2E 链接指南", revision["title"])
        outline = self.api.request(
            "GET", "/knowledge-ingest/material-revisions/"
                   + run1["items"][0]["revisionId"] + "/outline")
        self.assertEqual("SUCCEEDED", outline["status"])
        content = self.api.request(
            "GET", "/knowledge-ingest/material-revisions/"
                   + run1["items"][0]["revisionId"] + "/sections/"
                   + outline["sections"][0]["ref"] + "?limit=100000")["body"]
        self.assertIn("# E2E 总览", content)
        self.assertIn("- 要点一", content)
        self.assertIn("[手册](/runbook)", content)

        # 重新抓取已确认链接，原地更新的无 ETag 页面应产生新修订。
        original_runbook = mock.request("GET", "/runbook", response_text=True)
        original_item = next(i for i in run1["items"] if i["sourceRecordId"] == seed_runbook)
        mock.request("PUT", "/__runbook", {"text": "手册正文更新"}, response_text=True)
        run2 = self._kn_wait_run(
            source_id,
            self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs")["id"])
        self.assertEqual("SUCCESS", run2["status"])
        self.assertEqual(1, run2["receivedCount"])
        self.assertEqual(1, run2["replayCount"])
        updated_item = next(i for i in run2["items"] if i["sourceRecordId"] == seed_runbook)
        self.assertNotEqual(original_item["revisionId"], updated_item["revisionId"])

        mock.request("PUT", "/__runbook", {"text": original_runbook}, response_text=True)
        restored = self._kn_wait_run(
            source_id,
            self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs")["id"])
        restored_item = next(i for i in restored["items"] if i["sourceRecordId"] == seed_runbook)
        self.assertEqual("RECEIVED", restored_item["status"])
        self.assertNotIn(restored_item["revisionId"], {
            original_item["revisionId"], updated_item["revisionId"]})

        # 追加第三条跳清单外主机的链接 → 逐项预失败：PARTIAL、原因可定位、游标不动
        self.api.request("PUT", f"/knowledge-ingest/sources/{source_id}", {
            "pluginId": "link", "pluginVersion": "1", "sourceKey": source_key,
            "name": "E2E 链接来源", "maintainer": "admin", "cursorPolicy": "KEEP",
            "mapping": {"businessDomains": ["TECH"], "contentTypes": ["GUIDE"]},
            "config": {"seedUrls": seed_jump + "\n" + seed_runbook + "\n" + seed_foreign,
                       "allowedHosts": "127.0.0.1", "token": secret}})
        run3 = self._kn_wait_run(
            source_id,
            self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs")["id"])
        self.assertEqual("PARTIAL", run3["status"])
        self.assertEqual(1, run3["failedCount"])
        self.assertEqual(0, run3["receivedCount"])
        self.assertEqual(seed_runbook, run3["cursorAfter"])
        failed_item = next(i for i in run3["items"] if i["sourceRecordId"] == seed_foreign)
        self.assertEqual("FAILED", failed_item["status"])
        self.assertIn("不在允许清单", failed_item["error"])

        # 移除越清单链接后重试 → 从连续确认位置继续，空跑 SUCCESS
        self.api.request("PUT", f"/knowledge-ingest/sources/{source_id}", {
            "pluginId": "link", "pluginVersion": "1", "sourceKey": source_key,
            "name": "E2E 链接来源", "maintainer": "admin", "cursorPolicy": "KEEP",
            "mapping": {"businessDomains": ["TECH"], "contentTypes": ["GUIDE"]},
            "config": {"seedUrls": seed_jump + "\n" + seed_runbook,
                       "allowedHosts": "127.0.0.1", "token": secret}})
        run4 = self._kn_wait_run(
            source_id,
            self.api.request(
                "POST",
                f"/knowledge-ingest/sources/{source_id}/runs/{run3['id']}/retry")["id"])
        self.assertEqual("SUCCESS", run4["status"])
        self.assertEqual("RETRY", run4["triggerMode"])
        self.assertEqual(0, run4["totalCount"])

    def test_knowledge_dir_collect(self):
        # CAP-119 FR-20：dir/1 目录采集——相对路径游标、格式白名单、递归、
        # 超 maxFileSizeMb 逐项预失败（PARTIAL + 原因可定位）、删除后重试 SUCCESS、
        # 重放幂等不产生重复修订。
        dir_src = self.workspace / ("dir-src-" + uuid.uuid4().hex[:8])
        (dir_src / "sub").mkdir(parents=True)
        token = uuid.uuid4().hex[:8]
        (dir_src / "a.md").write_text(f"# 目录文档 A {token}\n", encoding="utf-8")
        (dir_src / "b.txt").write_text(f"目录文本 B {token}\n", encoding="utf-8")
        (dir_src / "sub" / "c.md").write_text(f"# 目录文档 C {token}\n", encoding="utf-8")
        # 1MB+64 字节：maxFileSizeMb=1 下必超限
        (dir_src / "big.txt").write_bytes(b"x" * (1024 * 1024 + 64))

        plugins = self.api.request("GET", "/knowledge-ingest/plugins")
        dir_plugin = next(p for p in plugins if p["pluginId"] == "dir")
        self.assertTrue(dir_plugin["supportsCollect"])
        self.assertIn("rootDir", {f["key"] for f in dir_plugin["configSchema"]})

        source_key = "E2E-DIR-" + uuid.uuid4().hex[:8]
        config = {"rootDir": str(dir_src), "maxFileSizeMb": "1"}
        created = self.api.request("POST", "/knowledge-ingest/sources", {
            "pluginId": "dir", "pluginVersion": "1", "sourceKey": source_key,
            "name": "E2E 目录来源", "maintainer": "admin",
            "mapping": {"businessDomains": ["TECH"], "contentTypes": ["GUIDE"]},
            "config": config})
        source_id = created["id"]

        test = self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/test")
        self.assertTrue(test["ok"], test.get("message"))
        self.assertIn("4 个文件", test["message"])
        preview = self.api.request(
            "POST", f"/knowledge-ingest/sources/{source_id}/preview?limit=2")
        self.assertEqual(2, len(preview["items"]))
        self.assertTrue(preview["limited"])
        self.assertEqual("a.md", preview["items"][0]["sourceRecordId"])

        # 首次同步：big.txt 超限逐项预失败 → PARTIAL，游标停在连续确认位置 b.txt
        run1 = self._kn_wait_run(
            source_id,
            self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs")["id"])
        self.assertEqual("PARTIAL", run1["status"])
        self.assertEqual(3, run1["receivedCount"])
        self.assertEqual(1, run1["failedCount"])
        self.assertEqual("b.txt", run1["cursorAfter"])
        statuses = {i["sourceRecordId"]: i["status"] for i in run1["items"]}
        self.assertEqual("RECEIVED", statuses["a.md"])
        self.assertEqual("FAILED", statuses["big.txt"])
        self.assertIn("上限", next(i["error"] for i in run1["items"]
                                   if i["sourceRecordId"] == "big.txt"))
        instance = self.api.request("GET", f"/knowledge-ingest/sources/{source_id}")
        self.assertEqual("b.txt", instance["syncCursor"])
        revision = self.api.request(
            "GET", "/knowledge-ingest/material-revisions/"
                   + next(i["revisionId"] for i in run1["items"]
                          if i["sourceRecordId"] == "a.md"))
        self.assertEqual("a.md", revision["title"])
        self.assertEqual("MD", revision["format"])

        # 移除超限文件后重试：sub/c.md 已登记过 → REPLAY，不产生重复修订
        (dir_src / "big.txt").unlink()
        run2 = self._kn_wait_run(
            source_id,
            self.api.request(
                "POST",
                f"/knowledge-ingest/sources/{source_id}/runs/{run1['id']}/retry")["id"])
        self.assertEqual("SUCCESS", run2["status"])
        self.assertEqual(0, run2["receivedCount"])
        self.assertEqual(1, run2["replayCount"])
        self.assertEqual("sub/c.md", run2["cursorAfter"])
        instance = self.api.request("GET", f"/knowledge-ingest/sources/{source_id}")
        self.assertEqual("sub/c.md", instance["syncCursor"])

        # 已确认的文件被原地修改，同时新增文件排序在上一轮游标之前。
        (dir_src / "a.md").write_text(f"# 目录文档 A 修订 {token}\n", encoding="utf-8")
        (dir_src / "0.md").write_text(f"# 目录新增文档 {token}\n", encoding="utf-8")
        run3 = self._kn_wait_run(
            source_id,
            self.api.request("POST", f"/knowledge-ingest/sources/{source_id}/runs")["id"])
        self.assertEqual("SUCCESS", run3["status"])
        self.assertEqual(2, run3["receivedCount"])
        self.assertEqual(2, run3["replayCount"])
        received = {i["sourceRecordId"]: i["revisionId"]
                    for i in run3["items"] if i["status"] == "RECEIVED"}
        self.assertEqual({"0.md", "a.md"}, set(received))
        self.assertNotEqual(revision["id"], received["a.md"])

    def test_knowledge_chat_draft(self):
        # CAP-119 FR-20：对话转草稿——从自己的问答会话勾选消息转知识草稿，溯源
        # （会话 ID + 所选消息 seq）写入修订且恒待核实；清单只列本人会话、他人 404 不可读；
        # 清单外/空选 seq 400。fake runner 回显落库即证明问答流水可回溯。
        from support import Api
        go_chat = bool(os.environ.get("E2E_GO_RUNNER"))
        node_id = self._cap104_start_runner("e2e-kchatdr-" + uuid.uuid4().hex[:8],
                                            go_chat=go_chat)

        token = uuid.uuid4().hex[:8]
        message = f"E2E 对话转草稿提问 {token}"
        chat = self.api.request("POST", "/chats", {"message": message, "agentNodeId": node_id})
        chat_id = chat["id"]

        def cleanup_chat():
            for method, path in (("POST", f"/chats/{chat_id}/kill"),
                                 ("DELETE", f"/chats/{chat_id}")):
                try:
                    self.api.request(method, path)
                except AssertionError:
                    pass  # 已终态/已删：清理尽力而为
        self.addCleanup(cleanup_chat)

        # 等 runner 回显落库：流水出现本人提问 + 至少一条 assistant 回复
        deadline = time.monotonic() + 60
        while True:
            transcript = self.api.request(
                "GET", f"/knowledge-ingest/chat-transcripts/{chat_id}")
            messages = transcript["messages"]
            user_msg = next((m for m in messages
                             if m["type"] == "user" and m["content"] == message), None)
            assistant_msg = next((m for m in messages if m["type"] == "assistant"), None)
            if user_msg and assistant_msg:
                break
            self.assertLess(time.monotonic(), deadline,
                            "问答流水 60s 内未出现回显（user/assistant 消息）")
            time.sleep(1)
        if not go_chat:
            self.assertIn(token, assistant_msg["content"])  # fake 回显「收到：<msg>」

        # 清单只列本人会话；他人（新建 DEVELOPER 用户）读不到 → 404，清单也不含
        summaries = self.api.request("GET", "/knowledge-ingest/chat-transcripts")
        self.assertIn(chat_id, {s["id"] for s in summaries})
        username = "e2e-kchat-" + uuid.uuid4().hex[:10]
        password = "e2e-" + uuid.uuid4().hex
        user = self.api.request("POST", "/auth/users", {"username": username,
                                                        "password": password,
                                                        "role": "DEVELOPER"})
        self.addCleanup(self.api.request, "DELETE", "/auth/users/" + user["id"])
        other = Api(self.api.base)
        other.login(username, password)
        other.request("GET", f"/knowledge-ingest/chat-transcripts/{chat_id}", expected=404)
        other_summaries = other.request("GET", "/knowledge-ingest/chat-transcripts")
        self.assertNotIn(chat_id, {s["id"] for s in other_summaries})

        # 勾选消息转草稿：溯源写入修订、恒待核实、主领域/主类型随请求固化
        seqs = sorted([user_msg["seq"], assistant_msg["seq"]])
        title = f"E2E 对话草稿 {token}"
        detail = self.api.request("POST", "/knowledge-ingest/chat-drafts", {
            "chatId": chat_id, "seqs": seqs, "title": title,
            "conclusion": f"确认结论 {token}",
            "applicabilitySummary": "仅 E2E 环境",
            "businessDomains": ["TECH"], "primaryBusinessDomain": "TECH",
            "contentTypes": ["GUIDE"], "primaryContentType": "GUIDE"})
        revision = next(r for r in detail["revisions"]
                        if r["revisionNo"] == detail["item"]["latestRevisionNo"])
        self.assertEqual(title, revision["title"])
        self.assertEqual("DRAFT", revision["status"])
        self.assertTrue(revision["needsVerification"])
        self.assertEqual(chat_id, revision["upstreamChatId"])
        self.assertEqual(seqs, revision["upstreamChatSeqs"])
        self.assertEqual("TECH", revision["primaryBusinessDomain"])
        self.assertEqual("GUIDE", revision["primaryContentType"])

        # 清单外 seq / 空选 / 缺失标题 → 400，不产生草稿
        base = {"chatId": chat_id, "title": title, "conclusion": "x"}
        self.api.request("POST", "/knowledge-ingest/chat-drafts",
                         {**base, "seqs": [max(seqs) + 1000]}, expected=400)
        self.api.request("POST", "/knowledge-ingest/chat-drafts",
                         {**base, "seqs": []}, expected=400)
        self.api.request("POST", "/knowledge-ingest/chat-drafts",
                         {"chatId": chat_id, "seqs": seqs, "conclusion": "x"}, expected=400)

    def test_knowledge_qa(self):
        # CAP-122 知识问答：权限化检索注入 + 多轮异步回答（fake runner 经 EOF 钩子产文，
        # 引用 [n] 解析落库）+ 失败重试 + owner 隔离 404 + 总结成文档回流收集（contribute 收口）。
        from support import Api
        token = "E2EQA-" + uuid.uuid4().hex[:8].upper()

        # 先备一条已发布知识（结论含 token），作为检索注入与引用来源
        receipt = self._kn_submit(token + "-src", token + " 资料",
                                  f"# {token}\n\n{token} 集群搭建步骤正文。\n",
                                  record="rec-" + uuid.uuid4().hex[:10])
        # 类型取 CONCEPT：GUIDE 属版本敏感类型，发布还要求确认适用版本（FR-05 口径）
        item = self._kn_item(token + " 集群搭建", token + " 结论：三节点镜像队列。",
                             evidence=[self._kn_evidence(receipt["revisionId"], "L1")],
                             types=("CONCEPT",), primary_type="CONCEPT")
        revision_id = item["revisions"][0]["id"]
        published = self._kn_publish(revision_id)
        self.assertEqual("PUBLISHED", published["status"])

        node_id = self._cap104_start_runner("e2e-kqa-" + uuid.uuid4().hex[:8])
        self.api.request("POST", f"/agent-nodes/{node_id}/default")
        self.addCleanup(self.api.request, "POST", f"/agent-nodes/{node_id}/unset-default")

        # fake EOF 钩子：回答/总结共用一个单行 JSON 指令值（回答正文即该 JSON 串；
        # 总结 prompt 里该指令行随提问原文再现 → 总结草稿解析成功）
        answer_json = json.dumps({
            "title": token + " 总结文档",
            "contentMd": token + " 会话总结正文，引用 [1] 的结论。",
            "businessDomains": ["TECH"], "contentTypes": ["GUIDE"]}, ensure_ascii=False)
        question = (f"E2E 知识问答提问 {token}\n"
                    f"__FAKE_EOF_RESULT__={answer_json}")

        session = self.api.request("POST", "/knowledge-ingest/qa-sessions", {})
        session_id = session["id"]
        self.assertEqual("ACTIVE", session["status"])

        def wait_assistant(count, timeout=90):
            deadline = time.monotonic() + timeout
            while True:
                msgs = self.api.request(
                    "GET", f"/knowledge-ingest/qa-sessions/{session_id}/messages")
                assistants = [m for m in msgs if m["role"] == "ASSISTANT"]
                if len(assistants) >= count and all(
                        m["status"] != "RUNNING" for m in assistants):
                    return msgs
                self.assertLess(time.monotonic(), deadline,
                                "问答回答 90s 内未结束（fake runner）")
                time.sleep(1)

        # 第一轮：提问 → RUNNING 占位 → 异步 SUCCEEDED；检索注入命中已发布知识，[1] 引用落库
        posted = self.api.request(
            "POST", f"/knowledge-ingest/qa-sessions/{session_id}/messages",
            {"content": question})
        self.assertEqual("RUNNING", posted["assistant"]["status"])
        self.assertEqual("USER", posted["user"]["role"])
        msgs = wait_assistant(1)
        answer = next(m for m in msgs if m["role"] == "ASSISTANT")
        self.assertEqual("SUCCEEDED", answer["status"])
        self.assertIn(token, answer["content"])
        self.assertEqual("RUNNER", answer["aiRoute"])
        self.assertTrue(answer["aiSessionId"], "RUNNER 路由必须记录 one-shot 会话 ID")
        citations = answer["citations"]
        self.assertIsNotNone(citations, "注入清单必须落库")
        hit = next((c for c in citations["items"] if token in c["title"]), None)
        self.assertIsNotNone(hit, "检索注入应命中已发布知识")
        self.assertIn(1, citations["cited"], "回答中的 [1] 应解析为实际引用")

        # 标题默认取首问；第二轮问答证明多轮顺序推进。
        # 第二轮提问不带 EOF 指令：回答 prompt 的历史里含首问指令行，fake 的
        # 「最后指令生效」会让第二轮回答也产出同一份 JSON（同时保住总结解析输入）
        detail = self.api.request("GET", f"/knowledge-ingest/qa-sessions/{session_id}")
        self.assertTrue(detail["title"].startswith("E2E 知识问答提问"))
        self.api.request("POST", f"/knowledge-ingest/qa-sessions/{session_id}/messages",
                         {"content": f"第二轮追问 {token}"})
        msgs = wait_assistant(2)
        seqs = [m["seq"] for m in msgs]
        self.assertEqual(sorted(seqs), seqs)
        self.assertEqual(4, len(msgs))
        self.assertIn(token, msgs[-1]["content"])

        # 归档不可提问，恢复后可提问
        archived = self.api.request(
            "POST", f"/knowledge-ingest/qa-sessions/{session_id}/archive", {"archived": True})
        self.assertEqual("ARCHIVED", archived["status"])
        self.api.request("POST", f"/knowledge-ingest/qa-sessions/{session_id}/messages",
                         {"content": "归档后提问"}, expected=409)
        restored = self.api.request(
            "POST", f"/knowledge-ingest/qa-sessions/{session_id}/archive", {"archived": False})
        self.assertEqual("ACTIVE", restored["status"])

        # owner 隔离：他人（DEVELOPER）读会话/消息/发消息一律 404，列表不含
        other, _ = self._kn_user(role="DEVELOPER")
        other.request("GET", f"/knowledge-ingest/qa-sessions/{session_id}", expected=404)
        other.request("GET", f"/knowledge-ingest/qa-sessions/{session_id}/messages",
                      expected=404)
        other.request("POST", f"/knowledge-ingest/qa-sessions/{session_id}/messages",
                      {"content": "越权提问"}, expected=404)
        other_list = other.request("GET", "/knowledge-ingest/qa-sessions")
        self.assertNotIn(session_id, {s["id"] for s in other_list})

        # 失败重试：撤销平台默认节点 → 回答失败 FAILED；恢复默认节点后重试成功
        self.api.request("POST", f"/agent-nodes/{node_id}/unset-default")
        self.api.request("POST", f"/knowledge-ingest/qa-sessions/{session_id}/messages",
                         {"content": "无节点提问"})
        msgs = wait_assistant(3)
        failed = msgs[-1]
        self.assertEqual("FAILED", failed["status"])
        self.assertTrue(failed["error"])
        self.api.request("POST", f"/agent-nodes/{node_id}/default")
        retried = self.api.request(
            "POST", f"/knowledge-ingest/qa-sessions/{session_id}/messages/"
                    f"{failed['id']}/retry")
        self.assertEqual("RUNNING", retried["status"])
        msgs = wait_assistant(3)
        self.assertEqual("SUCCEEDED", msgs[-1]["status"])

        # 总结成文档：RUNNING → SUCCEEDED，草稿含 AI 建议的标题/正文/分类
        summary = self.api.request(
            "POST", f"/knowledge-ingest/qa-sessions/{session_id}/summary")
        self.assertEqual("RUNNING", summary["summaryStatus"])
        deadline = time.monotonic() + 90
        while True:
            detail = self.api.request("GET", f"/knowledge-ingest/qa-sessions/{session_id}")
            if detail["summaryStatus"] != "RUNNING":
                break
            self.assertLess(time.monotonic(), deadline, "总结 90s 内未结束")
            time.sleep(1)
        self.assertEqual("SUCCEEDED", detail["summaryStatus"])
        draft = detail["summaryDraft"]
        self.assertEqual(token + " 总结文档", draft["title"])
        self.assertIn(token, draft["contentMd"])
        self.assertEqual(["TECH"], draft["businessDomains"])

        # 回流收集：无 contribute 授权的 DEVELOPER 被 API 闸 403；
        # 本人（admin）收集成功 → 进资料列表并回写指针
        other.request("POST", f"/knowledge-ingest/qa-sessions/{session_id}/collect",
                      {"title": "x", "contentMd": "y"}, expected=403)
        collect = self.api.request(
            "POST", f"/knowledge-ingest/qa-sessions/{session_id}/collect",
            {"title": draft["title"], "contentMd": draft["contentMd"],
             "businessDomains": ["TECH"], "contentTypes": ["GUIDE"]})
        self.assertTrue(collect["materialId"])
        detail = self.api.request("GET", f"/knowledge-ingest/qa-sessions/{session_id}")
        self.assertEqual(collect["materialId"], detail["collectedMaterialId"])
        material = self.api.request(
            "GET", f"/knowledge-ingest/materials/{collect['materialId']}")
        self.assertEqual(draft["title"], material["material"]["title"])

    def test_knowledge_combined_search(self):
        # CAP-119 M4 FR-21 组合检索：关键字与筛选 AND 组合、kind/status 按侧生效、
        # 产品/版本/环境只作用于条目适用性（资料未规范化适用性，未知不等于通用）、
        # 权限随命中收敛；按版本检索命中后可经证据修订读取完整章节。
        token = "E2E-KN-COMB-" + uuid.uuid4().hex[:8].upper()
        content = f"# {token} 指南\n\n{token} 章节正文：按步骤完成安装。\n"
        receipt = self._kn_submit(token + "-src", token + " 指南资料", content,
                                  record="rec-" + uuid.uuid4().hex[:10])
        self.assertEqual("PARSED", receipt["parseStatus"])
        material_id = receipt["materialId"]
        revision_id = receipt["revisionId"]

        applicability = [
            {"dimension": "PRODUCT", "operator": "EQ", "value": "ADMQ", "confirmed": True},
            {"dimension": "VERSION", "operator": "RANGE",
             "startValue": "2.0", "endValue": "3.0", "confirmed": True},
            {"dimension": "ENV", "operator": "IN", "value": "LINUX,WINDOWS", "confirmed": True},
        ]
        created = self._kn_item(token + " 组合检索结论", f"{token} 结论：按文档配置。",
                                evidence=[self._kn_evidence(revision_id)],
                                applicability=applicability, summary="ADMQ 2.0-3.0")
        item_id = created["item"]["id"]
        irev = created["revisions"][0]["id"]
        self.assertEqual("PUBLISHED", self._kn_publish(irev)["status"])

        # 关键字命中两侧（既有行为），ITEM 命中携带适用性摘要
        hits = self._kn_search(token)
        self.assertEqual({"MATERIAL", "ITEM"}, {h["kind"] for h in hits["hits"]})
        item_hit = next(h for h in hits["hits"] if h["kind"] == "ITEM")
        self.assertEqual(irev, item_hit["itemRevisionId"])
        self.assertEqual("ADMQ 2.0-3.0", item_hit["applicabilitySummary"])
        material_hit = next(h for h in hits["hits"] if h["kind"] == "MATERIAL")
        self.assertIsNone(material_hit["applicabilitySummary"])

        # 版本区间内命中条目；区间外不命中（适用性筛选下资料命中不参与）
        hits = self._kn_search("", filters={"version": "2.5"})
        self.assertEqual(1, hits["total"])
        self.assertEqual(["ITEM"], [h["kind"] for h in hits["hits"]])
        self.assertEqual(0, self._kn_search("", filters={"version": "4.0"})["total"])
        self.assertEqual(0, self._kn_search("", filters={"version": "1.9"})["total"])

        # 产品 EQ / 环境 IN / 分类与 kind/status 组合
        self.assertEqual(1, self._kn_search("", filters={"product": "ADMQ"})["total"])
        self.assertEqual(0, self._kn_search("", filters={"product": "OTHER"})["total"])
        self.assertEqual(1, self._kn_search("", filters={"env": "LINUX"})["total"])
        self.assertEqual(0, self._kn_search("", filters={"env": "MACOS"})["total"])
        hits = self._kn_search("", filters={"domain": "TECH", "contentType": "GUIDE"})
        self.assertEqual({"MATERIAL", "ITEM"}, {h["kind"] for h in hits["hits"]})
        self.assertEqual(0, self._kn_search("", filters={"domain": "OPS"})["total"])
        hits = self._kn_search(token, filters={"kind": "MATERIAL"})
        self.assertEqual(["MATERIAL"], [h["kind"] for h in hits["hits"]])
        hits = self._kn_search(token, filters={"kind": "ITEM"})
        self.assertEqual(["ITEM"], [h["kind"] for h in hits["hits"]])
        hits = self._kn_search("", filters={"status": "PUBLISHED"})
        self.assertTrue(hits["hits"])
        self.assertTrue(all(h["kind"] == "ITEM" for h in hits["hits"]))
        self.assertIn(irev, {h["itemRevisionId"] for h in hits["hits"]})
        hits = self._kn_search("", filters={"status": "ACTIVE"})
        self.assertTrue(hits["hits"])
        self.assertTrue(all(h["kind"] == "MATERIAL" for h in hits["hits"]))
        self.assertIn(revision_id, {h["revisionId"] for h in hits["hits"]})
        self.assertEqual(0, self._kn_search("", filters={"status": "ARCHIVED"})["total"])
        hits = self._kn_search("", filters={"status": "DRAFT"})
        self.assertTrue(all(h["kind"] == "ITEM" for h in hits["hits"]))
        self.assertNotIn(item_id, {h["itemId"] for h in hits["hits"]})
        hits = self._kn_search(token, filters={"kind": "MATERIAL", "sourceId": "no-such"})
        self.assertEqual(0, hits["total"])
        # 关键字 + 适用性筛选 AND 组合
        hits = self._kn_search(token, filters={"version": "2.5"})
        self.assertEqual(["ITEM"], [h["kind"] for h in hits["hits"]])

        # 全部条件为空 / 非法 kind / 非法 status → 400
        self.api.request("GET", "/knowledge-ingest/search", expected=400)
        self.api.request("GET", "/knowledge-ingest/search?keyword=", expected=400)
        self.api.request("GET", "/knowledge-ingest/search?kind=ALL", expected=400)
        self.api.request("GET", "/knowledge-ingest/search?status=NOPE", expected=400)

        # 未授权用户：资料/结论不可见；结论授权后只见 ITEM 命中（权限随命中收敛）
        viewer, username = self._kn_user("VIEWER")
        self.assertEqual(0, self._kn_search(token, client=viewer)["total"])
        self.assertEqual(0, self._kn_search("", client=viewer,
                                            filters={"version": "2.5"})["total"])
        self.api.request("POST", f"/knowledge-ingest/item-revisions/{irev}/grants",
                         {"subjectType": "USER", "subjectId": username})
        granted = self._kn_search("", client=viewer, filters={"version": "2.5"})
        self.assertEqual(1, granted["total"])
        self.assertEqual(item_id, granted["hits"][0]["itemId"])

        # 按版本检索命中后可读取证据修订的完整章节（标题/目录/正文定位）
        hits = self._kn_search("", filters={"version": "2.5"})
        self.assertEqual(irev, hits["hits"][0]["itemRevisionId"])
        detail = self.api.request("GET", "/knowledge-ingest/items/" + item_id)
        self.assertEqual(revision_id,
                         detail["revisions"][0]["evidence"][0]["materialRevisionId"])
        outline = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/outline")
        self.assertEqual("L1", outline["sections"][0]["ref"])
        section = self.api.request(
            "GET", f"/knowledge-ingest/material-revisions/{revision_id}/sections/L1")
        self.assertEqual(content, section["body"])
        self.assertFalse(section["truncated"])

    def test_personal_todo(self):
        """CAP-124 个人待办：普通用户全生命周期 + owner 隔离 + 子任务进度推导 + 不污染工作日志。"""
        from support import Api
        username = "e2e-todo-" + uuid.uuid4().hex[:10]
        password = "e2e-" + uuid.uuid4().hex
        user = self.api.request("POST", "/auth/users", {"username": username, "password": password,
                                                        "role": "DEVELOPER"})
        self.addCleanup(self._ensure_user_absent, username)
        client = Api(self.api.base)
        client.login(username, password)

        # 新建（标签归一化：大小写/空白/重复），默认状态 TODO
        todo = client.request("POST", "/todos", {
            "title": "E2E 待办", "contentMd": "**正文** kwtoken123",
            "tags": [" Work ", "work", "LIFE"], "priority": "HIGH"})
        tid = todo["id"]
        self.addCleanup(self._ensure_todo_absent, client, tid)
        self.assertEqual("TODO", todo["status"])
        self.assertEqual(["work", "life"], todo["tags"])

        # 非法枚举值 400；pageSize 超限 400
        client.request("POST", "/todos", {"title": "x", "status": "DOINGG"}, expected=400)
        client.request("GET", "/todos?size=201", expected=400)

        # 标签精确匹配：work 不应命中 workout
        gym = client.request("POST", "/todos", {"title": "健身", "tags": ["workout"]})
        self.addCleanup(self._ensure_todo_absent, client, gym["id"])
        tagged = client.request("GET", "/todos?tag=work&size=50")
        self.assertTrue(all("work" in t["tags"] and "workout" not in t["tags"]
                            for t in tagged["items"]))
        self.assertIn(tid, {t["id"] for t in tagged["items"]})
        # 关键字模糊命中正文
        kw = client.request("GET", "/todos?keyword=kwtoken123")
        self.assertIn(tid, {t["id"] for t in kw["items"]})
        # 标签集合接口
        tags = client.request("GET", "/todos/tags")
        self.assertIn("work", tags)

        # 编辑：标题 + 手动进度
        updated = client.request("PUT", f"/todos/{tid}",
                                 {"title": "E2E 待办 v2", "progress": 30})
        self.assertEqual(30, updated["progress"])
        self.assertEqual("E2E 待办 v2", updated["title"])

        # 子任务驱动进度：2 项勾 1 项 → 50
        item1 = client.request("POST", f"/todos/{tid}/items", {"content": "子任务一"})
        item2 = client.request("POST", f"/todos/{tid}/items", {"content": "子任务二"})
        client.request("PUT", f"/todos/{tid}/items/{item1['id']}", {"done": True})
        detail = client.request("GET", f"/todos/{tid}")
        self.assertEqual(50, detail["item"]["progress"])
        self.assertEqual(2, len(detail["checklist"]))
        self.assertLessEqual(detail["checklist"][0]["sortNo"], detail["checklist"][1]["sortNo"])
        self.assertEqual("子任务二", detail["checklist"][1]["content"])

        # 删空子任务 → 回到手填口径（保留最后推导值，不再变）
        client.request("DELETE", f"/todos/{tid}/items/{item1['id']}")
        client.request("DELETE", f"/todos/{tid}/items/{item2['id']}")
        client.request("PUT", f"/todos/{tid}", {"title": "E2E 待办 v2", "progress": 40})
        self.assertEqual(40, client.request("GET", f"/todos/{tid}")["item"]["progress"])

        # 进展记录：追加 + 详情倒序 + 删除
        note1 = client.request("POST", f"/todos/{tid}/notes", {"contentMd": "第一次进展"})
        note2 = client.request("POST", f"/todos/{tid}/notes", {"contentMd": "第二次进展"})
        detail = client.request("GET", f"/todos/{tid}")
        self.assertEqual([note2["id"], note1["id"]], [n["id"] for n in detail["notes"]])
        client.request("DELETE", f"/todos/{tid}/notes/{note2['id']}")
        self.assertEqual(1, len(client.request("GET", f"/todos/{tid}")["notes"]))

        # 完成 → 进度强制 100；改回 DOING 不重置（PUT 为整体替换，title 必带）
        done = client.request("PUT", f"/todos/{tid}", {"title": "E2E 待办 v2", "status": "DONE"})
        self.assertEqual(100, done["progress"])
        back = client.request("PUT", f"/todos/{tid}", {"title": "E2E 待办 v2", "status": "DOING"})
        self.assertEqual(100, back["progress"])
        # 放弃 → 进度不受影响
        dropped = client.request("PUT", f"/todos/{tid}", {"title": "E2E 待办 v2", "status": "DROPPED"})
        self.assertEqual(100, dropped["progress"])

        # owner 隔离：admin（他人）读/改/子资源一律 404
        self.api.request("GET", f"/todos/{tid}", expected=404)
        self.api.request("PUT", f"/todos/{tid}", {"title": "越权"}, expected=404)
        self.api.request("DELETE", f"/todos/{tid}", expected=404)
        self.api.request("POST", f"/todos/{tid}/items", {"content": "x"}, expected=404)
        self.api.request("POST", f"/todos/{tid}/notes", {"contentMd": "x"}, expected=404)
        admin_list = self.api.request("GET", "/todos?size=200")
        self.assertNotIn(tid, {t["id"] for t in admin_list["items"]})

        # 跨待办子资源寻址 404：item3/note1 属于 tid，经另一条待办的 id 寻址
        item3 = client.request("POST", f"/todos/{tid}/items", {"content": "子任务三"})
        other = client.request("POST", "/todos", {"title": "另一条"})
        self.addCleanup(self._ensure_todo_absent, client, other["id"])
        client.request("PUT", f"/todos/{other['id']}/items/{item3['id']}",
                       {"done": True}, expected=404)
        client.request("DELETE", f"/todos/{other['id']}/items/{item3['id']}", expected=404)
        client.request("DELETE", f"/todos/{other['id']}/notes/{note1['id']}", expected=404)

        # 待办数据不得渗入工作日志
        entries = client.request("GET", "/worklog/entries?from=2020-01-01&to=2099-12-31&size=200")
        body = json.dumps(entries, ensure_ascii=False)
        self.assertNotIn("E2E 待办", body)
        daily = client.request("GET", "/worklog/daily?date=2099-01-01")
        self.assertNotIn("E2E 待办", json.dumps(daily, ensure_ascii=False))

        # 删除：级联清子行，再访问 404
        client.request("DELETE", f"/todos/{tid}")
        client.request("GET", f"/todos/{tid}", expected=404)

    def _ensure_todo_absent(self, client, tid):
        try:
            client.request("DELETE", f"/todos/{tid}")
        except AssertionError:
            pass


class CopilotContract(unittest.TestCase):
    """Migrated from cap76_tools_contract.py; GET-only, requires admin."""
    api = None
    workspace = None

    def setUp(self):
        self.doc = self.api.request("GET", "/copilot/admin/openapi.json")
        self.tools = self.api.request("GET", "/copilot/admin/tools")
        self.assertIsInstance(self.tools, list)
        self.assertTrue(self.tools, "tool registry must not be empty")
        (self.workspace / "copilot-openapi.json").write_text(
            json.dumps(self.doc, ensure_ascii=False, indent=2), encoding="utf-8")

    def test_document_metadata(self):
        self.assertEqual("3.0.3", self.doc["openapi"])
        self.assertTrue(self.doc["info"]["title"])
        self.assertTrue(self.doc["info"]["version"])

    def test_operation_inventory(self):
        names = {t["name"] for t in self.tools}
        paths = self.doc["paths"]
        self.assertEqual(len(names), len(self.tools), "duplicate tool names")
        self.assertEqual({"/tools/" + n for n in names}, set(paths))
        self.assertEqual(names, {p["post"]["operationId"] for p in paths.values()})

    def test_operation_contracts(self):
        for tool in self.tools:
            operation = self.doc["paths"]["/tools/" + tool["name"]]["post"]
            self.assertEqual(tool["name"], operation["operationId"])
            self.assertEqual(tool.get("title"), operation.get("summary"))
            for ext, key in (("x-tool-risk", "risk"), ("x-min-role", "minRole"),
                             ("x-owner-module", "ownerModule"), ("x-tool-since", "since")):
                self.assertEqual(tool.get(key), operation.get(ext), f'{tool["name"]}: {ext}')
            self.assertEqual(json.loads(tool.get("parametersSchema") or "{}"),
                             operation["requestBody"]["content"]["application/json"]["schema"])
