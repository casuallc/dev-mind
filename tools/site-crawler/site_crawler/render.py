"""Playwright JS 渲染回退：懒加载（未装 playwright 时静态抓取不受影响），渲染请求拦截白名单。"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass

from .config import Config

# 渲染时恒拦截的资源类型（提速 + 降噪）；脚本/样式/XHR 仅放行白名单主机
_BLOCK_TYPES = {"image", "media", "font"}
# 常见跟踪/广告域，渲染白名单外的额外黑名单（白名单先判，名单内仍再过滤这些）
_TRACK_HOST_FRAGMENTS = ("google-analytics", "googletagmanager", "doubleclick",
                         "baidu.com/hm", "segment.io", "hotjar")


class RenderUnavailable(Exception):
    pass


@dataclass
class RenderResult:
    url: str
    html: str
    render_ms: int


class Renderer:
    """单浏览器实例 + 并发闸（默认 1）。用 async Playwright API 嵌入抓取事件循环。"""

    def __init__(self, config: Config, concurrency: int = 1, timeout_seconds: float = 30.0):
        self._config = config
        self._sem = asyncio.Semaphore(concurrency)
        self._timeout_ms = int(timeout_seconds * 1000)
        self._playwright = None
        self._browser = None

    async def __aenter__(self) -> "Renderer":
        try:
            from playwright.async_api import async_playwright
        except ImportError as e:
            raise RenderUnavailable(
                "未安装 playwright：pip install playwright && playwright install chromium"
            ) from e
        self._playwright = await async_playwright().start()
        self._browser = await self._playwright.chromium.launch(headless=True)
        return self

    async def __aexit__(self, *exc) -> None:
        if self._browser:
            await self._browser.close()
        if self._playwright:
            await self._playwright.stop()

    async def render(self, url: str) -> RenderResult:
        import time

        async with self._sem:
            context = await self._browser.new_context(
                user_agent=None,  # 沿用 UA 由请求头发送侧负责；浏览器保持默认更像真人
                ignore_https_errors=False,
            )
            page = await context.new_page()
            await page.route("**/*", self._intercept)
            started = time.monotonic()
            try:
                # networkidle 在有长连接/埋点的页面恒 30s 超时；domcontentloaded + 短 settle 更稳
                response = await page.goto(url, wait_until="domcontentloaded",
                                           timeout=self._timeout_ms)
                if response is None or response.status != 200:
                    status = response.status if response else "无响应"
                    raise RenderUnavailable(f"渲染目标返回 HTTP {status}: {url}")
                # 给懒加载/水合内容稳定机会（Docusaurus 等 SPA 需要）
                await page.wait_for_timeout(1500)
                html = await page.content()
                return RenderResult(url=page.url, html=html,
                                    render_ms=int((time.monotonic() - started) * 1000))
            except RenderUnavailable:
                raise
            except Exception as e:
                raise RenderUnavailable(f"渲染失败: {type(e).__name__}: {e}") from e
            finally:
                await context.close()

    async def _intercept(self, route) -> None:
        request = route.request
        if request.resource_type in _BLOCK_TYPES:
            await route.abort()
            return
        from .urlutil import split_url

        host, _ = split_url(request.url)
        if host and any(f in host for f in _TRACK_HOST_FRAGMENTS):
            await route.abort()
            return
        if host and not self._config.host_allowed(host):
            await route.abort()  # 白名单外资源一律不加载（防出界/防追踪）
            return
        await route.continue_()
