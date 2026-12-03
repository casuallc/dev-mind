# CAP-117 知识库重建 · M1 知识管理底座

> 能力 ID：CAP-117 ｜ 分类：管理/底座 ｜ 状态：定稿未实施 ｜ 日期：2026-12-03
> 决策记录：
> - **按《企业AI知识库总体需求与设计方案 V1.1》重建**：完整文档为知识主体，**不做切分、不
>   做向量化**；AI 对话/工具层/全文检索后置（M2 起），M1 只交付知识管理底座。旧模块
>   （CAP-04→CAP-116 演进线）已于 2026-12-03 整体删除（eb6b8f93），本 CAP 是重建立项，
>   编号不复用已删除的 CAP-116；取舍依据见
>   [docs/design/CAP-116-knowledge-rebuild-analysis.md](../design/CAP-116-knowledge-rebuild-analysis.md)。
> - **原始文件复用 devmind-attachment**（否决自建 knowledge-files 目录）：附件字节落磁盘、
>   scope PRIVATE/SHARED 与「草稿私有→发布共享」天然映射，原文下载直接走
>   `/api/attachments/{id}/raw` 的既有可见性判定。
> - **解析异步挂 devmind-task**（否决同步 HTTP 线程解析）：Tika 解析大文件 10s 级；
>   `AsyncTaskHandler` SPI 现成（type=knowledge.parse），天然获得任务管理页可视性与重试。
> - **M1 不引 Lucene、不分块**（否决在底座期引入搜索引擎）：全文检索与 AI 阅读工具属 M2，
>   届时正文完整存库即可直接消费；列表页关键字过滤用 DB LIKE 足够管理场景。
> - **KnowledgeAccessGateway 为所有读的唯一入口**：M1 内置「状态过滤+草稿私有」轻量规则 +
>   审计 hook 预留（no-op），为 M2 工具层、M3 适用性过滤、M4 完整 L1/L2/L3 ACL 留单一扩展点。

## 1. 目的

为 200 人规模中间件技术公司重建内部知识库底座。要解决的问题：知识分散、重复排查、
多文档汇总困难、软件版本混用、无效知识引用。M1 先把「知识的容器」立起来——上传解析、
领域分类、实体与版本、修订与生命周期、关联关系、简化权限——让文档以**完整正文**形态
入库且可追溯，为 M2 的「AI 自主定位-阅读-综合」工具层铺路（切分向量被证明不准确，
正文必须整篇可用）。

## 2. 功能需求

### M1 知识管理底座

- **FR-01 模块骨架**：新 Maven 模块 devmind-knowledge（包 `com.devmind.knowledge`），
  依赖 common/auth/attachment/task；根 pom modules + devmind-app 装配。
- **FR-02 八大知识领域**：产品知识/研发知识/基础技术/实施交付/运维与故障/测试与质量/
  售前与投标/项目与行业，逻辑分类（非权限边界、非独立库），`DomainSeedRunner` 按 code
  幂等种子。
- **FR-03 知识实体与版本**：实体（PRODUCT/SOFTWARE/PROJECT，如 Kafka、自研产品线、
  客户项目）+ 实体版本（version_label 如 3.9.1，sort_key 归一化排序键为区间比较留口）。
- **FR-04 文档上传与解析**：Word/PDF/Excel/PPT/Markdown/txt 上传 → 原始文件存
  attachment（PRIVATE）→ 异步 Tika 解析为**完整 Markdown 正文**（不分块、不向量化），
  解析状态 PENDING/SUCCESS/FAILED 可见，失败可重新解析。
- **FR-05 文档修订**：修订号 seq 单调递增（展示标签 V1.0/V1.0→V1.1…），每个修订独立
  保留原文附件与解析正文；旧修订永可追溯下载；发布后新建修订使文档回到 DRAFT 重走审核。
- **FR-06 生命周期与审核**：DRAFT→PENDING_REVIEW→ACTIVE；ACTIVE↔DISABLED；任意→ARCHIVED
  （终态）；审核退回 PENDING_REVIEW→DRAFT。非法迁移拒绝。发布（→ACTIVE）时当前修订的
  原文附件 updateScope 为 SHARED。
- **FR-07 质量状态**：UNREVIEWED/VERIFIED/NEEDS_IMPROVEMENT/OUTDATED，独立于生命周期。
- **FR-08 适用性**：修订级适用模式 GENERAL（通用）/UNKNOWN（未知，**不等于通用**）/
  SPECIFIED（指定实体+版本集合）；关键适用信息人工确认，不凭空补全。
- **FR-09 关联关系**：SUPPLEMENT（补充）/SUPERSEDE（替代）/PARALLEL（并行方案）/DEPENDS
  （依赖）/CONFLICT（冲突），确认制（PROPOSED→CONFIRMED/REJECTED）；确认 SUPERSEDE 联动
  目标文档 quality_status=OUTDATED（不自动改生命周期，冲突仅提示待处理，不自动删旧知识）。
