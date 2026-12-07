# CAP-119 知识收集与分析底座

> 能力 ID CAP-119 ｜ 分类 底座 ｜ 状态 **定稿未实施（2026-12-07 评审修订）** ｜ 日期 2026-12-07
>
> 决策记录。
> - **知识线重建**：CAP-04/44/45/46/84/85/86/92/94 的知识库实现已于 2026-12-07 随 `devmind-knowledge` 整体删除（de3b8ea6），本能力是重建立项并取代上述知识能力；旧 `kb_*` 表、附件与源文件只读留档，数据迁移与接口兼容另行立项。
> - **吸收前两轮结论**：沿用 CAP-116「去向量、文档优先、适用性优先、AI 自主阅读」的判断，吸收 CAP-117 M1 的修订/生命周期/审核经验；不以补丁方式恢复旧模块。取舍依据见 [CAP-116 重做分析](../design/CAP-116-knowledge-rebuild-analysis.md) 与 [首轮资料盘点](../design/knowledge-source-inventory.md)。
> - **统一入口**：所有渠道经版本化收集网关进入，原件复用 CAP-32 附件存储；附件增加通用托管引用守卫，资料级权限不得被 `/api/attachments/{id}/raw` 旁路。
> - **资料级分析链**：来源只给推荐，实际链按资料修订和任务确定；结构化与 AI 插件按有序模板执行，AI 支持模型直连和 Agent Runner。
> - **本轮修订关闭评审 P0**：明确模块/前端归属与依赖、重排 M0 垂直切片、补资料级 ACL 与附件守卫、补适用性/多值分类/接收 inbox 数据模型、补全 API 与异步任务边界。
> - **实施前置**：M0 不依赖首个业务来源、AI 链和模板；M1 起的前置与开放项见 §10。

## 1. 目的

服务小公司在中间件安装、运维、培训、产品介绍、投标、投标参数维护和开发知识共享方面的持续积累。将内部文档、外部资料、现场经验、业务记录和 AI 对话转为可查找、可核验、可更新的知识资产。首阶段覆盖收集、加工、分析、审核及发布闭环，为后续文档、问答和方案生成提供带版本与出处的依据。

**边界**：本能力不是通用文档编辑器（CAP-03），不是正式问答产品，不承担旧知识库数据迁移与接口兼容。旧模块的解析、索引、分块资产不默认复用；是否复用按 §3 逐项判断。

**成功标准**：用 [首轮资料盘点](../design/knowledge-source-inventory.md) 的五个对照问题验证——答案能定位到具体修订与章节，版本/环境条件明确，缺证时明确说缺证，不混用不兼容版本步骤。

## 2. 功能需求

### M0 最小闭环（先验证价值）

- **FR-01 手工提交与统一接收网关**。文件上传和结构化表单经网关提交；协议必填协议版本、来源类型与实例、原记录 ID、原始内容及格式、提交或同步身份、经校验的访问范围。手工入口可由网关分配记录 ID。协议统一承载原始链接、来源修订与更新时间、采集时间、维护人、标题、业务领域、知识内容类型、标签和适用条件。来源无可靠修订号时计算内容摘要。两个分类维度均允许暂缺并分别标记待确认，版本或环境未知时保留未知状态。提交携带幂等键；重复提交返回已有修订，不重复落件。接收回执须在原件、资料修订及接收记录均可靠登记后返回。
- **FR-02 原件、格式与托管附件**。文件原件复用 CAP-32 `AttachmentStore`，在资料修订中关联 `attachmentId`；结构化记录和文本保存收集快照，网页保留原 URL 和抓取快照，对话保留所选内容与原消息引用。首版允许 `.docx`、`.pdf`、`.pptx`、`.xlsx`、`.md`、`.txt`；旧 `.doc/.ppt/.xls` 首版明确拒绝，转换路径见 O3。网关校验后缀、实际内容、大小及处理额度；沿用附件当前单件限制，页数、解包规模及表格单元格上限以样本压测定值。受支持格式中的图片、扫描页和不可解析区域须标记为待转写或部分解析，保留原始位置。
  **托管约束**：知识原件是受管附件。新增 common SPI `AttachmentReferenceGuard`，attachment 模块在列表、元数据、`/raw` 下载、改共享范围、手工删除、批量删除、过期清理和系统删除路径上通过 `ObjectProvider` 校验；任一 guard 声明托管即视为托管，可读/可删须所有托管 guard 一致允许（交集语义）。知识模块实现该 guard：未授权读取按 404 处理；历史引用有效期间拒绝删除；托管原件不设过期时间，清理任务跳过并记录原因。`AttachmentStore.delete` 不得用于知识原件。
