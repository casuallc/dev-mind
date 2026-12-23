"""URL 规范化与范围工具：去 fragment/跟踪参数、query 键序归一、相对转绝对。"""

from __future__ import annotations

import posixpath
import re
from urllib.parse import parse_qsl, urlencode, urljoin, urlsplit, urlunsplit

_TRACKING_PARAMS = re.compile(r"^(utm_|fbclid$|gclid$|ref$|spm$|_ga$)", re.IGNORECASE)


def split_url(url: str) -> tuple[str | None, str]:
    try:
        parts = urlsplit(url)
    except ValueError:
        return None, ""
    if parts.scheme not in ("http", "https") or not parts.hostname:
        return None, ""
    return parts.hostname.lower(), parts.path or "/"


def normalize(url: str, base: str | None = None) -> str | None:
    """规范化链接；非法/非 http(s) 返回 None。"""
    if base is not None:
        url = urljoin(base, url)
    try:
        parts = urlsplit(url.strip())
    except ValueError:
        return None
    if parts.scheme not in ("http", "https") or not parts.hostname:
        return None
    # 路径归一：解析 . / ..，折叠重复斜杠，去尾斜杠（根路径保留 /）
    path = posixpath.normpath(parts.path or "/")
    if not path.startswith("/"):
        path = "/" + path
    if parts.path.endswith("/") and path != "/":
        path += "/"
    # query：丢跟踪参数，按键序归一
    query_pairs = [
        (k, v) for k, v in parse_qsl(parts.query, keep_blank_values=True)
        if not _TRACKING_PARAMS.match(k)
    ]
    query = urlencode(sorted(query_pairs))
    host = parts.hostname.lower()
    port = parts.port
    netloc = host if port in (None, 80, 443) and (port is None or
            (parts.scheme == "http" and port == 80) or
            (parts.scheme == "https" and port == 443)) else f"{host}:{port}"
    return urlunsplit((parts.scheme, netloc, path, query, ""))


def slugify(url: str, max_len: int = 120) -> str:
    """URL → 文件名 slug（另由调用方拼短哈希防碰撞）。"""
    parts = urlsplit(url)
    raw = (parts.path or "/").strip("/") or "index"
    slug = re.sub(r"[^A-Za-z0-9一-鿿._-]+", "-", raw).strip("-.")
    if not slug:
        slug = "index"
    if len(slug) > max_len:
        slug = slug[:max_len].rstrip("-.")
    if slug.endswith(".html") or slug.endswith(".htm"):
        slug = slug.rsplit(".", 1)[0]
    return slug
