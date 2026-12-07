# 知识库重做方案（去向量化 + 按《企业AI知识库总体需求与设计方案》收敛）

> 2026-12-02 ｜ 输入：《企业AI知识库总体需求与设计方案 V1.0》（2026-12-02 内部评审稿，
> 下称「方案文档」）＋ 当前实现（devmind-knowledge，CAP-04/44/45/84/85/86/92/94 演进结果）
> 性质：CAP-116 的现状盘点与方案分析附件（调研视角，记录取舍依据）；正式能力需求与决策
> 以 [CAP-116](../capabilities/CAP-116-knowledge-rebuild.md) 为准。
> 进展：**M1 去向量瘦身已交付（2026-12-02）**——本文 §1「向量链路现状」清单中的代码均已
> 删除或停写（embedding 整包、Lucene `vec_*` 与 RRF、维度血缘、EMBEDDING 端点、embedding-mock），
> 检索收敛为单路 BM25，Lucene schema 已升 v4。清单保留作拆除范围的核对留痕。
> **2026-12-07 状态**：`devmind-knowledge` 模块已整体删除（de3b8ea6），本文「保留现有资产」的
> 实施前提不再成立；重建立项与正式需求改由 [CAP-119](../capabilities/CAP-119-knowledge-collection-analysis.md)
> 承载，本文保留为取舍依据（去向量、文档优先、适用性优先、AI 自主阅读）。

---

## 0. 结论（先说判断）

1. **「去掉向量」方向成立，且有双重依据**：
   - 方案文档的建设原则明确「轻量可扩展：复用 Java 后端；**首期不依赖向量库或复杂知识图谱**」，检索选型写明「数据库查询或 Lucene」。
   - 当前实现里 **BM25 是恒跑主通道，向量只是可选副通道**（`KnowledgeSearchService.java:83-85` 无条件跑 BM25，`:89-111` 向量失败只 warn 不降级整体）。向量链路带来的配置、维度血缘、降级状态机、索引体积等成本，在小规模中文技术文档场景下边际收益很低。
2. **重做不是推倒重来**：摄入管线（Tika 解析→Markdown、结构化分块、版本管理）、Lucene 索引底座、chat 知识会话、场景绑定注入、飞书/Git 同步、治理报告都是可用资产，保留。**真正要重做的是两件事：去向量（瘦身），以及把消费侧从「塞 chunk 片段」升级为方案文档第 7 章要求的「AI 自主定位-阅读-综合」工具型知识库。**
3. 方案文档与当前实现的最大差距不在检索，而在：**适用性模型（实体/版本/环境）缺失** 和 **文档优先的工具层缺失**（AI 只能拿到检索片段，不能读目录、读章节、读全文）。这两点才是「效果不好」的深层原因——向量只是替罪羊，把片段塞给模型却没有阅读整篇的能力，才是答案质量差的主因。

---

## 1. 现状盘点：方案文档要求 vs 当前实现