- **FR-03 静态加工**。按内容格式选择解析器，保存可阅读正文和稳定原文定位。DOCX 保留章节与表格，PDF 保留页码，PPTX 保留页号与可读备注，XLSX 保留表头、工作表、单元格及单位，MD/TXT 保留标题层级或行号。解析、直接字段提取、来源映射、规范化及规则校验均可作为结构化分析步骤执行。保留标题、分类、版本等字段的原始值、提取或映射值及出处。解析器设置超时、页数/单元格/解包大小上限，失败可重试，不阻塞接收回执。
- **FR-04 双维度分类与适用性**。业务领域和知识内容类型各自使用平台维护的稳定编码。采集插件可分别提交原分类或映射建议，原始值保留。资料级分类可多值，一份资料可覆盖多个领域或内容类型；每条知识独立确认主业务领域和主内容类型，供归属、筛选及专项分析。来源渠道、文件格式、产品与适用条件分别登记。适用性包含产品及别名、产品版本、操作系统及架构、部署方式、项目或环境；按内容类型扩展源版本与目标版本、测试条件、规格或许可、受众及依赖版本。区分文档修订和产品版本，支持精确版本、明确版本集合、有证据的版本范围和未知状态；未知不等于通用。适用性按维度落规范化明细并关联证据，不以整块 JSON 代替可查询字段。跨版本手册可保存一份原件，并产出各自定位到相关章节的知识条目。
- **FR-05 审核、发布与证据**。贡献者提交草稿，审核人核对业务领域、知识内容类型、适用条件、原文证据和可见范围，可退回、发布或归档。发布知识须确认两维分类。版本敏感的安装、升级、回退和参数条目需确认适用版本或有证据的范围。重复、补充、并存、替代及冲突关系保留双方证据，替代关系由审核人确认。新资料修订触发受影响知识复核，已发布记录的历史引用继续指向原修订。已确认的分析成果可作为新草稿回流并保留上游证据。未发布内容仅作者、审核人和 ADMIN 可见，越权按 404 处理。
  **生效范围**：条目修订发布时固化 `effective_scope_snapshot`：取所有证据资料的访问范围交集，按来源最高敏感级处理；项目维度复用 CAP-62 `ProjectAccessChecker`；未声明范围的来源一律按 RESTRICTED。扩大范围须审核并在 `knowledge_item_grant` 显式授权。
- **FR-06 基础查找与证据阅读**。支持组合筛选业务领域、知识内容类型、产品、产品版本、来源、环境及状态，并以标题、目录和正文定位资料，再读取命中的完整章节。首版用 DB 过滤/全文能力，索引为可重建的派生数据；返回结果保留权限与证据位置，为后续应用提供经授权的已发布知识及其修订。所有读取经 `KnowledgeAccessGateway`，不得由 Controller 直查 Repository。章节读取设大小/Token 上限，超限分页，不静默截断。

### M1 统一收集网关与增量来源

- **FR-07 采集插件与来源实例**。通过 SPI 注册插件，管理员可为同一插件配置多个来源实例，设置启停、连接凭据引用、采集范围、触发方式、分类映射、维护人及可见范围。首批接入文件上传、经验或结构化表单录入（M0 已交付），以及一个业务系统增量来源。指定链接、目录或订阅自动采集和 AI 对话转草稿在 M4 接入。同步实例支持连接测试、范围预览、游标、运行记录及失败重试。来源身份或范围变化时显式确认游标处理方式。凭据引用复用 common `SecretCipher`（独立 domain），密文落库、日志脱敏。插件实现随服务部署，来源实例与已发布模板钉住插件 ID+版本；启动校验禁止移除仍被启用的实例/模板引用的插件版本。
- **FR-08 资料修订、判重与可靠接收**。按来源实例和原记录 ID 识别资料，按源修订或内容摘要判重。重复提交返回已有修订，新内容追加修订。可重试的接收回执须在原件、资料修订及接收记录均可靠登记后返回，增量游标仅推进至连续确认的位置。相同源修订号对应不同内容时写入异常记录并保留待核查。附件落盘与数据库事务之间通过补偿和孤儿清理处理部分失败。唯一约束使用普通唯一索引：资料 `(source_instance_id, source_record_id)`，修订 `(material_id, source_revision)` 与 `(material_id, content_hash)`，接收记录 `submission_key`；不使用“有效修订”这类部分唯一约束。
- **FR-09 业务系统增量同步**。首个业务来源在 M1 启动前选定（O1），实现映射、游标、定时/手动触发、范围预览、失败重试和逐项结果。同步必须经统一网关，不得直写资料表。来源撤回或撤权有信号时触发访问收敛与复核；无信号时定时重新校验授权。首个来源未按时选定则 M1 只交付插件框架与文件/表单路径，业务同步顺延到 M1.1，不阻塞 M2。

### M2 分析链（单 AI 后端）

