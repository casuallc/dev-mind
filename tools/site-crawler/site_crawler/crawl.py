"""BFS 编排：frontier 驱动、per-host 限速、静态优先 + JS 渲染回退、Markdown + frontmatter 落盘。"""

from __future__ import annotations

import asyncio
import hashlib
import logging
from dataclasses import dataclass
from urllib.parse import urlsplit

import httpx

from . import USER_AGENT
from .config import Config
from .extract import extract
from .net import FetchError, RateLimiter, RobotsCache, fetch_static
from .render import Renderer, RenderUnavailable
from .state import State
from .urlutil import normalize, slugify

log = logging.getLogger("site_crawler")

_FRONTMATTER = """---
title: {title}
source_url: {url}
fetched_at: {fetched_at}
content_hash: {content_hash}
depth: {depth}
render: {render}
---

"""


@dataclass
class CrawlSummary:
    fetched: int = 0
    skipped_unchanged: int = 0
    failed: int = 0
    rendered_js: int = 0
    discovered: int = 0


async def crawl(config: Config) -> CrawlSummary:
    config.output_dir.mkdir(parents=True, exist_ok=True)
    state = State(config.output_dir / "crawler-state.db")
    summary = CrawlSummary()
    try:
        if config.full:
            state.clear_all()
            log.info("--full：状态库已清空，全量重抓")
        if config.ignore_robots:
            log.warning("已按配置忽略 robots.txt（请确认获得目标站授权）")

        for seed in config.seed_urls:
            normalized = normalize(seed)
            if normalized is None:
                raise FetchError(f"种子 URL 非法: {seed}")
            if not config.url_in_scope(normalized):
                raise FetchError(f"种子 URL 不在范围内（检查 allowedHosts/pathPrefixes）: {seed}")
            state.enqueue(normalized, 0, None)

        seed_origin = _origin(config.seed_urls[0])
        limits = httpx.Limits(max_connections=16, max_keepalive_connections=8)
        async with httpx.AsyncClient(
                headers={"User-Agent": USER_AGENT,
                         "Accept": "text/html,application/xhtml+xml,text/plain;q=0.9"},
                follow_redirects=True, max_redirects=5, limits=limits) as client:
            robots = RobotsCache(client, config.ignore_robots)
            limiter = RateLimiter(config.request_interval_ms, config.per_host_concurrency)
            renderer: Renderer | None = None  # 懒启动，整轮复用同一浏览器

            async def ensure_renderer() -> Renderer:
                nonlocal renderer
                if renderer is None:
                    try:
                        candidate = Renderer(config)
                        await candidate.__aenter__()
                    except Exception as e:
                        raise RenderUnavailable(f"浏览器启动失败: {e}") from e
                    renderer = candidate
                    log.info("JS 渲染回退首次触发，Chromium 已启动")
                return renderer

            pages_done = 0
            while pages_done < config.max_pages:
                item = state.dequeue()
                if item is None:
                    break
                url, depth = item
                await _process_url(client, url, depth, config, state,
                                   robots, limiter, seed_origin,
                                   ensure_renderer=ensure_renderer,
                                   summary=summary)
                pages_done += 1
            if renderer is not None:
                await renderer.__aexit__(None, None, None)

            remaining = state.frontier_size()
            counts = state.counts()
            log.info("本轮结束：抓取 %d，未变化 %d，失败 %d，JS 渲染 %d，队列剩余 %d",
                     summary.fetched, summary.skipped_unchanged, summary.failed,
                     summary.rendered_js, remaining)
            if remaining and pages_done >= config.max_pages:
                log.info("已达本轮页数上限 %d，重跑同一命令继续（断点续跑）", config.max_pages)
            failures = state.failures()
            if failures:
                fail_file = config.output_dir / "failures.txt"
                fail_file.write_text(
                    "\n".join(f"{u}\t{r}" for u, r in failures), encoding="utf-8")
                log.info("失败清单已写 %s（%d 条）", fail_file, len(failures))
            log.info("累计状态：%s", counts)
    finally:
        state.close()
    return summary