| 方案文档要求 | 当前实现 | 差距判定 |
|---|---|---|
| 首期不依赖向量库；检索=数据库或 Lucene | Lucene BM25 + 向量 kNN 双路 RRF 融合 | **冲突，需收敛** |
| 对话优先（多轮、自主查找阅读、引用来源） | chat 知识会话（多库绑定、每轮检索注入 `<knowledge-context>`、`[S#]` 引用快照）已有 | 方向一致，但只有「片段注入」，无自主阅读 |
| 文档优先（原文是依据，摘要索引用于发现） | 摄入解析为 Markdown + 结构化分块（带 heading_path/offset），但消费侧只返回 chunk 片段 | **缺「读目录/读章节/读全文」工具** |
| 适用性优先（先定版本/环境/项目，再分析；未知≠通用；禁混版本步骤） | 条目只有 `doc_type` 四类 + tags + 有效期；**无实体/软件版本/适用条件模型** | **核心缺失** |
| 知识工具层（实体/版本查询、文档搜索、目录/正文阅读、批量分析、草稿录入） | agent 工具只有 `search_knowledge` 一个（KnowledgeTools.java:40-125） | **缺 5 类工具** |
| 全量/批量分析由 Java 定清单、分批提取、汇总并记录成功/失败/跳过 | devmind-task 任务底座已有（摄入/重建任务在用），无知识批量分析任务 | 可复用底座新建 |
| 共享层级：公司共享/授权共享/严格受限；衍生知识继承来源交集+最高敏感级 | CAP-94 后库已去 scope 化、显式绑定消费；**无共享层级与库级 ACL**（CAP-84 R8 已承认） | **缺失，团队铺开前必须补** |
| 贡献流：解析→AI 提取摘要/实体/版本→查重→人工确认→发布→索引 | enrich（CHAT 端点补分类/摘要/标签）+ SimHash 查重 + 提案 inbox 已有雏形 | 扩展 enrich 提取字段即可 |
| 生命周期/版本/冲突管理 | 有效期、复核、版本保留 20 版已有；**无替代/冲突关系与人工确认替代** | 部分缺失 |
| 权限：未授权内容不得进模型上下文、不暴露存在 | 检索按显式 kbIds + active/有效期过滤；无用户级授权 | 依赖 M4 |
| 评测（正确率/覆盖率/错误版本引用率/权限泄漏/Token 消耗） | `tests/knowledge_eval/`（Recall@K/MRR/引用准确率/拒答率）已有 | 保留并扩充「错误版本引用率」用例 |

### 向量链路现状（去向量要拆的全部家当）

- **索引**：`LuceneKnowledgeSearchIndex` 写/读 `vec_<dim>` KnnFloatVectorField（`:224-228` 写、`:326-343` 读、`:527-529` 维度命名、`SCHEMA_VERSION="3"`）。
- **检索**：`KnowledgeSearchService.fusedChunks` 按 `kb.modelEndpointId` 分组 embed 查询向量 → RRF 融合；降级理由 `NO_EMBEDDING/DIMENSION_MISMATCH/INDEX_EMPTY`。
- **摄入**：唯一 embed 调用点 `KnowledgeIndexService.indexEntry`（`:80-101`），失败降级 `index_status=disabled`；`KnowledgeIndexWriter` 写索引血缘 `indexedEndpointId/indexedModel/indexedDimensions`。
- **模型**：`knowledge_bases.model_endpoint_id`、`KnowledgeRetriever.vectorAvailable()`、`Detailed.vector`。
- **前端**：库设置「向量端点」下拉、检索页「BM25+向量 / BM25」标题与降级 Alert、索引状态筛选「未配置向量端点」、失配重建入口等（见调研报告第 9 节清单）。
- **跨模块**：devmind-model 的 EMBEDDING 端点类型 + `EmbeddingSeedProperties`（绑定 `devmind.knowledge.embedding.*` 做 CAP-48 首启迁移）；common 的 `OpenAiCompatEmbeddings`；tests 的 `embedding-mock.py`。
- **收口点**：知识侧对 embedding 的全部依赖经由 `EmbeddingResolver` 接口，生产消费点只有 5 个类（KnowledgeSearchService、KnowledgeRetrieverImpl、KnowledgeIndexService、KnowledgeIndexWriter、KnowledgeBaseService）——**切口干净，可一次性拆除**。

---

## 2. 方案总览

```
M1 去向量瘦身（检索收敛纯 BM25）            —— 解决「太重」
M2 知识工具层（AI 自主定位/阅读/批量分析/草稿） —— 解决「效果不好」的主因，对齐文档第7章
M3 适用性模型（实体/版本/环境 + 关系管理）     —— 对齐文档第6章，是方案文档的灵魂
M4 共享层级与权限（三级共享 + 衍生继承）       —— 对齐文档第8章
M5 贡献流增强与评测扩充                        —— 对齐文档第8/10章
```