- **FR-10 分析插件与线性模板**。分析 SPI 支持结构化和 AI 两类插件。管理员以已注册插件配置有序模板，包括步骤、版本、输入输出、启停条件、超时、重试和 AI 执行配置；M2 只要求线性模板的创建、版本化与发布，试跑、停用、回退和运行时动态发布在 M3。发布时检查步骤依赖、输入类型和执行端能力。新增插件实现随服务部署，不在 M2 做插件热加载。
- **FR-11 录入选链与任务固化**。录入表单分别展示业务领域和知识内容类型，并以内容类型优先推荐分析链模板及专项插件，业务领域、格式和适用条件用于缩小候选范围。贡献者可选兼容链或仅基础解析。混合内容可按章节选择相应专项步骤，实际执行顺序由已发布模板决定。自动收集按来源规则及双维度分类匹配默认链，类型未知或匹配不明确时基础解析后进入待选队列，可提示 AI 建议类型供确认。实际选链落到资料修订和本次提交记录。任务固化所选分类、模板版本、插件配置及授权输入修订清单。重新选链可基于同一修订发起新任务并保存历史结果。
- **FR-12 顺序执行、失败恢复与产物**。编排器按固定顺序执行，逐步持久化输入指纹、产物、状态、尝试次数和失败原因。必要步骤失败时暂停依赖步骤，非必要步骤跳过须记录理由。相同输入及配置的成功步骤可复用，失败后从受影响步骤重试；M2 先做同任务内重试与复用，跨任务指纹复用和受影响重算在 M3。批量或多资料分析记录实际读取、成功、失败和跳过的清单。异步调度复用 `devmind-task` 的 `AsyncTaskHandler`（type=`knowledge.parse`/`knowledge.analysis`），任务框架负责调度、租约和运行级重试，知识模块负责步骤状态与产物；不新建统一 Job 表。devmind-task 是底座模块，按其 `api` 包做编译依赖属平台既成例外；若后续 SPI 上移 common 则同步切换。
- **FR-13 模型直连与结构化结果**。同一 AI 插件定义统一输入、提示词和结构化输出；M2 只接模型直连，Runner 在 M3。模型调用使用 `ModelEndpointProvider` 定位 CHAT 端点，正文走 `OpenAiCompatChatStream`（完整正文、看门狗），需要函数/结构化输出时走 `OpenAiCompatToolChat`；不得使用仅用于连接测试、会截断的 `OpenAiCompatChat`。任务记录端点、模型与调用参数。步骤声明输入修订/章节选择器和 Token 预算，超预算要求缩小范围或失败并给出可操作错误，不静默截断。结构化校验输出形状、引用存在性和授权范围；端点缺失/停用即步骤失败，不静默降级。
- **FR-14 内容理解与多资料分析**。AI 使用正文、目录和静态字段，按要求读取完整章节及表格上下文，生成摘要、分类建议、候选知识、适用条件、差异、冲突及证据缺口。候选结论携带资料修订和章节、页码或单元格。汇总区分版本或环境差异与同条件冲突，缺证、解析失败或版本未知时标记待核实。静态值、AI 建议与人工确认值分别保存。AI 仅获得任务授权的最小材料，读取前和产物落库前均重新校验资料权限。
- **FR-15 分析成果回流审核**。已确认的分析成果可作为新草稿回流，保留上游 `analysis_run`、证据和授权输入清单。草稿走 FR-05 的审核发布；已发布条目修订不可改写，重跑分析只新增结果和草稿，不覆盖历史。

### M3 模板治理、Runner 双后端与恢复增强

- **FR-16 模板版本治理**。支持草稿、试跑、发布、停用与版本回退；已注册能力的流程配置可运行时发布。版本不可变，回退生成新的发布版本；被运行中任务或启用模板引用的版本禁止删除。试跑展示样本输入、产物和与现版本的差异。发布时检查步骤依赖、输入类型、模型端点和 Runner 可用性。
- **FR-17 Agent Runner 后端**。同一 AI 插件可按显式配置改走 `OneShotAgentRunner`；服务端准备授权材料并内联到 prompt，遵守单次输入预算，超出则要求按章节选择；Runner 只读（plan）执行，记录会话 ID，结果按 FR-13 校验。Runner 不可用/超时即步骤失败，不自动切回模型；后端切换在任务记录中体现。按需查阅章节的 Runner 工具另接只读访问层（O2），首版不交付。
- **FR-18 输入指纹复用与受影响重算**。输入指纹包含资料修订 ID 与内容摘要、插件 ID/版本、模板版本、配置哈希、提示词版本、AI 端点/模型、上游产物哈希，以及授权输入的范围和敏感级。全部一致才复用；权限变化即使内容未变也必须失效。上游产物、配置或版本变化时重新执行受影响的后续步骤，并记录失效原因。
- **FR-19 批量与多资料任务**。支持批量选择资料/修订发起分析，逐项记录读取、成功、失败、跳过及原因；失败项可单独重试；并发数和单任务额度可配。部分失败不得包装成全量成功，汇总页必须显示清单。任务列表展示进度、产物和可恢复状态。

### M4 扩展渠道与检索

