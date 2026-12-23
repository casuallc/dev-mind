# site-crawler — 网站爬取采集工具（CAP-125 M1）

把一个文档站「整站」爬成 Markdown 落盘：BFS 递归发现 → 静态抓取优先 → 正文提取（readability）→ JS 渲染回退（Playwright）→ 带 frontmatter 的 `.md` 落盘。SQLite 状态库支撑增量（ETag/内容哈希跳过）与断点续跑。产出可直接经平台「知识收集 → 上传文件」或 `dir/1` 目录采集导入知识库。

## 安装

```bash
cd tools/site-crawler
python -m venv .venv
. .venv/Scripts/activate          # Git Bash；PowerShell 用 .venv\Scripts\Activate.ps1
pip install -r requirements.txt
playwright install chromium       # 仅需 JS 渲染回退时；纯静态站点可跳过
```

## 使用

```bash
python -m site_crawler crawl --config crawler.example.json
# 覆盖项：--output-dir DIR --max-pages N --max-depth N --js-render auto|always|never --full --ignore-robots -v
```

- **增量/续跑**：状态库 `outputDir/crawler-state.db` 记录 ETag/Last-Modified/内容哈希与待抓队列；重跑同一命令自动跳过未变化页面、从未抓队列继续；`--full` 清库全量重抓。
- **失败清单**：`outputDir/failures.txt`（URL + 原因），修因后重跑即重试（失败页不挡增量）。
- **退出码**：0 全成功；1 有失败页；2 配置错误。

## 配置项（crawler.example.json）

| 键 | 默认 | 说明 |
|---|---|---|
| `seedUrls` | 必填 | 种子 URL 清单；每个都必须在范围内，否则拒绝运行 |
| `outputDir` | 必填 | 产出目录（相对配置文件所在目录解析；一次性产出建议放 `tmp/`，长期保留的知识素材放 `docs/knowledge/<主题>/sites/<站点>/`，两者均勿提交） |
| `allowedHosts` | 必填之一 | 主机白名单：精确主机或 `*.domain`；与 `pathPrefixes` 为与语义，两者全空拒绝运行（安全底线） |
| `pathPrefixes` | 必填之一 | 路径前缀白名单（如 `/docs`） |
| `includePatterns` / `excludePatterns` | 空 | URL 正则；exclude 优先 |
| `maxDepth` | 3 | BFS 深度 |
| `maxPages` | 500 | 单次运行页数上限（达上限后重跑续抓） |
| `perHostConcurrency` | 2 | per-host 并发（硬上限 4） |
| `requestIntervalMs` | 500 | per-host 最小请求间隔（硬下限 200ms；robots Crawl-delay 取更大者） |
| `timeoutSeconds` / `retries` | 30 / 3 | 超时；429/5xx 与网络错误指数退避重试，尊重 `Retry-After`，4xx 不重试 |
| `jsRender` | auto | `auto`=静态正文 <minTextChars 时渲染回退；`always` 全渲染；`never` 禁用 |
| `forceRenderPatterns` | 空 | 命中的 URL 强制走渲染 |
| `contentSelector` | 空 | CSS 选择器直取正文容器（跳过 readability，对付版式特殊站点） |
| `minTextChars` | 200 | auto 模式下触发渲染回退的正文阈值 |
| `ignoreRobots` | false | 忽略 robots.txt（默认遵守，忽略时输出警告；请确认已获授权） |
| `token` | 空 | Bearer Token，只发种子同源（防泄漏到重定向目标）；也可用环境变量注入后自行填入 |

## 产出格式

每页一个 `路径slug-8位哈希.md`：

```markdown
---
title: 页面标题
source_url: https://www.rabbitmq.com/docs/queues
fetched_at: 2026-12-23T08:00:00Z
content_hash: <sha256>
depth: 1
render: static
---

正文 Markdown（保留标题层级/代码块/表格）
```

## 安全与礼貌

- 范围必须显式收口（allowedHosts/pathPrefixes 全空拒绝运行）；渲染时白名单外资源一律拦截（防出界/防追踪），图片/媒体/字体恒拦截提速。
- 默认遵守 robots.txt（含 Crawl-delay）；UA 实名 `DevMind-SiteCrawler/1.0`。
- 单页正文上限 2MB；凭据不写日志不落产出。

## 后续（CAP-125 M2/M3）

平台侧 `site/1` 采集插件（统一网关 + frontier 游标）与渲染边车 HTTP 模式接入，见 [CAP-125](../../docs/capabilities/CAP-125-site-crawl-collection.md)。
