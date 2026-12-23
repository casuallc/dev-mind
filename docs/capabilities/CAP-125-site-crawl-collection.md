# CAP-125 网站爬取采集（站点爬取与本地落盘）

> 能力 ID：CAP-125 ｜ 分类：知识/工具 ｜ 状态：**部分交付（M1 FR-01～05 已交付，2026-12-23）** ｜ 日期：2026-12-23
>
> 决策记录。
> - **M1 交付（2026-12-23）**：`tools/site-crawler/` CLI 落地 FR-01～05——BFS 递归（深度/页数/并发/间隔可控且有硬上限）、语义容器（Docusaurus/VitePress/Sphinx/MkDocs 等）+ readability 双路正文提取取文本量最大者、Playwright Chromium 渲染回退（auto/always/never + forceRenderPatterns + contentSelector 直取）、SQLite 状态库增量续跑（ETag/Last-Modified/内容哈希跳过、失败清单可重试、--full 全量）、robots.txt 遵守与 Retry-After/指数退避。冒烟：rabbitmq.com 文档区 12 页 0 失败（正文 512~29957 字，静态可取零渲染），正文相对链接已转绝对、代码块语言标注保留。实测教训：markdownify 回调拿的是 bs4 的 `<pre>`（class 为 list、语言标注在子级 `<code>`）；`networkidle` 在有长连接页面恒超时，渲染等待改 domcontentloaded+1.5s settle。
> - **立项背景**：CAP-119 M4 FR-20 的 `link/1` 链接采集插件只支持固定链接清单（手工逐条贴 URL），无法「给一个文档站入口，自动把整站内容收下来」。MQ 等技术资料收集中，官方文档站（rabbitmq.com、kafka.apache.org、pulsar.apache.org 等）动辄数百页，手工贴链接不可行。
> - **双轨交付（用户 2026-12-23 拍板）**：先做**独立命令行工具**（`tools/site-crawler/`）验证抓取效果并立即服务 MQ 资料收集；再沉淀为**平台采集插件 `site/1`**（复用 CAP-119 来源实例/游标/凭据/网关全套语义），JS 渲染经渲染边车接入平台。
> - **JS 渲染必须支持（用户 2026-12-23 拍板）**：部分目标站点（云厂商文档等）为 JS 渲染页面，静态抓取拿不到正文。CLI 工具用 Playwright（Chromium）渲染回退；平台侧不内嵌浏览器（见否决方案），走独立渲染边车。
> - **落点仍是知识收集链路**：平台插件抓取的页面一律经统一接收网关登记为**资料修订**（每页一份资料），后续走 CAP-119 的分析链→审核发布；绝不绕过网关直写知识条目。CLI 工具落盘为带 frontmatter 的 Markdown，可经「收集知识 → 上传文件」或目录采集插件（`dir/1`）导入平台。

## 1. 目的

让「把整个技术文档站收进知识库」成为一键操作：

- **CLI 工具**：给出种子 URL 与范围规则，递归发现站内页面，抓正文转 Markdown 落本地目录，支持 JS 渲染、增量续跑与礼貌抓取；产出可直接批量导入平台知识库。
- **平台插件 `site/1`**：在知识收集的来源实例里配置种子 URL 与范围规则，递归爬取站点，每页经统一网关登记为资料修订，支持条件请求增量更新、逐项失败重试，后续走既有分析链与审核发布。

**边界**：本能力不做通用搜索引擎，不做全互联网爬取；范围被严格限定在管理员显式配置的站点范围内。不处理登录态复杂的站点（表单登录/OAuth 流程），仅支持 Bearer Token 级别的凭据。不做页面去重以外的内容理解（那属于 CAP-119 分析链）。

**成功标准**：对 rabbitmq.com、kafka.apache.org 等静态文档站与至少一个 JS 渲染站点，CLI 工具能完整爬取、正文提取质量可读、重跑增量不重复；平台 `site/1` 插件对同一站点完成一轮采集，页面成为可检索的资料修订，重跑经 ETag/内容哈希只产生真实变化的新修订。

## 2. 功能需求

### M1 独立命令行工具（tools/site-crawler）