- **FR-20 扩展采集渠道**。链接插件处理经授权的网页和内部 Wiki。目录或订阅插件支持自动采集。对话插件允许贡献者选择消息和已确认结论转草稿。业务同步及批量采集统一复用原件、修订、游标及失败语义。配置界面展示试跑结果及接收和处理状态。外部采集校验重定向与实际目标，凭据复用 FR-07 的受控配置。来源撤回/撤权信号接入 FR-09 的收敛与复核。
- **FR-21 组合检索与权限化知识输出**。支持按业务领域、内容类型、产品、版本、来源、环境、状态组合筛选，按标题、目录、正文定位资料并读取完整章节；索引为可重建派生数据，权限和证据位置随结果返回。为后续文档、问答和方案生成提供经授权的已发布知识及修订。M4 根据实测数据决定是否引入 Lucene/FTS；不因检索需要恢复向量链路（CAP-116 结论）。

## 3. 否决方案

| 方案 | 决策依据 |
|---|---|
| 继续在已删除模块上打补丁 | 旧实现已被整体删除，分块/索引/权限语义与本次“完整原件 + 证据 + 适用性”模型冲突；补丁会同时继承两套语义 |
| 每种来源自带存储与分析流程 | 相同格式会出现多套解析、修订和权限语义，故由网关统一接收后交给分析管线 |
| 由采集实例固定全部资料的分析链 | 同一入口包含多种资料，故来源只供推荐，实际链按资料修订与任务确定 |
| 以分片索引和整段生成作为知识资产 | 完整流程、版本条件、原文修订及审核结果需要能够独立管理，索引承担定位 |
| 直接用通用附件链接承担知识资料访问 | 附件当前只有 PRIVATE/SHARED 二元可见性，`/raw` 会绕过资料级权限；必须补托管守卫 |
| 自建 knowledge-files 文件目录 | 附件已有磁盘存储、元数据、统一管理页；重复建设且失去统一清理/审计入口 |
| 用整块 JSON 存适用性 | 版本集合/区间/证据需要组合筛选和冲突检测，JSON 无法可靠索引；只把快照类字段放 JSON |
| 再造一套异步任务/Job 表 | `devmind-task` 已有调度、租约、重试与运行记录；知识侧只保留步骤状态与产物 |
| 复用 CAP-104 测试编排引擎 | 测试域的串并行/环境/证据语义与资料分析不同；只借鉴其不可变版本与快照规则，不引入第二套执行器 |
| 用 `OpenAiCompatChat` 做正文分析 | 该类是连接探针，会压空白并截断；正文走 `OpenAiCompatChatStream`/`OpenAiCompatToolChat` |
| 恢复向量/分块 RAG | CAP-116 已论证纯 BM25/DB 检索 + 完整章节阅读在本场景收益更高；首期不引入 embedding 链路 |
| M1 一次性交付全部渠道与 AI 链 | 前三次知识库返工均源于范围过大；先做 M0 垂直切片，用现有样本验证价值 |

## 4. 架构与模块归属

```text
采集插件 → 统一收集网关 → 资料修订与原件 → 异步分析任务
                                               │
                               有序结构化与 AI 分析插件
                                       │            │
                        Chat 端点适配器     Runner 适配器
                                       │            │
                               校验 → 草稿 → 审核 → 知识资产
```

| 模块 | 职责与依赖 |
|---|---|
| `devmind-knowledge`（新模块，包 `com.devmind.knowledge`） | 负责网关、资料与修订、插件注册、配置、分析编排、审核及知识访问。编译依赖 `devmind-common`（SPI）、`devmind-auth`（菜单/权限登记）、`devmind-task` 的 `api` 包（异步任务，底座例外）；不直接依赖 attachment/session/model 实现 |
| `devmind-common` | 新增 `AttachmentReferenceGuard`（托管附件可读/可删/可改范围/是否托管）；既有 `AttachmentStore`、`AttachmentContentResolver`、`ModelEndpointProvider`、`OpenAiCompatChatStream`、`OpenAiCompatToolChat`、`OneShotAgentRunner`、`SecretCipher`、`ProjectAccessChecker` 按需复用 |
| `devmind-attachment` | 在列表、元数据、`/raw`、改共享范围、删除、批量删除、过期清理、系统删除路径上调用 `AttachmentReferenceGuard`；托管附件按 guard 结果收敛，不绕过 |
| `devmind-task` | 承载 `knowledge.parse`/`knowledge.analysis` 异步运行与运行级重试；知识模块负责步骤状态，不新建 Job 表 |
| `devmind-auth` | `MenuCatalog`/`ApiPermissionCatalog` 登记「知识库」菜单组、页面页签与操作权限；不做资料级 ACL（由 `KnowledgeAccessGateway` 负责） |
| `frontend/src/features/knowledge` | 自包含页面/api/types：来源实例、提交与资料、解析产物、分析模板、分析任务、审核队列、知识检索与证据、授权管理；路由 `/admin/knowledge`，菜单组 `admin.knowledge` |
| 模型与会话能力 | 通过 `ModelEndpointProvider` 定位模型端点，通过 `OneShotAgentRunner` 接入一次性 Runner 分析；不反向依赖 |

