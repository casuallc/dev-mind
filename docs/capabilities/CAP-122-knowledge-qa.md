# CAP-122 知识问答与会话回流

> 能力 ID CAP-122 ｜ 分类 会话/知识 ｜ 状态 **M1 已交付（FR-01～05，2026-12-18）** ｜ 日期 2026-12-18
>
> 决策记录。
> - **定位**：CAP-119 的首个知识消费方（FR-21 `PublishedKnowledgeProvider` 的下游），在「知识收集」菜单下提供多轮知识问答；不是 CAP-107 统一 AI 助手（未实施），不接管平台操作，只回答知识问题。
> - **会话归属知识模块**：问答会话/消息落 `devmind-knowledge` 自有表（`knowledge_qa_session`/`knowledge_qa_message`），不复用 CAP-30 通用问答会话——通用问答无引用知识、无权限化检索注入，且知识模块不得反向依赖 chat 实现。
> - **多轮 = 服务端历史内联**：每轮把检索到的已发布知识 + 近期对话历史内联进一次 AI 调用（MODEL 直连或 RUNNER one-shot），不做跨轮 Runner 会话续接（one-shot 无状态，历史由服务端裁剪注入）。
> - **检索 = 分词多路召回**：FR-21 的 `searchPublished` 是单关键字 contains 语义，直接拿整句提问命中率过低；问答侧对问题做拉丁词 + CJK 二元组分词，逐路召回后按命中词数合并排序，权限逐命中实时校验不变（沿用 `PublishedKnowledgeProviderImpl`）。
> - **AI 双路由沿用 FR-13/17 口径**：默认 RUNNER（`OneShotAgentRunner`，194 现役路径），可切 MODEL（`ModelEndpointProvider` 默认 CHAT 端点）；Runner 未装配/超时即该条消息失败，不自动切回模型。
> - **回答异步化**：AI 调用 30~120s，同步 HTTP 会堵 Tomcat 线程且易被代理掐断；助手消息落 RUNNING 占位，虚拟线程执行，前端轮询状态，失败可重试。
> - **会话回流收集**：会话可一键「总结成文档」——AI 生成结构化 Markdown 文档草稿（可编辑），确认后经统一收集网关以手工来源提交为新资料（走 FR-01～05 解析/分析/审核发布全流程），不直写知识条目、不绕过审核。
> - **引用可追溯**：注入知识的清单随助手消息落库（`citations_json`），回答中的 [n] 标记解析为实际引用；前端引用标签点击跳条目详情。

## 1. 目的

让已发布的知识资产直接可问：贡献者与审核人在知识收集菜单内就能用自然语言多轮追问 RabbitMQ 等中间件的部署、运维、使用问题，回答带知识出处；问答中沉淀下来的新结论可总结成文档回流收集流程，形成「收集 → 分析 → 发布 → 问答 → 再收集」闭环。

**边界**：本能力不做工具调用/平台操作（CAP-107 范畴），不做向量检索（CAP-116 结论沿用），不承诺跨轮 Runner 会话续接；知识缺口只如实告知，不伪造出处。

**成功标准**：194 环境上以 RabbitMQ 官方资料（部署/运维/使用）完成「链接采集 → AI 分析 → 回流发布 → 问答命中引用 → 多轮追问 → 总结回流」全链路。

## 2. 功能需求

### M1 多轮问答与会话回流

- **FR-01 问答会话管理**。在「知识收集」菜单新增「问答」页签（权限节点 `admin.knowledge.tab.qa`）。用户可新建、列出、归档自己的问答会话（标题缺省取首条问题截断）；会话仅属主可见可操作，他人一律 404（含 ADMIN，问答内容按私人工作记录对待）。
- **FR-02 权限化知识检索注入**。每条用户消息落库后异步生成回答：先对问题分词（拉丁词 + CJK 二元组，去停用词），逐路调用 `PublishedKnowledgeProvider.searchPublished`（actor=会话属主，权限实时校验），按命中词数合并排序取 Top N（默认 5，可配）；命中知识的标题/结论/适用性摘要编号注入 prompt。零命中时 prompt 明确「知识库未覆盖」，模型须如实说明且不得伪造引用。
- **FR-03 多轮上下文与 AI 双路由**。prompt 组装 = 系统指令 + 编号知识块 + 近期对话历史（默认最近 10 条，超输入预算先丢最老历史再减知识条数，不截断知识正文）+ 当前问题。路由 `devmind.knowledge.qa.route`（RUNNER 默认 / MODEL）：RUNNER 走 `OneShotAgentRunner` 只读一次性会话（会话 ID 落消息）；MODEL 走默认 CHAT 端点 `OpenAiCompatToolChat` 纯文本调用（端点缺失/停用/mock 即失败）。回答中的 [n] 标记解析为引用，连同注入知识清单落 `citations_json`。
- **FR-04 异步执行与失败重试**。助手消息状态机 RUNNING → SUCCEEDED/FAILED；POST 消息立即返回占位，前端 3s 轮询。FAILED 消息记录错误原因并可 `POST .../messages/{id}/retry` 重新生成（重置为 RUNNING，保留原用户问题）。输入预算估算沿用 FR-13 CJK 感知粗估，超预算该条失败并提示缩小问题/减少历史。
- **FR-05 会话总结回流收集**。`POST /qa-sessions/{id}/summary` 异步生成文档草稿（标题 + Markdown 正文 + 建议双维分类），状态与草稿落会话（`summary_status`/`summary_draft_json`），前端抽屉可编辑；确认后 `POST /qa-sessions/{id}/collect` 经统一收集网关以手工来源提交为 MD 资料（`accessMode` 缺省 PRIVATE、提交身份=属主、来源字段记录会话 ID），返回资料/修订 ID 并回写会话 `collected_material_id`。collect 需 `admin.knowledge.action.contribute` 授权（服务层校验，无授权 403）；总结文档不直写知识条目，审核发布仍走 FR-05/15 口径。

