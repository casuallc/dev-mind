"""CLI 入口：python -m site_crawler crawl --config crawler.json [覆盖项...]"""

from __future__ import annotations

import argparse
import asyncio
import logging
import sys

from .config import Config, ConfigError
from .crawl import crawl


def main() -> int:
    parser = argparse.ArgumentParser(
        prog="site_crawler",
        description="CAP-125 网站爬取工具：递归抓取文档站 → Markdown 落盘（增量续跑 + JS 渲染回退）")
    sub = parser.add_subparsers(dest="command", required=True)
    crawl_cmd = sub.add_parser("crawl", help="执行爬取")
    crawl_cmd.add_argument("--config", required=True, help="JSON 配置文件路径")
    crawl_cmd.add_argument("--output-dir", help="覆盖配置中的 outputDir")
    crawl_cmd.add_argument("--max-pages", type=int, help="覆盖单次运行页数上限")
    crawl_cmd.add_argument("--max-depth", type=int, help="覆盖最大深度")
    crawl_cmd.add_argument("--js-render", choices=["auto", "always", "never"], help="覆盖渲染策略")
    crawl_cmd.add_argument("--full", action="store_true", default=None, help="清空状态全量重抓")
    crawl_cmd.add_argument("--ignore-robots", action="store_true", default=None,
                           help="忽略 robots.txt（需已获授权）")
    crawl_cmd.add_argument("-v", "--verbose", action="store_true", help="调试日志")
    args = parser.parse_args()

    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s %(levelname)s %(message)s", datefmt="%H:%M:%S")

    if args.command == "crawl":
        overrides = {
            "outputDir": args.output_dir,
            "maxPages": args.max_pages,
            "maxDepth": args.max_depth,
            "jsRender": args.js_render,
            "full": True if args.full else None,
            "ignoreRobots": True if args.ignore_robots else None,
        }
        try:
            config = Config.load(args.config, overrides)
        except (ConfigError, FileNotFoundError, ValueError) as e:
            print(f"配置错误: {e}", file=sys.stderr)
            return 2
        summary = asyncio.run(crawl(config))
        print(f"\n完成：抓取 {summary.fetched}，未变化 {summary.skipped_unchanged}，"
              f"失败 {summary.failed}，JS 渲染 {summary.rendered_js}，新发现 {summary.discovered}")
        return 1 if summary.failed else 0
    return 2


if __name__ == "__main__":
    sys.exit(main())