**依赖规则**：

```text
devmind-knowledge ──> devmind-common(SPI)
        │                    ↑
        ├──> devmind-auth     │
        ├──> devmind-task(api)│
        └── implements AttachmentReferenceGuard
devmind-attachment ──> devmind-common(AttachmentReferenceGuard, AttachmentStore)
frontend/knowledge ──> REST /api/knowledge-ingest/**
```

- 所有读（列表/详情/原件/产物/证据/检索）经 `KnowledgeAccessGateway`；Controller 不直查 Repository。网关负责状态过滤、资料级授权、生效范围、证据校验和审计。
- 异步编排：`devmind-task` 负责运行调度、租约和运行级重试；知识模块负责步骤顺序、输入指纹、产物与恢复；不引入第二套任务表或调度器。
- 权限登记：菜单组 `admin.knowledge`；页签 `sources/materials/analysis/review/search/grants`；操作 `knowledge.source.manage`、`knowledge.material.contribute`、`knowledge.analysis.manage`、`knowledge.review.publish`、`knowledge.access.manage`、`knowledge.read`。API 规则按 `/api/knowledge-ingest/**` 前缀登记。
- 前端内容区遵循 [前端内容区布局约定](../core/前端内容区布局约定.md)。

**SPI 最小契约**：

| SPI | 位置 | 最小契约 |
|---|---|---|
| `KnowledgeCollectionPlugin` | knowledge 模块 | 插件 ID、版本、配置定义、连接验证、预览、采集与游标；返回标准收集提交及逐项结果 |
| `KnowledgeAnalysisPlugin` | knowledge 模块 | 插件 ID、版本、结构化或 AI 类型、配置定义、支持的输入、依赖及输出结构；输入含资料修订与已授权产物，输出含结构化结果、证据、待核实项和状态 |
| `KnowledgeAiExecutor` | knowledge 模块 | 输入含执行配置、授权资料和输出要求，返回标准结果、后端标识、运行痕迹及错误状态；模型与 Runner 两个实现 |
| `AttachmentReferenceGuard` | common 模块 | `isManaged`、`canRead`、`canDelete`、`canChangeScope`；attachment 以 `ObjectProvider` 收集，知识模块实现 |

## 5. 数据模型

以下为逻辑表结构。关系数据落平台数据库，单机生产可使用 PostgreSQL。文件原件落现有附件存储，大型解析产物可存为受控附件。知识数据独立建表，旧 `kb_*` 表不读写。持久化遵循 CLAUDE.md 的 `@Lob`/`@JdbcTypeCode` 与 Jackson 3 约定。

| 逻辑表 | 主字段及约束 |
|---|---|
| `knowledge_source_instance` | `id` PK；插件 ID/版本、来源标识、配置版本、凭据引用、规则、状态、游标、维护人、可见范围。唯一 `(plugin_id, source_key)` |
| `knowledge_source_run` | `id` PK；来源实例 FK、配置快照、触发方式、游标前后值、状态、逐项接收和失败记录、起止时间 |
| `knowledge_submission` | `id` PK；`submission_key` 唯一、协议版本、来源实例 FK、原记录 ID、源修订、内容摘要、提交身份、访问范围快照、状态（RECEIVED/VALIDATED/REGISTERED/PENDING_REVIEW/REJECTED）、资料/修订 FK、错误、接收时间 |
| `knowledge_material` | `id` PK；来源实例 FK、原记录 ID、维护人、访问模式、敏感级、项目 FK（可空）、状态。唯一 `(source_instance_id, source_record_id)` |
| `knowledge_material_revision` | `id` PK；资料 FK、源修订、内容摘要、原件 `attachmentId`（可空）、内容快照、源位置、采集时间、来源字段、选链记录、解析状态。唯一 `(material_id, source_revision)`、`(material_id, content_hash)` |
| `knowledge_material_grant` | `id` PK；资料 FK、主体类型（USER/DEPT/ROLE/PROJECT）、主体 ID、权限（READ/REVIEW/MANAGE）、授权人、时间。唯一 `(material_id, subject_type, subject_id, permission)` |
| `knowledge_material_revision_domain` / `_content_type` | 修订 FK、分类编码、值来源（ORIGINAL/SUGGESTED/CONFIRMED）、是否主分类；修订+编码+值来源唯一，支持多值 |
| `knowledge_ingest_anomaly` | `id` PK；来源实例、原记录 ID、源修订、已有修订 FK、来件摘要、详情、状态、时间 |
| `knowledge_artifact` | `id` PK；资料修订或步骤执行 FK、产物类型、结构版本、正文或受控文件引用、原文定位、输入指纹、时间 |
| `knowledge_business_domain` / `knowledge_content_type` | 编码唯一、名称、启停状态；平台维护的稳定分类 |
| `knowledge_analysis_template` / `knowledge_analysis_template_version` | 模板标识；版本 FK、支持的内容类型/业务领域、有序步骤、插件版本、配置、发布状态、发布人/时间。唯一 `(template_key, version)` |
| `knowledge_analysis_run` | `id` PK；资料修订 FK、授权输入修订清单、模板快照、状态、创建人、起止时间、错误 |
| `knowledge_analysis_step_run` | `id` PK；运行 FK、步骤序号、插件 ID/版本、配置快照、AI 路由、输入指纹、状态、尝试次数、产物 FK、错误、起止时间 |
| `knowledge_product` / `knowledge_product_version` | 产品、别名及产品下唯一的版本标识；`(product_id, version_label)` 唯一，保留归一化排序键 |
| `knowledge_item` | `id` PK；主业务领域、主知识内容类型、产品 FK（可空）、状态、当前发布修订 FK、创建人、时间 |
| `knowledge_item_revision` | `id` PK；条目 FK、修订号、结构化结论、适用性摘要、生效范围快照、敏感级、审核状态/人/时间、发布时间、上游分析运行 FK。唯一 `(item_id, revision_no)` |
| `knowledge_item_revision_domain` / `_content_type` | 条目修订 FK、分类编码、值来源、是否主分类；支持多值 |
| `knowledge_item_applicability` | `id` PK；条目修订 FK、维度（PRODUCT/VERSION/OS/ARCH/DEPLOY/PROJECT/ENV/SOURCE_VERSION/TARGET_VERSION/TEST_CONDITION/SPEC/LICENSE/AUDIENCE/DEPENDENCY）、操作符（EQ/IN/RANGE/ALL/UNKNOWN）、值/起止/单位、证据 FK、确认人/时间 |
| `knowledge_item_grant` | `id` PK；条目 FK、主体类型/ID、权限、授权人、时间；用于在交集范围外显式扩展 |
| `knowledge_evidence` | `id` PK；条目修订 FK、资料修订 FK、产物 FK（可空）、定位类型（SECTION/PAGE/CELL/LINE）、定位值、引文、时间 |
| `knowledge_relation` | `id` PK；源/目标条目修订 FK、关系类型（DUPLICATE/SUPPLEMENT/PARALLEL/SUPERSEDE/CONFLICT）、状态（PROPOSED/CONFIRMED/REJECTED）、双方证据 FK、确认人/时间 |
| `knowledge_access_audit` | `id` PK；主体、资源类型/ID、动作、允许/拒绝、原因、时间；由访问网关统一写 |