依赖关系：M1 独立可先行（立即生效）；M2 依赖 M1 的检索 SPI 收敛；M3 可在 M2 之后逐步加（工具参数先不含版本维度，后扩展）；M4/M5 可并行。

### 目标架构（按方案文档分层图对照现状）

方案文档的六层架构与本平台模块的映射如下——结论：**底部两层已经齐备，中间「统一知识访问网关」与「知识工具层」是要新建的两层，AI 编排层只需补工具调用不用引 Spring AI**。

| 方案文档分层 | 现状映射 | 判定 |
|---|---|---|
| 用户交互层（AI 对话/知识贡献/知识管理，REST/SSE） | `/chats` 问答（CAP-30/46/84）、上传+提案贡献流（CAP-84/86）、后台「知识库」菜单组（CAP-86） | 已有。缺：对话页「版本/环境/项目上下文可见且可调整」的上下文条（随 M3 补） |
| Java 业务应用层（用户权限/会话管理/文档管理/知识录入/任务管理/结果导出） | devmind-auth / devmind-chat / devmind-docs / knowledge ingest / devmind-task / 方案沉淀导出（SolutionService→docs） | 已有，六格全有对应 |
| AI Agent 编排层（Agent 自主工具调用 + Java Workflow 批量分析；意图识别/上下文管理/综合分析） | chat MODEL 执行体（目前只会「每轮检索注入」，**不是自主工具调用**）；Java Workflow = devmind-task handler（ingest/rebuild 已有，**批量分析 handler 缺**）；意图识别 ≈ CAP-84 FR-18 查询改写 | 半有。**不引 Spring AI**：平台已有自己的工具 SPI（KnowledgeTools）与会话内核（CAP-30），再引 Spring AI 是第二套 agent 栈；方案文档自己也留了「Claude Code CLI / 统一知识工具 / MCP」的替代路径 |
| **统一知识访问网关**（知识访问权限 / 知识适用性判断 / 版本及状态过滤 / 知识访问审计） | **没有这一层**。现状是过滤逻辑散点分布：`KnowledgeSearchService.resolveBases/hydrate`（active/有效期过滤）、`KnowledgeTools`（库清单）、`ChatManagerService`（注入前检索）、`KnowledgeContextProvider`（装配过滤）各查各的 | **核心缺失**。M3/M4 应收敛为一个 `KnowledgeAccessGateway` 服务：所有工具与检索调用都经它做权限校验 + 适用性判断 + 版本及状态过滤 + 审计落表。网关是「每次读取均再次验证授权」（方案文档原话）的单一执行点 |
| **知识工具层**（知识查询/文档阅读/全文检索/多文档分析/知识录入/文档更新） | 只有 `search_knowledge`（查询+全文检索合一）；文档阅读/多文档分析/知识录入/文档更新四格缺 | M2 补齐：outline/read_section/read_document（文档阅读）、analyze_documents_batch（多文档分析）、save_knowledge_draft（录入）、版本/修订工具（更新） |
| 存储层（关系型数据库 / 文档存储 / 知识索引） | H2/PG（元数据/权限/版本）、`data/knowledge-files`（原始文件）、Lucene 索引（目录/摘要/全文，**去向量后更贴合这张图**） | 已有，M1 后完全吻合 |
| 大模型服务（Claude/GPT/DeepSeek 等支持 Tool Calling 的模型） | devmind-model 的 OpenAI 兼容端点管理 + runner 的 claude CLI | 已有 |

即目标形态：