- **FR-10 简化权限**：DRAFT/PENDING_REVIEW 仅作者+ADMIN 可见；ACTIVE/DISABLED/ARCHIVED
  全员可见；未授权按 404 处理不暴露存在性。
- **FR-11 统一知识访问网关**：`KnowledgeAccessGateway` 是所有读（列表/详情/正文/原文
  下载）的唯一入口，Controller 不直查 repo；内置可见性规则 + `KnowledgeAccessAuditHook`
  （默认 no-op bean，M4 换真实现）。
- **FR-12 菜单与权限登记**：后台「知识库」独立菜单组（MenuCatalog 预留组名启用），
  tab=文档/实体与版本/关联关系；action=create/edit/review/manage-entity/manage-relation，
  ApiPermissionCatalog 写接口对应登记（启动校验编码存在性）。

## 3. 否决方案

| 方案 | 否决理由 |
|---|---|
| 自建 knowledge-files 文件目录存原文 | devmind-attachment 已提供磁盘存储+scope+到期清理+统一附件管理页，重复建设 |
| 同步 HTTP 线程内解析 | 大 PDF/PPT Tika 解析 10s 级会卡请求；devmind-task 现成且带重试与管理页 |
| M1 引入 Lucene/分块索引 | 设计文档明确首期不以向量 RAG 为核心、完整文档优先；检索是 M2 的消费方式，底座期只保证正文整篇可用 |
| 文档切分（chunk）+ 向量 embedding | 用户明确否决：切分向量不准确；旧线 CAP-44→116 已证该路线在本场景收益不抵成本 |
| M1 实现完整 L1/L2/L3 ACL | 200 人公司共享优先；M4 再做，Gateway 已留扩展点 |
| 引 Spring AI | 平台已有 common 工具 SPI + chat MODEL 执行体 + OpenAI 兼容客户端，第二套 agent 栈无必要（M2 决策） |

## 4. 架构与模块归属

```
devmind-knowledge（新模块，包 com.devmind.knowledge）
├── config/    KnowledgeProperties（devmind.knowledge.*）、DomainSeedRunner
├── model/     7 个实体（见第 5 节）
├── repo/      7 个 JpaRepository
├── ingest/    FileParser（Tika→完整 Markdown）、HtmlToMarkdown、FileParseException、
│              ParseTaskHandler（AsyncTaskHandler，type=knowledge.parse）
├── service/   KnowledgeDomainService、EntityService、DocumentService（上传/修订/状态机/
│              解析重试/适用性）、RelationService
├── gateway/   KnowledgeAccessGateway（接口）、DefaultKnowledgeAccessGateway、
│              KnowledgeAccessAuditHook（@FunctionalInterface，默认 no-op）
├── controller/ KnowledgeDomain/Entity/Document/RelationController
└── dto/       视图与请求 record
```

依赖树：devmind-knowledge → devmind-common（错误码/契约）、devmind-auth（IdentityService
当前用户/角色、菜单与 API 权限登记）、devmind-attachment（原文存储）、devmind-task
（解析异步化）。**禁反向依赖**；后续 M2 工具层经 common SPI 暴露给 chat/agent，不依赖
本模块实现。解析管线源码可从 git 历史 `eb6b8f93~1:devmind-knowledge/.../ingest/` 恢复
（裁掉 chunker 依赖）。

M2~M4 扩展点（本 CAP 只埋点不实现）：M2 知识工具层（search/outline/read_document 等）
消费 Gateway；M3 适用性过滤进 Gateway 查询规则；M4 完整 ACL 与审计进 Gateway + AuditHook。

## 5. 数据模型

表前缀 `kb_`，JPA ddl-auto 自动建表，列 snake_case，避 H2 保留字。`@Lob` 一律
`@JdbcTypeCode(SqlTypes.LONGVARCHAR)` + `@Column(length = 16_777_216)`。

| 表 | 关键列 | 约束/索引 |
|---|---|---|
| kb_domains | code(32) UK、name、sort_no、description | 种子 8 行按 code 幂等 |
| kb_entities | entity_type(PRODUCT/SOFTWARE/PROJECT)、name、code、description | UK(entity_type,name)；idx(entity_type) |
| kb_entity_versions | entity_id、version_label(64)、sort_key、description | UK(entity_id,version_label) |
| kb_documents | domain_id、title、summary、doc_type、status(DRAFT/PENDING_REVIEW/ACTIVE/DISABLED/ARCHIVED)、quality_status、author、current_revision_id、published_at | idx(domain_id)、idx(status)、idx(author) |
| kb_document_revisions | document_id、revision_seq、revision_label、content_markdown(LONGVARCHAR 完整正文)、source_attachment_id(32 hex)、source_file_name、source_sha256、parse_status、parse_error、applicability_mode(GENERAL/UNKNOWN/SPECIFIED)、change_note | UK(document_id,revision_seq) |
| kb_revision_applicability | revision_id、entity_id、version_id（null=该实体全版本） | 逻辑 UK，服务层查重兜底 |
| kb_document_relations | source_document_id、target_document_id、relation_type、status(PROPOSED/CONFIRMED/REJECTED)、note、proposed_by/confirmed_by | idx(src,status)、idx(tgt,status)；source≠target 服务层保证 |