- **FR-01 递归爬取管线**。配置种子 URL 清单与范围规则（allowedHosts 主机清单 + pathPrefixes 路径前缀，两者为与语义），BFS 递归发现范围内链接；可控参数：最大深度（默认 3）、单次运行页数上限（默认 500）、per-host 并发（默认 2）、请求间隔（默认 500ms）、超时、重试次数（指数退避，429/5xx 重试，4xx 不重试）。链接规范化：去 fragment、去跟踪参数（utm_* 等）、尾斜杠归一、query 键序归一。User-Agent 标识 `DevMind-SiteCrawler/<version>`。
- **FR-02 正文提取与 Markdown 转换**。readability 类算法提取主体正文（剔除导航/页脚/侧栏），保留标题层级、代码块、表格与站内链接（相对链接转绝对）；转 Markdown 落盘，文件名由 URL 路径 slug 化 + 短哈希防碰撞；每篇带 frontmatter：`title`、`source_url`、`fetched_at`、`content_hash`（SHA-256）、`depth`、`render`（static/js）。空正文（提取失败）记入失败清单不产文件。
- **FR-03 JS 渲染回退**。静态抓取后正文提取失败或正文低于阈值（默认 <200 字符）且配置允许时，用 Playwright（Chromium）渲染重取；也可按 URL 规则强制渲染（`forceRenderPatterns`）。渲染时经请求拦截只允许白名单主机资源加载（禁图片/媒体/字体下载提速），渲染超时与并发独立于静态抓取（默认并发 1、超时 30s）。
- **FR-04 增量与断点续跑**。状态库（SQLite）记录每个 URL 的 ETag/Last-Modified/内容哈希/状态/失败原因；重跑时静态请求带 `If-None-Match`/`If-Modified-Since`，304 或未变化直接跳过不落盘；中断后重跑从状态库恢复，不重复抓取已完成页面。`--full` 强制全量重抓。
- **FR-05 礼貌抓取与 robots.txt**。默认遵守 robots.txt（含 `Crawl-delay`），`--ignore-robots` 可关闭并输出警告；同一 host 限速与并发上限不可被配置放大到超过硬上限（并发 ≤4、间隔 ≥200ms）；尊重 `Retry-After`。

### M2 平台采集插件 site/1（静态递归）

- **FR-06 site/1 站点爬取插件**。实现 `KnowledgeCollectionPlugin` SPI，配置项：种子 URL 清单、allowedHosts、pathPrefixes、最大深度、单次运行页数上限（沿用平台钳制 ≤500）、请求间隔、超时、Bearer Token 凭据（SECRET）、robots.txt 开关。运行语义：一次运行从种子出发 BFS，页数达上限即 `hasMore=true`，游标 = 序列化的待抓队列（frontier）+ 已见 URL 集合哈希，下次运行续抓；整站抓完游标记完成态，此后重跑为全站条件请求重扫（`rescanOnNewRun`，ETag/内容哈希只产真实变化的新修订，复用 FR-08 判重）。每页 = 一份资料（原记录 ID = 规范化 URL），HTML→MD 复用 CAP-119 的 `HtmlToMarkdown`；重定向逐跳复验 allowedHosts、Token 只发同源（复用 `link/1` 安全口径）。单页失败记 preFailure 逐项可重试，不拖垮整轮运行。连接测试抓首个种子页并报告发现链接数；范围预览列种子页可达的站内链接（不实际递归）。

### M3 平台 JS 渲染接入（渲染边车）

- **FR-07 渲染边车与静态回退**。`tools/site-crawler` 增加 HTTP 服务模式（渲染边车：`POST /render {url}` → 渲染后 HTML），可独立部署；`site/1` 插件新增配置 `renderServiceUrl`（可空）：配置后静态抓取正文提取失败/低于阈值的页面改走边车渲染；边车不可达/超时按该页失败处理（逐项重试），不静默退化为空内容。边车请求同样受 allowedHosts 约束（服务端先把关再转发），渲染并发与超时独立配置。

## 3. 否决方案

| 方案 | 决策依据 |
|---|---|
| 在 `link/1` 上加递归开关 | 两者配置语义冲突（固定清单 vs 种子+范围发现）、游标语义不同（清单下标 vs frontier 序列化）；硬合并会让一个插件承担两套心智模型，新增独立插件 `site/1` 更清晰 |
| 引入 Scrapy/专业爬虫框架 | 依赖重（Twisted 全家桶）、概念远超需求（pipeline/middleware/spider 体系）；需求是「有界文档站爬取」，自旋 BFS 几百行可维护性更好 |
| 平台内嵌 Playwright-Java 做 JS 渲染 | Chromium 二进制 ~300MB 进 dist 不可接受，且浏览器进程生命周期与 Spring 应用耦合（崩溃/泄漏风险）；渲染拆为独立边车，平台只发 HTTP |
| CLI 工具直写平台数据库或调用内部接口 | 工具与平台解耦（可离线跑、可在他机跑）；落盘 Markdown 经既有「上传文件」或 `dir/1` 目录采集导入，复用网关的判重与权限 |
| 爬取结果绕过网关直写知识条目 | 违反 CAP-119「一切经统一接收网关」；资料→分析→审核发布链路不可旁路 |
| 默认无视 robots.txt | 对外抓取的基本礼貌与合规底线；确有授权场景由管理员显式关闭并留痕 |
| 正文不做主体提取、整页 HTML 转 MD | 导航/页脚噪声会淹没正文，分析链与问答召回质量直接受损；readability 提取是质量底线 |