- 普通唯一索引不使用部分唯一约束，避免 H2/PG/MySQL 与 `ddl-auto=update` 语义差异。
- 可查询维度（分类、产品、版本、适用性、状态）落列/关联表；仅快照类字段（配置、授权范围、来源字段）用 JSON。
- 引用历史资料时使用固定修订及其原文定位，知识发布不改变原资料归属。托管附件记录或引用关系须能被生命周期检查识别。

## 6. API 概要

路径采用 `/api/knowledge-ingest` 独立命名空间。全部端点要求登录态；网关提交使用来源实例绑定的服务身份或 CAP-20 HMAC 签名，不接受匿名提交。附件写入/读取、模型端点选择、Runner 执行及异步调度复用内部接口。

| 操作 | API |
|---|---|
| 查看插件及配置定义 | `GET /plugins`，`GET /plugins/{pluginId}/config-schema` |
| 获取业务领域和知识内容类型 | `GET /classifications` |
| 维护来源、连接测试、试跑或采集 | `GET/POST /sources`，`GET/PUT/DELETE /sources/{id}`，`POST /sources/{id}/test`，`POST /sources/{id}/preview`，`POST /sources/{id}/runs`，`GET /sources/{id}/runs`，`POST /sources/{id}/runs/{runId}/retry`，`PUT /sources/{id}/cursor` |
| 提交、查询接收状态 | `POST /submissions`，`GET /submissions/{id}`，`GET /submissions`，`POST /submissions/{id}/retry` |
| 异常核查 | `GET /anomalies`，`POST /anomalies/{id}/resolve` |
| 资料提交、查询、原件读取 | `GET/POST /materials`，`GET /materials/{id}`，`GET /materials/{id}/revisions`，`GET /material-revisions/{id}`，`GET /material-revisions/{id}/original`，`GET /material-revisions/{id}/artifacts`，`POST /material-revisions/{id}/parse-runs` |
| 资料授权 | `GET/POST /materials/{id}/grants`，`DELETE /materials/{id}/grants/{grantId}` |
| 配置、试跑、发布、停用分析链 | `GET/POST /analysis-templates`，`GET /analysis-templates/{id}`，`POST /analysis-templates/{id}/versions`，`GET /analysis-templates/{id}/versions`，`POST /analysis-template-versions/{id}/trial`，`POST /analysis-template-versions/{id}/publish`，`POST /analysis-template-versions/{id}/disable`，`POST /analysis-template-versions/{id}/rollback` |
| 发起、查看或重试分析 | `POST /analysis-runs`，`GET /analysis-runs`，`GET /analysis-runs/{id}`，`POST /analysis-runs/{id}/retry`，`POST /analysis-runs/{id}/steps/{stepId}/retry` |
| 查询知识、审核发布 | `GET /items`，`GET /items/{id}`，`GET /items/{id}/revisions`，`GET /item-revisions/{id}`，`POST /item-revisions/{id}/review`，`POST /item-revisions/{id}/drafts` |
| 关系提案与确认 | `POST /item-revisions/{id}/relations`，`GET /items/{id}/relations`，`POST /relations/{id}/review` |
| 条目授权 | `GET/POST /items/{id}/grants`，`DELETE /items/{id}/grants/{grantId}` |
| 资料/知识检索与章节读取 | `GET /search`，`GET /material-revisions/{id}/outline`，`GET /material-revisions/{id}/sections/{sectionRef}` |
| 复用既有接口 | `POST /api/attachments` 写入原件；`GET /api/attachments/{id}/raw` 经 `AttachmentReferenceGuard` 校验；`ModelEndpointProvider` 选端点；`OneShotAgentRunner` 跑 Runner；`devmind-task` 运行查询/重试 |