## 3. 否决方案

| 方案 | 决策依据 |
|---|---|
| 复用 CAP-30 通用问答会话承载知识问答 | 通用问答无权限化知识注入与引用落库；知识模块反向依赖 chat 实现违反依赖规则（只许走 common SPI） |
| 跨轮 Runner 会话续接（resume） | one-shot 语义就是无状态；续接会把知识注入时序、权限变化（撤权后历史仍可见）搞复杂，服务端历史内联每轮实时检索更正确 |
| 整句提问直传 searchPublished | contains 语义下整句几乎必零命中；必须分词多路召回 |
| 总结文档直接生成知识条目/草稿 | 绕过解析/分析/审核链，证据与适用性无从核验；回流必须走统一收集网关 |
| 同步 HTTP 等 AI 返回 | 30~120s 调用堵 Tomcat 线程且易被中间层掐断；平台既有批量分析也是异步+轮询 |
| 引入向量/embedding 召回 | CAP-116 已论证本规模 DB 检索 + 完整阅读收益更高，不恢复向量链路 |

## 4. 架构与模块归属

```text
问答页签（features/knowledge QaView）
   │ POST /qa-sessions/{id}/messages
   ▼
KnowledgeQaService ── 分词多路召回 ──> PublishedKnowledgeProviderImpl（FR-21，权限实时）
   │ prompt（知识块+历史+问题）
   ├── RUNNER ──> OneShotAgentRunner（one-shot 只读，会话 ID 落库）
   └── MODEL  ──> ModelEndpointProvider 默认 CHAT 端点（OpenAiCompatToolChat）
   │ 引用解析 [n] + citations_json 落库
   ▼
总结成文档 ──> 统一收集网关（KnowledgeIngestService.submit，手工来源）
```

| 模块 | 职责 |
|---|---|
| `devmind-knowledge`（包 `com.devmind.knowledge.qa`） | 问答会话/消息实体与服务、分词检索、prompt 组装、双路由 AI 调用、总结与回流；复用本模块 `PublishedKnowledgeProviderImpl`、`KnowledgeIngestService`、`KnowledgeAuthorizationService` |
| `devmind-auth` | `MenuCatalog` 新增 `admin.knowledge.tab.qa` 页签节点；无新 action（QA 使用=登录+页签可见，回流=contribute 服务层收口） |
| `frontend/src/features/knowledge` | `components/QaView.tsx`（会话列表 + 消息流 + 输入 + 引用标签 + 总结抽屉），`KnowledgePage.tsx` 注册页签 |

**依赖规则**：不新增模块间依赖；AI 能力经 common SPI（`OneShotAgentRunner`/`ModelEndpointProvider`，`ObjectProvider` 探测，缺席即该路由失败不降级互切）。

## 5. 数据模型

| 逻辑表 | 主字段及约束 |
|---|---|
| `knowledge_qa_session` | `id` PK（`kqs_` 前缀）；`owner` 属主（索引）；`title`；`status`（ACTIVE/ARCHIVED）；`message_count`、`last_message_at`；`summary_status`（NONE/RUNNING/SUCCEEDED/FAILED）、`summary_draft_json`（CLOB）、`summary_error`；`collected_material_id`（可空）；创建/更新时间 |
| `knowledge_qa_message` | `id` PK（`kqm_` 前缀）；会话 FK（索引）+ `seq`（会话内递增，唯一 `(session_id, seq)`）；`role`（USER/ASSISTANT）；`content` CLOB；`status`（SUCCEEDED/RUNNING/FAILED，用户消息恒 SUCCEEDED）；`citations_json`（注入知识与引用标记，可空）；`ai_route`、`ai_session_id`、`ai_model`（可空）；`error`；创建/完成时间 |