```
/chats（对话） ── 知识贡献/管理（后台）          ← 用户交互层
      │                                         REST/SSE
chat 会话服务 / ingest / task / docs            ← Java 业务应用层（已有）
      │
MODEL 执行体 + 工具 SPI（自主调用）              ← AI 编排层（补工具调用）
task 批量分析 handler                           ← Java Workflow（新建）
      │
KnowledgeAccessGateway                          ← 统一知识访问网关（新建，M3/M4 收敛）
  权限校验·适用性判断·版本状态过滤·访问审计
      │
KnowledgeTools 工具组（查询/阅读/检索/分析/录入） ← 知识工具层（M2 新建）
      │
H2/PG · knowledge-files · Lucene(BM25)          ← 存储层（已有，M1 后吻合）
      │
devmind-model 端点 / claude CLI                 ← 大模型服务（已有）
```

网关层的引入顺序：M2 建工具层时先把过滤逻辑收进一个轻量 Gateway 骨架（只含 active/有效期/归档过滤，把散点逻辑搬进来不改语义）；M3 往网关中加适用性判断；M4 加权限校验与审计。这样每层落地时网关始终是唯一入口，避免工具越多过滤越散。

---

## 3. M1 去向量瘦身（检索收敛纯 BM25）

### 后端改动清单

| 位置 | 改动 |
|---|---|
| `embedding/` 包（8 个文件） | **整包删除**（含 EmbeddingResolver/EmbeddingConfig/KnowledgeEndpointResolver/OpenAiCompatEmbeddingClient/MockEmbeddingClient/VectorJson/EmbeddingException/EmbeddingClient） |
| `index/LuceneKnowledgeSearchIndex` | 删 `vec_<dim>` 写入（`:224-228`）、`searchVector`（`:326-343`）、`vectorDimensions`/`refreshVectorDims`（`:436-463`）；`SCHEMA_VERSION` 3→4（启动自动清空重建，沿用现有机制 `:127-131`） |
| `retrieve/KnowledgeSearchService` | 删向量通道与端点分组（`:89-111`）、`groupByEndpoint`；RRF 单路保留或简化为直接 BM25 排序；降级理由只留 `NONE/INDEX_EMPTY` |
| `retrieve/KnowledgeRetrieverImpl` | 删 `EmbeddingResolver` 依赖与 `vectorAvailable()` |
| `index/KnowledgeIndexService` | 删 embed 调用（`:80-101`）与 `degradedReason`；`index_status` 只留 `pending/ready/failed`（`disabled` 语义消亡，启动清扫把存量 `disabled` 置 `pending` 重排） |
| `index/KnowledgeIndexWriter` | 删血缘写入（`:70-75` 的 endpoint/model/dimensions） |
| `KnowledgeBaseService` | 删 `indexStatsOf` 维度失配判定（`:250`）与 `reindexBase` 失配重建分支（`:279`） |
| common `KnowledgeRetriever` SPI | 删 `vectorAvailable()`；`Detailed.vector` 删除；`DegradedReason` 收敛为 `NONE/INDEX_EMPTY`（旧枚举值删除，消费方 chat 的 `persistDegraded` 同步改）；修正过期 javadoc（`:10-11` 仍写「降级 LIKE」） |
| `KnowledgeBaseEntity.model_endpoint_id` / `KnowledgeEntryEntity.indexed*` | 停写保留列（沿用 ddl-auto 不删列惯例，注释标注） |
| `KnowledgeProperties` | 删 `embedding.*` 整组配置 |
| devmind-model | EMBEDDING 端点类型失去唯一消费方：选项 A 同步下线（删 `EmbeddingSeedProperties`、端点 kind 保留但不再可新建）；选项 B 保留端点管理为通用模型资产，知识库不再消费。**建议 A**，并在 CAP 决策记录里写明 |
| chat `ChatManagerService` | `persistDegraded`、降级提示文案适配新枚举（逻辑不变，只是不会再出现 NO_EMBEDDING/DIMENSION_MISMATCH） |

### 前端改动清单