网关确认接收返回资料与修订 ID 及处理状态；分析接口返回任务/运行 ID。列表接口统一分页；越权资源按 404 返回。

## 7. 安全

- **角色与权限**：区分来源/模板管理员、资料贡献者、审核发布人、访问授权人和阅读者。菜单/操作权限由 CAP-103 三级权限承载；资料级授权由 `KnowledgeAccessGateway` 承担，不复用菜单权限做数据隔离。
- **资料级 ACL**：资料访问 = 来源授权 ∩ 资料授权（`knowledge_material_grant`）∩ 项目可见性（CAP-62）；条目访问在证据资料范围交集之上，另可由 `knowledge_item_grant` 显式扩展（扩展须审核）。敏感级取来源最高值；未声明范围的来源按 RESTRICTED；默认拒绝。
- **生效范围**：多来源派生内容默认取访问范围交集，发布时固化 `effective_scope_snapshot`；来源撤权、项目成员变化或授权变更后，所有访问路径重新校验，并刷新索引/派生访问范围。
- **全路径校验**：原件、解析产物、分析结果、索引、证据链接、下载、附件列表与 `/raw` 均按资料权限检查；未授权按 404 处理，不暴露存在性。未发布内容仅作者/审核人/ADMIN 可见。
- **附件托管**：`AttachmentReferenceGuard` 覆盖列表、元数据、`/raw`、改 scope、手工删除、批量删除、过期清理、系统删除；托管原件长期保存、不可经附件页改共享范围，删除只能走知识资料授权生命周期。清理任务跳过并记录原因；`AttachmentStore.delete` 不用于原件。
- **凭据**：来源连接凭据复用 `SecretCipher`（独立 domain），密文落库，日志/异常脱敏；仅服务端受控配置可读。外部采集校验重定向、实际目标与授权范围，防 SSRF。
- **AI 与 Runner**：AI 仅获得任务授权的最小材料；Runner 使用只读（plan）任务权限；服务端校验结构化输出、引用存在性和授权范围；AI 产物未经人工审核不得发布。提示词与材料不进普通日志；单任务设 Token/费用/时长预算。
- **审计**：`knowledge_access_audit` 记录读取、下载、审核、发布、授权与拒绝原因；审核记录保留操作人、时间和修订。
- **上传与解析**：后缀 + 实际内容双重校验；限制大小、页数、解包规模和单元格数；解析器超时；扫描件/图片/不可解析区域标记待转写，不静默丢弃。

## 8. 里程碑

| 里程碑 | 范围 | 交付结果 |
|---|---|---|
| M0 | FR-01～06 | 上传/表单、托管附件与守卫、Tika 静态解析、双维分类与适用性确认、审核发布、证据访问、基础检索。用 inventory 的三份现有样本和五个对照问题验收；不依赖插件、游标、模板与 AI |
| M1 | FR-07～09 | 采集插件 SPI、来源实例与连接测试/预览/游标/运行记录、修订判重与接收 inbox、一个业务系统增量来源（未选定则顺延 M1.1，不阻塞 M2） |
| M2 | FR-10～15 | 线性分析模板、选链与任务固化、步骤执行/重试、模型直连与结构化结果、单/多资料分析、成果回流审核 |
| M3 | FR-16～19 | 模板试跑/发布/停用/回退、Runner 双后端、输入指纹复用与受影响重算、批量任务与清单 |
| M4 | FR-20～21 | 链接/Wiki/目录/订阅/对话渠道、组合检索与权限化知识输出 |

每个里程碑交付后在同一提交回写本 CAP 头部状态、`docs/capabilities/README.md` 与 `docs/design/system-overview.md`。

## 9. 验收标准