- 新表随 `ddl-auto=update` 自动建；CLOB 按 `@Lob` + `@JdbcTypeCode(SqlTypes.LONGVARCHAR)` 红线。
- 会话/消息不软删：归档仅改状态；删除会话级联消息（M1 只交付归档，删除留 O1）。

## 6. API 概要

路径随知识命名空间 `/api/knowledge-ingest/qa-sessions`。全部要求登录态；属主校验在服务层（他人 404），不在 API 权限目录登记（同 FR-23 分析运行删除口径）；`/collect` 服务层校验 contribute 授权。

| 操作 | API |
|---|---|
| 新建会话 | `POST /qa-sessions`（body `title` 可空） |
| 我的会话列表 | `GET /qa-sessions`（含 ARCHIVED 过滤参数） |
| 会话详情（含消息） | `GET /qa-sessions/{id}` |
| 归档/恢复 | `POST /qa-sessions/{id}/archive`、`POST /qa-sessions/{id}/restore` |
| 发消息（异步回答） | `POST /qa-sessions/{id}/messages`（body `content`）→ 返回用户消息 + RUNNING 占位助手消息 |
| 失败重试 | `POST /qa-sessions/{id}/messages/{messageId}/retry`（仅 FAILED 助手消息） |
| 生成总结草稿（异步） | `POST /qa-sessions/{id}/summary` → 轮询详情取 `summaryStatus`/`summaryDraft` |
| 总结回流收集 | `POST /qa-sessions/{id}/collect`（body `title`/`contentMd`/`businessDomains`/`contentTypes`）→ 返回 `materialId`/`materialRevisionId` |

## 7. 安全

- **属主隔离**：会话与消息仅属主可见，他人（含 ADMIN）404；列表只返回本人会话。
- **权限化检索**：知识注入走 `PublishedKnowledgeProvider`（actor=属主），撤权即刻生效；注入清单与引用落库供审计追溯「当时看到了什么」。
- **AI 边界**：AI 仅获得该属主可读的已发布知识结论（证据指针不注入 prompt）；Runner 只读（plan）模式；提示词与材料不进普通日志；单消息输入预算与超时限制（默认 12000 tokens / 300s，可配）。
- **回流授权**：collect 服务层校验 `admin.knowledge.action.contribute`；提交以属主为身份、手工来源 PRIVATE 缺省，审核发布口径不变。
- **用量**：单会话消息数、单消息长度设上限（默认 200 条 / 4000 字），防刷与成本失控；归档会话禁发新消息（409）。

## 8. 里程碑

| 里程碑 | 范围 | 交付结果 |
|---|---|---|
| M1 | FR-01～05 | 问答页签 + 多轮会话 + 权限化检索注入 + 双路由回答 + 异步重试 + 总结回流（2026-12-18 交付） |
| M2（规划） | O1～O3 | 会话删除、回答流式输出、按主题订阅知识更新提醒 |

## 9. 验收标准

| 阶段 | 验收项 |
|---|---|
| M1 | 登记隔离回归用例 `knowledge-qa`（`python tests/e2e/run.py --suite regression --isolated`）：建会话发消息 → fake runner 回显回答落库且含注入知识标题；他人读会话 404；FAILED 重试恢复；总结草稿生成并可编辑后 collect 成资料（手工来源、MD、来源字段含会话 ID）；无 contribute 授权的用户 collect 403。 |
| M1（194 实测） | RabbitMQ 链接来源采集 → AI 分析 → 回流发布若干条目后：提问「RabbitMQ 集群如何搭建」命中已发布知识且回答带引用；多轮追问（「那镜像队列呢」）上下文连贯；总结成文档回流后在「资料」页签可见。 |

## 10. 风险与开放问题

| 编号 | 事项 | 处理口径 |
|---|---|---|
| R1 | 分词召回对长尾中文问句命中率有限 | 先按命中词数排序够用；实测不足时评估 Lucene/FTS（O5 沿用 CAP-119 口径），不上向量 |
| R2 | Runner one-shot 单轮 30~120s，体验偏慢 | 异步+轮询已是平台口径；MODEL 路由留给有可用 CHAT 端点的环境 |
| O1 | 会话删除（级联消息） | M2；M1 只归档 |
| O2 | 流式输出（WS 逐 token） | M2 评估；one-shot 协议当前只回最终 summary |
| O3 | 知识更新后主动提醒相关会话 | M2 评估订阅机制 |
| O4 | 多用户共享会话/转派 | 暂无需求；会话按私人工作记录对待 |