- `KnowledgeBaseSettingsDrawer`：删「向量端点」下拉与提示（`:58-64,154-172`）。
- `KnowledgeBaseDetailPage`：删索引状态筛选「未配置向量端点」、`disabled` 文案、「只重建失配条目」入口、库信息「向量端点」展示。
- `KnowledgeSearchView`：删 `DEGRADED_TEXT` 降级 Alert（保留 INDEX_EMPTY 提示），标题去掉「（BM25 + 向量）」。
- `KnowledgeReportsPanel/TriageEvidenceDrawer/api.ts/types.ts`：删 `vector/degradedReason/vectorDimensions/modelEndpointId` 字段与相关文案。

### 测试与配置

- 删 `tests/fixtures/embedding-mock.py` 中 knowledge 相关用例；`cap48_verify.py` 的 embedding 端点断言随 model 模块决策同步调整。
- `tests/knowledge_eval/run-eval.mjs` 的降级字段断言更新。
- `devmind.knowledge.embedding.*` 从配置文档与 local yml 模板移除；存量环境 `application-local.yml` 中该组键成为无效配置（无害，升级说明提示删除）。

### 验收

- 无 embedding 配置下建库→上传→检索全链路无「降级」概念，检索结果与改造前 BM25 单路一致（用 knowledge_eval 数据集前后对比 Recall@K 不劣化）；
- 旧索引启动自动重建（schema 4），旧 `disabled` 条目恢复 ready；
- `mvn -q test` 绿、`npx tsc -b` 绿；前端不再出现任何 embedding/向量字样。

---

## 4. M2 知识工具层（AI 自主定位-阅读-综合）

对齐方案文档第 7 章「知识获取工具与职责」：**AI 决定分析策略，Java 强制执行权限、适用性、并发、超时与发布规则；所有读取均再次验证授权。**

在 `tool/KnowledgeTools.java` 现有 `search_knowledge` 基础上扩展为一套工具（agent 工具 SPI 与 chat 共用同一服务层）：

| 工具 | 职责 | 实现要点 |
|---|---|---|
| `list_knowledge_bases` | 列出可用库（id/name/description/文档数） | 现有 `noBindingResult()` 的库清单逻辑抽出复用 |
| `search_knowledge`（保留） | 关键词/BM25 检索，返回文档级命中 + 片段 | 现状保留；结果中突出 `entryId + heading_path` 供后续阅读工具使用 |
| `get_document_outline` | 返回文档目录（标题层级树 + heading_path + offset） | 从 `knowledge_chunks` 的 heading_path/offset 聚合即可，无需新索引 |
| `read_document_section` | 按 heading_path（或 offset 区间）读**完整章节**原文 | 覆盖「安装部署/操作指南」任务类型——定位后完整阅读章节，而非看 240 字片段 |
| `read_document` | 读整篇正文（超长分页，带总长度与页码） | 小文档（FAQ、单页手册）直接整篇进上下文 |
| `list_document_versions` | 列修订历史（content_version、时间、change_note） | 读 `knowledge_entry_versions`，支撑「历史对比」任务 |
| `save_knowledge_draft` | 对话成果转知识草稿进提案 inbox | 复用现有 `KnowledgeProposal` 链路 |
| `analyze_documents_batch` | 全量/批量分析：Java 固定授权文档清单 → 分批提取结构化结果 → 汇总 | 落 devmind-task 任务（仿 ingest/rebuild handler）；**记录成功/失败/跳过清单，存在遗漏时明确告知，不把部分结果包装成全量结论**（方案文档明确要求） |

消费侧配套调整：

- **chat 知识会话**：从「每轮检索注入片段」升级为「注入检索结果 + 模型可用阅读工具自主深入」（MODEL 执行体支持工具调用即可；方案文档第 5 章的 Spring AI Tool Calling 在本平台对应 common 工具 SPI + chat MODEL 执行体，第三阶段的 MCP 出口预留在工具定义层）。
- **场景装配注入**（CAP-92 链路）：保持现状（装配时检索命中注入），不动。
- 引用机制：阅读工具读到的内容同样生成 `[S#]` 引用快照（扩展 `chat_knowledge_refs` 来源类型），保证可追溯要求不只在检索路径成立。