async def _process_url(client, url, depth, config, state, robots, limiter,
                       seed_origin, ensure_renderer, summary) -> str | None:
    existing = state.page(url)
    if existing and existing.status == "FETCHED" and not config.full:
        # 非 full 模式下 frontier 里不会出现已抓页（入队时已过滤），双保险
        summary.skipped_unchanged += 1
        return "skipped"

    allowed, crawl_delay = await robots.allowed(url)
    if not allowed:
        state.record_failed(url, reason="robots.txt 禁止", depth=depth)
        summary.failed += 1
        log.warning("robots.txt 禁止: %s", url)
        return None
    host = urlsplit(url).hostname or ""
    if crawl_delay:
        limiter.set_crawl_delay(host, crawl_delay)

    sem = await limiter.acquire(host)
    try:
        result = await fetch_static(
            client, url, config,
            etag=existing.etag if existing else None,
            last_modified=existing.last_modified if existing else None,
            seed_origin=seed_origin)
    except FetchError as e:
        state.record_failed(url, reason=str(e), depth=depth)
        summary.failed += 1
        log.warning("抓取失败 %s: %s", url, e)
        return None
    finally:
        sem.release()

    if result.not_modified:
        state.record_skipped(url, render="static", depth=depth,
                             file=existing.file if existing else None)
        summary.skipped_unchanged += 1
        return "skipped"

    html, final_url, render_mode = result.html, result.url, "static"
    try:
        extracted = extract(html, final_url, config.content_selector)
    except Exception as e:
        state.record_failed(url, reason=f"正文提取异常: {type(e).__name__}: {e}", depth=depth)
        summary.failed += 1
        log.warning("正文提取异常 %s: %s", url, e)
        return None

    need_render = config.js_render != "never" and (
        config.force_render(url)
        or (config.js_render == "always")
        or (config.js_render == "auto" and extracted.text_len < config.min_text_chars))
    if need_render:
        try:
            renderer = await ensure_renderer()
            rendered = await renderer.render(final_url)
            html, final_url, render_mode = rendered.html, rendered.url, "js"
            try:
                extracted = extract(html, final_url, config.content_selector)
            except Exception as e:
                state.record_failed(url, reason=f"渲染后正文提取异常: {type(e).__name__}: {e}",
                                    depth=depth)
                summary.failed += 1
                log.warning("渲染后正文提取异常 %s: %s", url, e)
                return None
            summary.rendered_js += 1
            log.info("JS 渲染回退: %s (%dms)", url, rendered.render_ms)
        except RenderUnavailable as e:
            # 渲染不可用不产空文件：静态提取若也为空则记失败
            if extracted.text_len < config.min_text_chars:
                state.record_failed(url, reason=f"正文过低且渲染失败: {e}", depth=depth)
                summary.failed += 1
                log.warning("渲染回退失败 %s: %s", url, e)
                return None
            log.warning("渲染失败，保留静态提取结果 %s: %s", url, e)

    if not extracted.markdown.strip():
        state.record_failed(url, reason="页面无可提取正文", depth=depth)
        summary.failed += 1
        log.warning("无可提取正文: %s", url)
        return None

    content_hash = hashlib.sha256(extracted.markdown.encode("utf-8")).hexdigest()
    if existing and existing.content_hash == content_hash:
        state.record_skipped(url, render=render_mode, depth=depth, file=existing.file)
        summary.skipped_unchanged += 1
        _discover(state, extracted.links, final_url, depth, config, summary)
        return "skipped"

    file_rel = _write_page(config, url, extracted.markdown, extracted.title,
                           content_hash, depth, render_mode)
    state.record_fetched(url, etag=result.etag, last_modified=result.last_modified,
                         content_hash=content_hash, render=render_mode,
                         depth=depth, file=file_rel)
    summary.fetched += 1
    log.info("[%d] %s (%s, %d 字)", summary.fetched, url, render_mode, extracted.text_len)
    _discover(state, extracted.links, final_url, depth, config, summary)
    return "rendered" if render_mode == "js" else "fetched"


def _discover(state: State, links: list[str], from_url: str, depth: int,
              config: Config, summary: CrawlSummary) -> None:
    if depth >= config.max_depth:
        return
    for link in links:
        if not config.url_in_scope(link):
            continue
        if state.known(link):
            continue
        if state.enqueue(link, depth + 1, from_url):
            summary.discovered += 1


def _write_page(config: Config, url: str, markdown: str, title: str,
                content_hash: str, depth: int, render_mode: str) -> str:
    from datetime import datetime, timezone

    slug = slugify(url)
    short = hashlib.sha256(url.encode("utf-8")).hexdigest()[:8]
    rel = f"{slug}-{short}.md"
    fetched_at = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    safe_title = title.replace("\n", " ").replace('"', "'")
    body = _FRONTMATTER.format(title=safe_title, url=url, fetched_at=fetched_at,
                               content_hash=content_hash, depth=depth,
                               render=render_mode)
    (config.output_dir / rel).write_text(body + markdown + "\n", encoding="utf-8")
    return rel


def _origin(url: str) -> str:
    parts = urlsplit(url)
    port = f":{parts.port}" if parts.port else ""
    return f"{parts.scheme}://{parts.hostname}{port}"