| 阶段 | 验收项 |
|---|---|
| M0 | 用 Runner 部署指南、环境迁移 Runbook、admq 构建指南三份样本跑 inventory 的五个问题：答案能指到修订与章节，发行物/OS/版本条件明确，缺证时明确说缺证。重复或并发提交同一来源修订只产生一条记录；支持格式能落到页/章节/单元格；拒绝超限和未列入格式。未授权用户通过 `/api/attachments/{id}/raw`、知识详情、证据和检索均无法读取原件；授权用户可读；删除/批量删除/过期清理不能删除被引用原件。审核发布后历史引用仍指向原修订。 |
| M1 | 上传与业务同步的同格式文件使用同一解析器，各有来源与权限。模拟部分失败后重试，验证游标、接收记录和原件一致；相同源修订号不同内容进入异常待核查。连接测试、范围预览、运行记录和失败重试可用。首个来源未选定则只验收插件框架与文件/表单路径。 |
| M2 | 同一上传入口提交两类资料并选不同链；同一修订另选链重分析保留旧结果；更新模板期间已提交任务按原模板执行；依赖缺失时模板发布失败。同一 Kafka 资料中的安装、配置章节分别推荐操作指南和参数配置插件（样本取得后执行）；内容类型未知时保留待选状态。AI 输出带证据位置；无效证据、越权引用、未审核内容不能成为已发布知识；AI 超时后从相应步骤恢复，静态产物可用。输入超预算时明确失败/要求缩范围，不静默截断。 |
| M3 | 同一 AI 插件分别以模型与 Runner 执行，产物进入同一审核界面；Runner 离线时步骤失败且不静默切回模型。模板试跑/发布/停用/回退可用，被引用版本不可删除。修改资料授权后，未变的输入指纹也失效并重算；批量任务输出成功/失败/跳过清单，部分失败不包装成全量成功。 |
| M4 | 对话草稿能回溯原消息；链接内容更新生成新修订，自动采集失败可定位并重试；按版本检索可读取对应完整章节；授权用户能查看原件，未授权用户无法通过索引、引用、附件列表或 `/raw` 访问。来源撤权后访问收敛与复核生效。 |

计划把关键验收登记为 `knowledge-ingest-revisions`、`knowledge-analysis-chain`、`knowledge-evidence-access`、`knowledge-access-guard` 隔离回归用例。实现时在 `tests/e2e/catalog.json` 登记，由 `python tests/e2e/run.py --suite regression --isolated` 执行。共享实例仅执行 smoke，测试数据、日志与报告落 `tmp/`。遵循 [E2E 测试规范](../core/e2e-testing-standard.md) 和 [测试套件说明](../../tests/README.md)。

## 10. 风险与开放问题

| 编号 | 事项 | 处理口径 |
|---|---|---|
| R1 | 扫描 PDF、复杂合并单元格及图片内容解析不完整 | 保留原件和缺失位置，进入待转写或人工补录；OCR 依样本验证后排期 |
| R2 | 附件落盘与数据库提交部分失败 | 可重试回执、幂等键、补偿清理和托管引用共同保证一致性；失败可重放 |
| R3 | 模型或 Runner 结果不符合约定，或误引其他版本证据 | 固化授权输入，服务端校验结构和引用，保留失败状态，由审核人检查适用性 |
| R4 | 资料撤权后仍有历史索引或分析结果 | 所有访问路径重校验资料权限，刷新索引与派生访问范围；审计拒绝记录 |
| R5 | 附件守卫跨模块改动影响现有附件页/清理 | guard 契约测试 + 附件模块回归；托管判定按“任一声明托管即托管、可读可删取交集” |
| R6 | ACL 组合导致查询性能下降 | 网关先做 SQL 过滤再做服务端校验；按实测加索引/缓存，不用后置过滤 |
| R7 | 范围再次膨胀导致返工 | M0 未按五个问题验收前不启动 M1；新增渠道/AI 能力必须回写里程碑 |
| O1 | 首个业务来源及采集额度 | M1 启动前选定；未选定则 M1 只交付插件框架与文件/表单，业务同步顺延 |
| O2 | Runner 自主章节阅读及搜索规模 | 先交付一次性授权材料分析和结构化筛选；按真实任务验证后扩展只读工具和搜索实现 |
| O3 | 旧 `.doc/.ppt/.xls`、OCR、压缩包 | 首版不支持；按样本收集情况决定是否引入转换/OCR，单独立项 |
| O4 | 容量与成本假设 | 文档量级、单文件上限、并发分析数、Token/费用预算在 M2 前用样本压测定值 |
| O5 | 检索实现选型 | M0 用 DB 过滤/全文；M4 按实测决定是否引入 Lucene/FTS；不默认恢复向量链路 |
| O6 | 插件版本退役 | 启动校验禁止移除被启用实例/模板引用的版本；退役窗口与灰度策略实施前确认 |
| O7 | 旧知识库数据迁移与接口兼容 | 明确不在本能力范围；旧 `kb_*` 表与源文件只读保留，迁移另行立项 |
| O8 | 来源撤权信号 | 有信号即触发；无信号按定时重新校验授权，频率按来源能力配置 |