## 4. 架构与模块归属

```text
M1 CLI： 种子 URL → BFS 队列 ──静态抓取──┐
                            │            ├─ 正文提取 → Markdown + frontmatter → 落盘目录
                            └─渲染回退───┘        （可经上传/dir/1 导入平台）
                                    ↑
                          Playwright Chromium（同进程池）

M2/M3 平台： 来源实例(site/1) → BFS 发现 ──静态抓取（复用 link/1 HTTP 栈）──→ 统一接收网关 → 资料修订
                                    │                                          │
                              渲染边车(可选 FR-07)                      分析链 → 审核发布
```

| 位置 | 职责 |
|---|---|
| `tools/site-crawler/`（新，Python 3.11+，仓库内提交） | CLI 爬取 + 渲染边车两种运行模式；依赖：httpx、readability-lxml、markdownify、playwright（可选 extra）、SQLite（标准库 sqlite3）。产出默认写 `tmp/` 下目录 |
| `devmind-knowledge` | 新增 `SiteCrawlPlugin`（`plugin/site/`），复用 `HtmlToMarkdown`、`EgressHostMatcher`、`SecretCipher` 与来源运行/游标/逐项失败语义；不改网关与资料模型 |
| 前端 | 复用 CAP-120 来源实例配置界面（config-schema 驱动表单），无新页面；来源新建向导的插件选择自然多出 `site/1` |

**依赖规则**：`tools/site-crawler` 与平台零编译/运行时耦合（纯本地工具）；`site/1` 插件只依赖 knowledge 模块既有设施，不新增模块间依赖。渲染边车与平台间是配置化的 HTTP 调用（`renderServiceUrl`），缺席不影响静态抓取。

## 5. 数据模型

- **平台侧无新表**：复用 `knowledge_source_instance`（配置 JSON 携带范围/深度/间隔等）、`knowledge_source_run`（逐项结果）、`knowledge_material`/`knowledge_material_revision`（每页一份资料，源修订号 = 强 ETag，无 ETag 时走内容摘要判重）。游标为 frontier 序列化，受现有游标列长度约束——frontier 超上限时按深度截断并在运行记录中注明（被截断 URL 下轮从种子重新发现，幂等键防重复修订）。
- **CLI 侧**：SQLite 状态库 `crawler-state.db`（`pages(url PK, etag, last_modified, content_hash, status, fail_reason, fetched_at)` + `frontier(url, depth, discovered_from)`），与产出目录同级，可删库全量重来。

## 6. API 概要

- **平台**：复用 `/api/knowledge-ingest` 现有来源端点——`GET /plugins/site/config-schema`（插件注册后自动出现）、`POST /sources`（创建 site 实例）、`POST /sources/{id}/test` / `preview` / `runs`。无新增 REST 端点。
- **渲染边车**：`POST /render`，body `{"url": "..."}`，响应 `{"html": "...", "finalUrl": "...", "renderMs": n}`；`GET /health`。仅监听内网/本机，不做公网暴露（见 §7）。

## 7. 安全

- **范围收口（防 SSRF/越界）**：CLI 与平台插件都必须显式配置范围（allowedHosts 和/或 pathPrefixes，两者全空拒绝运行）；平台侧重定向逐跳复验主机清单、Bearer Token 只发同源（沿用 `link/1` 口径）；渲染边车转发的 URL 由服务端先过白名单再下发，浏览器内请求拦截禁出白名单。
- **凭据**：平台侧 Bearer Token 走 `SecretCipher`（domain `knowledge-source`）密文落库、日志脱敏；CLI 侧凭据从环境变量/配置文件读取，禁写进产出文件与日志。
- **渲染沙箱**：Playwright 以独立进程池运行，禁加载白名单外资源（图片/媒体/字体一律拦截），渲染超时强杀；边车只绑定内网地址，平台侧配 `renderServiceUrl` 即视为授权。
- **礼貌与合规**：默认遵守 robots.txt；UA 实名标识；per-host 并发/间隔有不可逾越的硬上限；Retry-After 优先于本地退避。
- **资源限额**：单页正文上限沿用 2MB；单次运行页数上限平台钳制 ≤500、CLI 默认 500；渲染并发默认 1。