验收：对「Kafka 部署手册」类文档，AI 能 `search → outline → read_section` 三步拿到完整「安装步骤」章节并引用；批量分析任务输出覆盖率清单（成功 N/失败 N/跳过 N）。

---

## 5. M3 适用性模型（实体/版本/环境）

方案文档第 6 章是整份文档的灵魂（Kafka 3.9.1 vs 4.3.1 示例、未知≠通用、禁无依据混版本步骤），也是当前模型最大的洞。

### 数据模型新增

```
knowledge_entities(id, name, kind[SOFTWARE|PRODUCT|PROJECT|ENV|GENERAL],
                   description, status, created_at, updated_at)
  -- 「知识领域→知识实体」的实体层：Kafka、某产品线、某客户项目…

knowledge_entity_versions(id, entity_id, version_label,   -- "3.9.1"
                          status[active|deprecated], sort_order, created_at)
  -- 软件版本是实体的一等子对象，可同时有效

knowledge_entries 扩展：
  entity_id           -- 归属实体（可空=通用知识）
  applicability_json  -- 适用条件：{versions:["3.9.1"]|range:{from,to}|all:true|unknown:true,
                        env:{os,deploy,network}, projectId?}
  -- 未知≠通用：unknown 显式标注，AI 不得按版本号推断兼容性

knowledge_relations(id, src_entry_id, dst_entry_id,
                    type[supplement|replace|parallel|depends|conflict],
                    status[proposed|confirmed|rejected], confirmed_by, created_at)
  -- 替代关系必须人工确认（confirmed），新文档不自动覆盖旧文档
```

### 行为规则

- 检索/工具过滤增加 `entityId + version` 维度；用户未指定版本时，AI 优先用会话上下文或公司标准版本并**显式说明采用的条件**，无法确定且影响答案时**按版本分别回答或追问**，禁止混合不同版本专属步骤（写进 chat 知识模式的系统提示词与 SOLUTION 模板）。
- 冲突处理：无法解释的冲突分别展示来源与差异，不强行合并。
- enrich 管线扩展：AI 提取字段从「分类/摘要/标签」扩展到「实体/版本/适用条件」，人工确认关键字段后发布（沿用现有 enrich 人工锁死机制）。

### 前端

- 库详情/条目编辑器增加实体与适用条件字段；检索页增加实体/版本过滤；条目列表增加「版本」列与冲突/替代关系标记。

### 验收（直接取自方案文档验收场景）

- 不同 Kafka 版本：能确认或区分版本，不混用不兼容部署知识；
- 新增/修订文档：发布后可检索，历史版本保留不自动覆盖；
- 知识冲突或缺失：说明冲突与不足，不虚构公司内部知识；
- 评测集扩充「错误版本引用率」指标。

---

## 6. M4 共享层级与权限

对齐方案文档第 8 章「统一知识底座与分级授权」：

```
knowledge_bases/knowledge_entries 扩展：
  share_level[company|authorized|restricted]  -- 公司共享/授权共享/严格受限
  sensitivity[NORMAL|SENSITIVE|SECRET]
knowledge_grants(id, kb_id|entry_id, subject_type[user|dept|role],
                 subject_id, created_by, created_at)   -- 授权共享的授权名单
```

- 服务端绑定登录用户身份，**默认拒绝**；检索结果、摘要、正文、引用、附件逐层校验；未授权内容不进模型上下文，也不暴露存在（检索过滤在查询层完成，不是事后过滤）。
- 衍生知识（方案沉淀、批量分析产出、对话转草稿）默认继承所有实际来源的访问范围**交集**与最高敏感级别；扩大共享范围须授权审核。
- 权限撤销后限制后续历史结果访问（chat_knowledge_refs 快照重新校验来源权限）。
- 复用 devmind-auth 的用户/部门/角色，不新建体系。

> 注：CAP-84 R8 已承认库级 ACL 缺失是现存风险，M4 同时补上这个历史欠账。

