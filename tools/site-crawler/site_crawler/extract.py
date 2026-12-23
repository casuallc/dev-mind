"""正文提取与链接发现：readability 主体提取 → markdownify 转 MD；链接规范化后由调用方过滤范围。"""

from __future__ import annotations

import re
from dataclasses import dataclass

from lxml import html as lxml_html
from markdownify import markdownify as md
from readability import Document

from .urlutil import normalize


@dataclass
class Extracted:
    title: str
    markdown: str
    text_len: int            # 提取出的纯文本长度（低阈值判渲染回退用）
    links: list[str]         # 规范化后的绝对链接（未做范围过滤）


def extract(html_text: str, page_url: str, content_selector: str | None = None) -> Extracted:
    title = _title(html_text) or page_url
    main_html = _pick_main(html_text, page_url, content_selector)
    if not main_html:
        return Extracted(title=title, markdown="", text_len=0, links=discover_links(html_text, page_url))
    tree = lxml_html.fromstring(main_html)
    tree.make_links_absolute(page_url)  # 正文相对链接转绝对，下游可直接使用
    main_html = lxml_html.tostring(tree, encoding="unicode")
    text = " ".join(tree.text_content().split())
    markdown = md(main_html, heading_style="ATX", code_language_callback=_code_lang).strip()
    markdown = re.sub(r"\n{3,}", "\n\n", markdown)
    return Extracted(title=title, markdown=markdown, text_len=len(text),
                     links=discover_links(html_text, page_url))


# 常见文档站正文容器（Docusaurus/VitePress/GitBook/Sphinx/MkDocs 等），按序尝试取文本量最大者
_SEMANTIC_SELECTORS = [
    "article",
    ".theme-doc-markdown",          # Docusaurus
    "main .markdown",               # Docusaurus 内容块
    ".vp-doc", ".VPDoc",            # VitePress
    "[role=main] .content", "main .content",
    "main", "[role=main]",
    "#content", ".document", ".rst-content",  # Sphinx
    ".md-content",                  # MkDocs Material
]


def _pick_main(html_text: str, page_url: str, content_selector: str | None) -> str | None:
    if content_selector:
        return _by_selector(html_text, content_selector)
    candidates: list[tuple[int, str]] = []
    for selector in _SEMANTIC_SELECTORS:
        block = _by_selector(html_text, selector)
        if block:
            candidates.append((_text_len(block), block))
    readable = _by_readability(html_text, page_url)
    if readable:
        candidates.append((_text_len(readable), readable))
    if not candidates:
        return None
    # 取文本量最大的候选；readability 只在显著更优时才胜过语义容器（噪声比）
    candidates.sort(key=lambda c: c[0], reverse=True)
    return candidates[0][1]


def discover_links(html_text: str, page_url: str) -> list[str]:
    try:
        tree = lxml_html.fromstring(html_text)
    except Exception:
        return []
    tree.make_links_absolute(page_url)
    seen: set[str] = set()
    links: list[str] = []
    for el in tree.iter("a"):
        href = el.get("href")
        if not href:
            continue
        normalized = normalize(href)
        if normalized and normalized not in seen:
            seen.add(normalized)
            links.append(normalized)
    return links


def _by_readability(html_text: str, page_url: str) -> str | None:
    try:
        doc = Document(html_text, url=page_url)
        return doc.summary(html_partial=True)
    except Exception:
        return None


def _text_len(html_fragment: str) -> int:
    try:
        tree = lxml_html.fromstring(html_fragment)
        return len(" ".join(tree.text_content().split()))
    except Exception:
        return 0


def _by_selector(html_text: str, selector: str) -> str | None:
    try:
        tree = lxml_html.fromstring(html_text)
    except Exception:
        return None
    nodes = tree.cssselect(selector)
    if not nodes:
        return None
    return "".join(lxml_html.tostring(n, encoding="unicode") for n in nodes)


def _title(html_text: str) -> str | None:
    m = re.search(r"<title[^>]*>(.*?)</title>", html_text, re.IGNORECASE | re.DOTALL)
    if not m:
        return None
    title = re.sub(r"\s+", " ", m.group(1)).strip()
    # 常见「页面名 | 站点名」形态，保留全名（交给人工），但去掉纯分隔噪声
    return title or None


def _code_lang(el) -> str | None:
    """pre/code 的 class 里常见的 language-xxx 提取。

    markdownify 传的是 bs4 的 <pre> 元素（class 为 list），语言标注常在自身
    （language-xxx）或子级 <code> 上。
    """
    for node in [el, *el.find_all("code", limit=1)]:
        classes = node.get("class") or []
        if isinstance(classes, str):
            classes = classes.split()
        for cls in classes:
            if isinstance(cls, str):
                if cls.startswith("language-"):
                    return cls[len("language-"):]
                if cls.startswith("lang-"):
                    return cls[len("lang-"):]
                if cls.startswith("highlight-"):
                    return cls[len("highlight-"):]
    return None
