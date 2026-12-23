"""爬取配置：JSON 配置文件 + CLI 覆盖。范围规则是安全底线：主机与路径前缀全空拒绝运行。"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from pathlib import Path


class ConfigError(Exception):
    pass


@dataclass
class Config:
    seed_urls: list[str]
    output_dir: Path
    allowed_hosts: list[str] = field(default_factory=list)   # 精确主机或 *.domain
    path_prefixes: list[str] = field(default_factory=list)   # URL 路径前缀（与主机规则为与语义）
    include_patterns: list[str] = field(default_factory=list)  # 命中方收（空=不限）
    exclude_patterns: list[str] = field(default_factory=list)  # 命中即弃（优先于 include）
    max_depth: int = 3
    max_pages: int = 500
    per_host_concurrency: int = 2
    request_interval_ms: int = 500
    timeout_seconds: float = 30.0
    retries: int = 3
    js_render: str = "auto"                    # auto | always | never
    force_render_patterns: list[str] = field(default_factory=list)
    content_selector: str | None = None        # 指定 CSS 选择器时跳过 readability
    min_text_chars: int = 200
    ignore_robots: bool = False
    full: bool = False                          # 忽略状态库全量重抓
    token: str | None = None                    # Bearer Token（只发种子同源）

    # 硬上限（FR-05：配置不可放大）
    HARD_MAX_CONCURRENCY = 4
    HARD_MIN_INTERVAL_MS = 200

    def __post_init__(self) -> None:
        if not self.seed_urls:
            raise ConfigError("seedUrls 为空")
        if not self.allowed_hosts and not self.path_prefixes:
            raise ConfigError("allowedHosts 与 pathPrefixes 全空，拒绝运行（范围必须显式收口）")
        if self.js_render not in ("auto", "always", "never"):
            raise ConfigError(f"jsRender 非法: {self.js_render}")
        self.per_host_concurrency = max(1, min(self.per_host_concurrency, self.HARD_MAX_CONCURRENCY))
        self.request_interval_ms = max(self.request_interval_ms, self.HARD_MIN_INTERVAL_MS)
        self.max_depth = max(0, self.max_depth)
        self.max_pages = max(1, self.max_pages)
        self.output_dir = Path(self.output_dir)
        # 预编译正则，非法即报错
        for p in self.include_patterns + self.exclude_patterns + self.force_render_patterns:
            re.compile(p)

    @staticmethod
    def load(path: str | Path, overrides: dict) -> "Config":
        path = Path(path)
        raw = json.loads(path.read_text(encoding="utf-8"))
        merged = {**raw, **{k: v for k, v in overrides.items() if v is not None}}
        output_dir = Path(merged.get("outputDir", "output"))
        if not output_dir.is_absolute():
            output_dir = (path.parent / output_dir).resolve()  # 相对配置文件所在目录解析
        return Config(
            seed_urls=list(merged.get("seedUrls", [])),
            output_dir=output_dir,
            allowed_hosts=list(merged.get("allowedHosts", [])),
            path_prefixes=list(merged.get("pathPrefixes", [])),
            include_patterns=list(merged.get("includePatterns", [])),
            exclude_patterns=list(merged.get("excludePatterns", [])),
            max_depth=int(merged.get("maxDepth", 3)),
            max_pages=int(merged.get("maxPages", 500)),
            per_host_concurrency=int(merged.get("perHostConcurrency", 2)),
            request_interval_ms=int(merged.get("requestIntervalMs", 500)),
            timeout_seconds=float(merged.get("timeoutSeconds", 30)),
            retries=int(merged.get("retries", 3)),
            js_render=str(merged.get("jsRender", "auto")),
            force_render_patterns=list(merged.get("forceRenderPatterns", [])),
            content_selector=merged.get("contentSelector") or None,
            min_text_chars=int(merged.get("minTextChars", 200)),
            ignore_robots=bool(merged.get("ignoreRobots", False)),
            full=bool(merged.get("full", False)),
            token=merged.get("token") or None,
        )

    def host_allowed(self, host: str) -> bool:
        if not self.allowed_hosts:
            return True
        host = host.lower()
        for rule in self.allowed_hosts:
            rule = rule.lower().strip()
            if rule.startswith("*."):
                if host == rule[2:] or host.endswith(rule[1:]):
                    return True
            elif host == rule:
                return True
        return False

    def path_allowed(self, path: str) -> bool:
        if not self.path_prefixes:
            return True
        return any(path.startswith(p) for p in self.path_prefixes)

    def url_in_scope(self, url: str) -> bool:
        from .urlutil import split_url

        host, path = split_url(url)
        if host is None:
            return False
        if not self.host_allowed(host) or not self.path_allowed(path):
            return False
        if self.exclude_patterns and any(re.search(p, url) for p in self.exclude_patterns):
            return False
        if self.include_patterns and not any(re.search(p, url) for p in self.include_patterns):
            return False
        return True

    def force_render(self, url: str) -> bool:
        return self.js_render == "always" or any(
            re.search(p, url) for p in self.force_render_patterns
        )