存量库手工 ALTER：无（全新表）。

## 6. API 概要

前缀 `/api/knowledge`：

- `GET /domains` 领域列表
- `GET/POST /entities`、`GET/PUT/DELETE /entities/{id}`；`GET/POST /entities/{id}/versions`、`DELETE /entities/versions/{vid}`（写→manage-entity）
- `POST /documents` multipart 上传（file + domainId/title/summary/docType/applicability）（create）
- `GET /documents` 分页（domainId/entityId/status/keyword，服务端分页 size≤200，经 Gateway）
- `GET /documents/{id}` 详情含当前修订与适用性（Gateway）
- `GET /documents/{id}/revisions`、`GET /revisions/{rid}/content`（Markdown 正文）、`GET /revisions/{rid}/source`（原文下载，转 attachments raw）（Gateway）
- `POST /documents/{id}/revisions` 新修订（file 或 markdown + changeNote + applicability）（edit）
- `POST /documents/{id}/submit`（edit）、`POST /documents/{id}/review {approve,note}`（review）、`POST /documents/{id}/status {target}`（edit）
- `POST /documents/revisions/{rid}/reparse` 解析重试（edit）
- `GET /relations?documentId=`；`POST /relations`（全员可提议）、`POST /relations/{id}/confirm|reject`（manage-relation）
- 不提供 DELETE 文档端点（归档替代删除）

## 7. 安全

- 草稿可见性判定在服务端 Gateway，未授权 404 不暴露存在性（列表过滤在查询层完成）。
- 原文附件 scope 与文档生命周期联动（草稿 PRIVATE→发布 SHARED），下载走 attachments
  既有可见性判定。
- 写接口经 ApiPermissionCatalog 收紧（create/edit/review/manage-entity/manage-relation）。
- 文档内容视为不可信数据：解析产物不参与任何授权决策；Tika 解析受大小/类型白名单
  约束（upload.maxFileBytes=50MB、upload.maxParsedChars=2_000_000）。
- M4 补齐完整 ACL 前，敏感资料（报价/成本）不应入库——在 CAP 文档与 UI 上传页提示。

## 8. 里程碑

- **M1（本 CAP）**：FR-01~FR-12 全部——知识管理底座上线。
- **M2（后续独立 CAP）**：知识工具层（search/outline/read_section/read_document/
  save_knowledge_draft/analyze_documents_batch）+ chat MODEL 执行体工具调用。
- **M3（后续独立 CAP）**：适用性消费（检索/工具按实体+版本过滤，未知≠通用，禁混版本）。
- **M4（后续独立 CAP）**：完整 L1/L2/L3 ACL + 审计 + 衍生知识授权继承。

## 9. 验收标准

- JUnit：FileParserTest/HtmlToMarkdownTest（编码回退、docx/pdf fixtures、PARSE_EMPTY）、
  DocumentServiceTest（上传建修订、seq 递增、状态机全迁移矩阵含非法迁移）、
  RelationServiceTest（SUPERSEDE 联动 OUTDATED、重复提议查重）、GatewayVisibilityTest
  （DRAFT 仅作者+ADMIN、ACTIVE 全员、审计 hook 被调）、ApplicabilityTest。
- E2E：`tests/e2e/knowledge_m1_lifecycle.py`（catalog 登记 regression 套件）——admin+
  普通用户双 token→建实体/版本→上传 md 与 docx（断言解析成功+完整 Markdown 落库）→
  草稿对他人 404→提交审核→发布→他人可见→V1.1 修订后 V1.0 原文仍可下载→SUPERSEDE
  确认→目标 OUTDATED→停用/归档。
- 手工验收：上传 Word 得完整 Markdown 正文；修订历史逐版可追溯；B 用户看不到 A 的草稿；
  菜单组「知识库」在后台出现且权限按钮按角色显隐。
- `mvn -q test` 全量绿、`npx tsc -b` 绿。

## 10. 风险与开放问题

| # | 事项 | 口径 |
|---|---|---|
| R1 | 大文件解析时长与失败率（扫描件/复杂表格） | 缓解：异步+超时+重试+reparse；按实测补充解析能力 |
| R2 | 无全文检索时管理页定位文档靠标题/摘要 LIKE | 接受：M1 是管理底座，检索是 M2 范围 |
| O1 | PENDING_REVIEW 是否对全员可见 | 本版按草稿私有处理（仅作者+ADMIN+审核权限者），待实践反馈 |
| O2 | DISABLED 文档对普通用户可见性 | 本版可见（UI 灰态标记），待 M3/M4 随适用性消费再评估 |
| O3 | 敏感资料（报价/成本）入库边界 | M4 完整 ACL 前不入库，UI 提示；列入 M4 验收 |
