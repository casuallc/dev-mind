"""静态抓取层：httpx + 条件请求 + 限速 + 重试退避 + Retry-After + robots.txt。"""

from __future__ import annotations

import asyncio
import time
import urllib.robotparser
from dataclasses import dataclass
from email.utils import parsedate_to_datetime
from urllib.parse import urlsplit

import httpx

from . import USER_AGENT
from .config import Config

MAX_BODY_BYTES = 2 * 1024 * 1024  # 与平台 link/1 口径一致


class FetchError(Exception):
    def __init__(self, message: str, *, retryable: bool = False):
        super().__init__(message)
        self.retryable = retryable


@dataclass
class FetchResult:
    url: str                    # 最终 URL（跟随重定向后）
    status: int
    html: str | None            # 304 时为 None
    etag: str | None
    last_modified: str | None
    not_modified: bool = False


class RobotsCache:
    """每主机 robots.txt 缓存；默认遵守，ignore 时仅告警。"""

    def __init__(self, client: httpx.AsyncClient, ignore: bool):
        self._client = client
        self._ignore = ignore
        self._parsers: dict[str, urllib.robotparser.RobotFileParser | None] = {}

    async def allowed(self, url: str) -> tuple[bool, float | None]:
        """返回 (是否允许, crawl-delay 秒)。ignore 模式下恒允许。"""
        if self._ignore:
            return True, None
        parts = urlsplit(url)
        base = f"{parts.scheme}://{parts.netloc}"
        if base not in self._parsers:
            self._parsers[base] = await self._load(base)
        parser = self._parsers[base]
        if parser is None:
            return True, None
        delay = parser.crawl_delay(USER_AGENT)
        return parser.can_fetch(USER_AGENT, url), delay

    async def _load(self, base: str) -> urllib.robotparser.RobotFileParser | None:
        rp = urllib.robotparser.RobotFileParser()
        try:
            resp = await self._client.get(f"{base}/robots.txt", timeout=10)
            if resp.status_code != 200:
                return None
            rp.parse(resp.text.splitlines())
            return rp
        except Exception:
            return None  # robots 取不到按允许处理（保守不过度封锁）


class RateLimiter:
    """per-host 最小间隔 + 并发闸。"""

    def __init__(self, interval_ms: int, per_host_concurrency: int):
        self._interval = interval_ms / 1000.0
        self._last: dict[str, float] = {}
        self._semaphores: dict[str, asyncio.Semaphore] = {}
        self._per_host = per_host_concurrency
        self._delays: dict[str, float] = {}  # robots crawl-delay 覆盖

    def set_crawl_delay(self, host: str, seconds: float) -> None:
        self._delays[host] = max(self._delays.get(host, 0), seconds)

    async def acquire(self, host: str) -> asyncio.Semaphore:
        sem = self._semaphores.setdefault(host, asyncio.Semaphore(self._per_host))
        await sem.acquire()
        interval = max(self._interval, self._delays.get(host, 0))
        last = self._last.get(host, 0.0)
        wait = interval - (time.monotonic() - last)
        if wait > 0:
            await asyncio.sleep(wait)
        self._last[host] = time.monotonic()
        return sem


async def fetch_static(client: httpx.AsyncClient, url: str, config: Config,
                       etag: str | None, last_modified: str | None,
                       seed_origin: str) -> FetchResult:
    """静态抓取，带条件请求与重试。retryable 失败重试 config.retries 次。"""
    headers: dict[str, str] = {}
    if etag:
        headers["If-None-Match"] = etag
    if last_modified:
        headers["If-Modified-Since"] = last_modified
    if config.token and _same_origin(url, seed_origin):
        headers["Authorization"] = f"Bearer {config.token}"

    attempt = 0
    while True:
        try:
            resp = await client.get(url, headers=headers, timeout=config.timeout_seconds)
        except (httpx.TransportError, httpx.TimeoutException) as e:
            attempt += 1
            if attempt > config.retries:
                raise FetchError(f"网络错误（重试 {config.retries} 次后放弃）: {e}", retryable=False)
            await asyncio.sleep(min(2 ** attempt, 30))
            continue

        status = resp.status_code
        if status == 304:
            return FetchResult(url=url, status=status, html=None,
                               etag=etag, last_modified=last_modified, not_modified=True)
        if status == 429 or status >= 500:
            attempt += 1
            if attempt > config.retries:
                raise FetchError(f"HTTP {status}（重试 {config.retries} 次后放弃）")
            await asyncio.sleep(_retry_after(resp) or min(2 ** attempt, 30))
            continue
        if status != 200:
            raise FetchError(f"HTTP {status}")
        content_type = resp.headers.get("Content-Type", "").lower()
        if "html" not in content_type and "text/plain" not in content_type \
                and "markdown" not in content_type and content_type:
            raise FetchError(f"非 HTML 内容类型: {content_type.split(';')[0]}")
        if len(resp.content) > MAX_BODY_BYTES:
            raise FetchError("页面正文超过 2MB 上限")
        return FetchResult(
            url=str(resp.url), status=status, html=resp.text,
            etag=_strong_etag(resp.headers.get("ETag")),
            last_modified=_http_date(resp.headers.get("Last-Modified")),
        )


def _same_origin(url: str, origin: str) -> bool:
    a, b = urlsplit(url), urlsplit(origin)
    return (a.scheme, a.hostname, a.port) == (b.scheme, b.hostname, b.port)


def _retry_after(resp: httpx.Response) -> float | None:
    raw = resp.headers.get("Retry-After")
    if not raw:
        return None
    try:
        return min(float(raw), 60.0)
    except ValueError:
        try:
            dt = parsedate_to_datetime(raw)
            return min(max(0.0, (dt.timestamp() - time.time())), 60.0)
        except Exception:
            return None


def _strong_etag(value: str | None) -> str | None:
    if not value or value.startswith("W/"):
        return None
    return value.strip('"')


def _http_date(value: str | None) -> str | None:
    if not value:
        return None
    try:
        parsedate_to_datetime(value)
        return value
    except Exception:
        return None
