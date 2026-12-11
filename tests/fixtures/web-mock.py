# -*- coding: utf-8 -*-
"""CAP-119 FR-20 链接采集插件的假网页服务（Python 标准库 http.server，无第三方依赖）。

静态页供 link/1 插件实测：HTML 转 Markdown、ETag 源修订号、重定向链复验
（/jump 单跳、/jump-foreign 跳清单外主机 → 逐项预失败）。

用法：python tests/fixtures/web-mock.py [port]

端点：
  GET /guide          HTML 文档（title=“E2E 链接指南”，h1/li/a），ETag: e2e-v1
  GET /runbook        text/plain 纯文本
  GET /jump           302 → /guide
  GET /jump-foreign   302 → http://example.com/blocked（主机不在 127.0.0.1 允许清单内）
  GET /__ready        就绪探针（200）
"""
import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 18200

GUIDE_HTML = """<!DOCTYPE html>
<html><head><title>E2E 链接指南</title></head>
<body>
<h1>E2E 总览</h1>
<p>链接采集的验收页面。</p>
<ul><li>要点一</li><li>要点二</li></ul>
<p>详见 <a href="/runbook">手册</a>。</p>
</body></html>
"""

RUNBOOK_TEXT = "纯文本手册内容\n第二行\n"


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        pass

    def _respond(self, status, body, content_type, headers=None):
        data = body.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def _redirect(self, location):
        self.send_response(302)
        self.send_header("Location", location)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_GET(self):
        if self.path == "/guide":
            self._respond(200, GUIDE_HTML, "text/html; charset=utf-8",
                          {"ETag": '"e2e-v1"'})
        elif self.path == "/runbook":
            self._respond(200, self.server.runbook, "text/plain; charset=utf-8")
        elif self.path == "/jump":
            self._redirect("/guide")
        elif self.path == "/jump-foreign":
            self._redirect("http://example.com/blocked")
        elif self.path == "/__ready":
            self._respond(200, "ok", "text/plain")
        else:
            self._respond(404, "not found", "text/plain")

    def do_PUT(self):
        if self.path != "/__runbook":
            self._respond(404, "not found", "text/plain")
            return
        payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.runbook = payload["text"]
        self._respond(200, "ok", "text/plain")


if __name__ == "__main__":
    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    server.runbook = RUNBOOK_TEXT
    server.serve_forever()