## 8. 里程碑

| 里程碑 | 范围 | 交付结果 |
|---|---|---|
| M1 | FR-01～05 | `tools/site-crawler/` CLI：静态+JS 渲染、正文提取、增量续跑、robots 礼貌抓取；对 rabbitmq.com、kafka.apache.org 与一个 JS 渲染站点实测出可读 Markdown 全集 |
| M2 | FR-06 | 平台 `site/1` 插件：递归发现、frontier 游标续抓、条件请求增量、逐项失败重试、测试连接/范围预览；登记 E2E 用例 `knowledge-site-collect` |
| M3 | FR-07 | 渲染边车 HTTP 模式 + `site/1` 的 `renderServiceUrl` 回退接入；边车不可用按页失败可重试 |

每个里程碑交付后在同一提交回写本 CAP 头部状态、`docs/capabilities/README.md` 与 `docs/design/system-overview.md`。

## 9. 验收标准

| 阶段 | 验收项 |
|---|---|
| M1 | 对 rabbitmq.com 文档区全量爬取：页面数符合预期量级、随机抽 10 篇正文无导航/页脚噪声、代码块与表格保留；重跑全部跳过（增量）不产生新文件；中断续跑不重复抓取；JS 渲染站点静态抓空后渲染回退产出正文。robots.txt 禁止路径不被抓取，`--ignore-robots` 有警告输出 |
| M2 | 平台创建 `site/1` 来源实例指向测试站点（E2E 用 mock 站）：一轮运行发现全部范围内页面并登记资料修订，范围外链接不入库；页数上限截断后下次运行续抓不重复；整站完成后重跑仅变化页面产新修订（ETag/内容哈希）；单页 404 记逐项失败可重试；连接测试与范围预览可用。登记用例 `knowledge-site-collect`（`python tests/e2e/run.py --suite regression --isolated`） |
| M3 | 配置 `renderServiceUrl` 后，JS 渲染页面经边车取得正文并登记；边车停用时对应页面逐项失败（含原因）、重试可恢复，静态可取的页面不受影响 |

## 10. 风险与开放问题

| 编号 | 事项 | 处理口径 |
|---|---|---|
| R1 | readability 类提取对某些站点版式失效（正文残缺或误提侧栏） | 失败页进失败清单/低正文阈值告警；配置支持按 URL 规则强制渲染或指定 CSS 选择器（`contentSelector`，M1 即留口） |
| R2 | 动态站点的无限 URL 空间（日历/分页参数组合爆炸） | 深度+页数双上限兜底；链接规范化去跟踪参数；`includePatterns`/`excludePatterns` 由管理员收口 |
| R3 | Playwright 浏览器环境部署成本（CLI 机与边车机都要装 Chromium） | 安装步骤写入工具 README（`playwright install chromium`）；静态可取的站点不触发渲染，多数官方文档站零渲染可跑 |
| R4 | frontier 序列化超游标列长度 | 截断策略 + 运行记录注明；截断 URL 下轮重新发现，幂等键兜底不产重复修订 |
| R5 | 抓取触发目标站风控（403/验证码） | 限速/UA/Retry-After 遵守；连续 403 降级为整轮失败并写明原因，不静默空跑 |
| O1 | 站点内搜索接口/翻页 API 型内容（列表数据在 API 里） | 不在本能力范围；此类内容走 `link/1` 手工清单或后续 API 采集插件立项 |
| O2 | 登录态站点（Cookie/表单登录） | 首版仅 Bearer Token；Cookie 注入（`cookieHeader` 配置，SECRET 承载）按实际需求再立项 |
| O3 | 图片与附件型内容（架构图/PDF 附件链接） | 首版只收正文文本，图片不进产出；PDF 链接是否随抓按 M1 实测再定（可复用 FR-02 附件托管链路） |
| O4 | sitemap.xml 加速发现 | 首版以 BFS 为准；sitemap 作为发现加速（存在时优先并入 frontier）列入 M2 增强，不阻塞 |