## 7. M5 贡献流增强与评测

- 贡献流闭环：上传/对话补充 → 解析 → AI 提取（含 M3 的实体/版本/适用条件）→ 查重（SimHash 已有）→ **人工确认关键字段与共享范围** → 发布 → 更新索引。新上传默认个人草稿；AI 生成内容不得未经确认进入正式库；解析失败提示可重试（现有摄入管线已满足后半段）。
- 冲突检测：新文档入库时比对同实体同版本既有文档，产生 `conflict` 关系提案进运营待办（复用 CAP-86 知识运营收件箱）。
- 评测扩充：dataset 增加版本混淆用例、权限泄漏用例、拒答用例；指标增加错误版本引用率、权限泄漏计数。

---

## 8. 里程碑排序与工作量预估

| 里程碑 | 内容 | 预估 | 价值 |
|---|---|---|---|
| **M1** | 去向量瘦身 | 小（删改为主，1~2 天含测试） | 立即降复杂度：删 8 个类、1 组配置、整面降级状态机、前端 ~6 处 UI |
| **M2** | 工具层（8 个工具 + chat/引用配套） | 中（3~5 天） | 直接改善「效果不好」：从塞片段到能读原文 |
| **M3** | 适用性模型 | 中-大（数据模型+行为规则+前端，5 天左右） | 方案文档验收场景的核心 |
| **M4** | 共享层级与授权 | 中（3 天） | 团队铺开前置条件 |
| **M5** | 贡献流与评测扩充 | 小-中 | 长期质量保障 |

建议 M1 立即做（独立、可逆、收益立竿见影），M2 紧随其后；M3/M4 视人力排期。

---

## 9. 风险与开放问题

| # | 事项 | 口径 |
|---|---|---|
| R1 | 去向量后「模糊描述」类查询召回下降 | 方案文档对此的任务策略本就是「摘要及全文搜索；**按实测效果扩展语义检索**」——先纯 BM25 + 评测集量化，真不够再议语义扩展（第三阶段可选项，届时也该换更轻的方案而非恢复整套 embedding 血缘） |
| R2 | BM25 中文分词质量 | 现有 CJK bigram 对术语/新词召回稳定（CAP-84 R3 结论），评测集验证后再决定是否引词库分词 |
| R3 | model 模块 EMBEDDING 端点下线影响 | CAP-48 的 E2E 与端点管理 UI 需同步调整；若其他模块（非 knowledge）有 embedding 消费方则改走选项 B |
| R4 | M3 适用性模型增加录入负担 | 默认 unknown/通用兜底，enrich AI 预填 + 人工确认，不强制手填 |
| O1 | chat MODEL 执行体的工具调用能力与循环上限 | M2 依赖；若 chat 当前只支持注入不支持工具，M2 需要先在 chat 打通工具调用（工作量重新评估） |
| O2 | 方案文档提到的 SSE 流式/导出 Word | 导出已有 docs 沉淀链路；Word 导出属细节需求，未单列里程碑 |
| O3 | 方案文档面向「独立知识库产品」，本平台是研发能力平台 | 本方案按「平台内知识能力」解释文档要求；若要做成独立产品形态（独立部署、独立权限体系），需另行评估 |

---

## 附：不改的部分（明确保留）

- 摄入管线（上传/ZIP/Tika 解析/ZipGuard/批次可见）——CAP-84 M1 资产；
- 结构化分块（heading_path/offset）——M2 阅读工具的直接依赖；
- Lucene 索引底座与重建机制——只删向量字段；
- chat 知识会话的多库绑定、`[S#]` 引用快照、SOLUTION 方案沉淀——M2 在其上叠加工具；
- 场景绑定库 + 装配检索注入（CAP-92）——不动；
- 飞书/Git 增量同步（CAP-85）、治理（有效期/复核/近重复/评测）——不动；
- 知识运营台（CAP-86）——只删向量相关 UI。
