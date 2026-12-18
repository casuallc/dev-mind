# CAP-119 知识收集与分析底座

> 能力 ID CAP-119 ｜ 分类 底座 ｜ 状态 **部分交付（M0 FR-01～06、M1 FR-07/08、M2 FR-10～15、M3 FR-16～19、M4 FR-20/FR-21 已交付，2026-12-09；FR-09 顺延 M1.1；前端交互经 CAP-120 重构；M5 FR-22/FR-23 已交付，2026-12-17；FR-24 已交付，2026-12-18）** ｜ 日期 2026-12-07
>
> 决策记录。
> - **知识线重建**：CAP-04/44/45/46/84/85/86/92/94 的知识库实现已于 2026-12-07 随 `devmind-knowledge` 整体删除（de3b8ea6），本能力是重建立项并取代上述知识能力；旧 `kb_*` 表、附件与源文件只读留档，数据迁移与接口兼容另行立项。
> - **吸收前两轮结论**：沿用 CAP-116「去向量、文档优先、适用性优先、AI 自主阅读」的判断，吸收 CAP-117 M1 的修订/生命周期/审核经验；不以补丁方式恢复旧模块。取舍依据见 [CAP-116 重做分析](../design/CAP-116-knowledge-rebuild-analysis.md) 与 [首轮资料盘点](../design/knowledge-source-inventory.md)。
> - **统一入口**：所有渠道经版本化收集网关进入，原件复用 CAP-32 附件存储；附件增加通用托管引用守卫，资料级权限不得被 `/api/attachments/{id}/raw` 旁路。
> - **资料级分析链**：来源只给推荐，实际链按资料修订和任务确定；结构化与 AI 插件按有序模板执行，AI 支持模型直连和 Agent Runner。
> - **本轮修订关闭评审 P0**：明确模块/前端归属与依赖、重排 M0 垂直切片、补资料级 ACL 与附件守卫、补适用性/多值分类/接收 inbox 数据模型、补全 API 与异步任务边界。
> - **实施前置**：M0 不依赖首个业务来源、AI 链和模板；M1 起的前置与开放项见 §10。
> - **M0 交付（2026-12-07）**：新模块 `devmind-knowledge` + 前端 `features/knowledge`（后台 `/admin/knowledge`，菜单组 `admin.knowledge`）落地 FR-01～06：统一接收网关 `/api/knowledge-ingest`（JSON/文件、幂等回执、修订链与异常）、CAP-32 附件托管与 `AttachmentReferenceGuard`、MD/TXT/PDF/DOCX/PPTX/XLSX 静态解析与章节定位、双维分类与主分类确认、证据绑定与适用性、草稿→提交→审核发布→归档、资料/结论授权、检索与章节阅读。关键验收登记为隔离回归用例 `knowledge-ingest-revisions`、`knowledge-analysis-chain`、`knowledge-evidence-access`、`knowledge-access-guard`（`python tests/e2e/run.py --suite regression --isolated`）。M1/M2 范围不变。
> - **M1 交付（2026-12-07）**：FR-07/08 落地——采集插件 SPI（`KnowledgeCollectionPlugin`：config-schema/连接测试/范围预览/拉取采集，实例钉住插件 ID+版本，启动校验）、来源实例管理（启停/分类映射/维护人/默认访问范围，配置或映射变化时显式 KEEP/RESET 游标策略，manual 内置来源保护）、凭据加密（`SecretCipher` 独立 domain `knowledge-source`，密文落库视图脱敏）、同步运行（devmind-task `knowledge.sync` 承载，`knowledge_source_run` 台账逐项结果，幂等键 `sync:<recordId>:<源修订|内容摘要>` 重放不重复，游标仅推进到最后连续确认条目，PARTIAL/FAILED 可重试）。O1 首个业务来源本轮暂不选定，FR-09 业务系统增量同步顺延 M1.1；E2E 由 `@Profile("e2e")` 配置驱动采集插件（`e2e-collect`，含 SECRET 凭据与失败模拟开关）验证全链路，登记用例 `knowledge-source-runs`。
> - **M2 FR-10 交付（2026-12-09）**：分析插件 SPI（`KnowledgeAnalysisPlugin`：类型/配置定义/输入产出/插件依赖）与注册表（启动期重复与非法类型快速失败），内置 `structure-basic`（规则结构整理）与 `ai-summary`（AI 摘要/分类建议/候选知识）插件；分析模板与版本表 `knowledge_analysis_template(_version)`（版本唯一 `(template_key, version)`），按已注册插件配置有序线性步骤（必填/超时/重试/AI 路由与端点）；草稿创建即校验插件注册、配置键、输入类型与插件依赖，发布时再校验结构并校验 AI 步骤可解析到可用对话端点（M2 仅 MODEL，Runner 留 M3；端点缺失/停用不静默降级）；已发布版本重复发布幂等，启动校验禁止升级后缺失被发布模板引用的插件版本。REST `/api/knowledge-ingest/analysis-plugins`、`/analysis-templates`、`/analysis-template-versions/{id}/publish`，写接口挂 `admin.knowledge.action.manage-analysis`；前端分析任务页提供模板列表、步骤编辑（插件/配置 JSON/超时重试/AI 端点）、版本发布与插件目录。登记用例 `knowledge-analysis-templates`。
> - **M2 FR-11 交付（2026-12-09）**：录入选链与任务固化——推荐接口仅返回与分类兼容的已发布版本，按内容类型命中数、业务领域命中数、发布时间倒序排序；提交可显式 `analysisTemplateVersionId`（草稿版本、分类不匹配即 400），手工提交未选链默认基础解析，自动收集仅在唯一最佳匹配时自动选链、歧义或未知类型回落基础解析；实际选链固化到 `knowledge_material_revision` 与 `knowledge_submission`，模板任务快照 `knowledge_analysis_run` + `knowledge_analysis_step_run`（分类、模板版本、插件配置、输入修订清单、步骤顺序/超时/重试），基础解析只记选链不建运行；`POST /material-revisions/{id}/analysis-runs` 重新选链新建运行、切换修订指针并保留历史，写审计 `RESELECT_ANALYSIS`。前端提交抽屉展示推荐链与命中维度，资料详情新增「分析链」页签（当前选链、运行历史、步骤快照、重新选链）。混合内容按章节选择专项步骤留待样本取得后（见 §10）。登记用例 `knowledge-analysis-selection`。
> - **M2 FR-12 交付（2026-12-09）**：顺序执行、失败恢复与产物——`KnowledgeAnalysisExecutionService` 作为编排器按 `step_order` 顺序执行，逐步落状态、尝试次数、输入指纹（内容摘要 + 插件 ID@版本 + 规范化配置的 SHA-256）、产物与失败原因；必要步骤失败即中断、余下步骤记 SKIPPED 并写明理由，非必要步骤失败记「非必要步骤执行失败」后继续后续步骤；运行级重试 `POST /analysis-runs/{id}/retry` 仅复位未成功步骤（保留累计尝试次数），已成功步骤按产物复用，重试预算按 `maxAttempts` 每次执行重新给满；异步调度复用 `devmind-task`（type=`knowledge.analysis`，任务级超时按步骤超时×尝试次数累加），提交后另起线程派发避免 afterCommit 阶段写库丢失；分析产物以 `artifact_type=ANALYSIS_STEP` + `step_run_id` 单独存储，基础解析读取与重试只认 `PARSED_TEXT` 不被污染。前端资料详情「分析链」页签对 FAILED/SKIPPED 运行提供重试按钮并保留成功步骤提示。登记用例 `knowledge-analysis-execution`。
> - **M2 FR-13 交付（2026-12-09）**：`ai-summary` 插件落地模型直连执行——经 `ModelEndpointProvider` 解析 CHAT 端点（步骤 `modelEndpointId` 优先且不回落到默认，否则平台默认；缺失/停用/非对话/mock 端点一律步骤失败），一次 `OpenAiCompatToolChat` 调用完成正文与结构化输出（工具 `emit_analysis` 优先，模型不支持工具时回落正文 JSON；不使用会截断的 `OpenAiCompatChat`）；步骤支持 `sectionRefs` 按基础解析 start/end 精确取章节（并以其为证据存在性白名单）与 `maxInputTokens` 预算，CJK 感知粗估，超预算直接失败并提示缩小章节/提高预算，正文不截断；结构化结果校验形状（summary/classification/candidates/pendingReview）、证据授权范围（修订必须等于本任务授权修订）与引用存在性（locator ∈ 目录 ref）；`knowledge_analysis_step_run` 新增 `ai_endpoint_id`/`ai_model`/`ai_params_json`（可空，`ddl-auto` 可直接加列），记录端点、模型、温度、预算、所选章节、输入字符/估算 Token、实际 usage 与结构化来源，视图与前端步骤表展示模型。登记用例 `knowledge-analysis-model`（success/章节选择/越权证据/无效引用/超预算/端点删除六场景）+ `AiSummaryPluginTest` 单测。
> - **M2 FR-14 交付（2026-12-09）**：内容理解与多资料分析——多资料任务支持 2~10 份授权修订，首项为主资料（分类兼容性按其判定），`AnalysisStepInput.materials` 携带每份修订的正文/目录/静态字段与 `parseError`；主资料可按 `sectionRefs` 精确取章节，其余资料全文参与，Token 预算按全部正文合计、超限失败不截断。`ai-summary` 输出摘要、分类建议、候选知识（含 applicability 与 needsVerification）、版本/环境差异（VERSION/ENVIRONMENT/OTHER）、同条件冲突、证据缺口与待核实项，证据可指向任一授权修订且 locator 必须属于该修订目录；解析失败的资料只记证据缺口/待核实，不伪造证据。AI 分类建议单独写入 `SUGGESTED` 分类行，不覆盖 ORIGINAL/CONFIRMED（静态值、AI 建议、人工确认分源保存）。读取输入前与步骤产物落库前均按任务发起人（`run.createdBy`，异步线程不复用线程上下文）重校验资料权限：无权限即任务失败，执行中撤权则丢弃产物不落库。新增 `POST /analysis-runs`（多资料创建）与 `GET /analysis-runs/{id}/result`（跨步骤聚合结果）；前端资料详情提供「多资料分析」入口与结果弹窗。登记用例 `knowledge-analysis-multi`。
> - **M2 FR-15 交付（2026-12-09）**：分析成果回流审核——`POST /analysis-runs/{id}/drafts` 将已成功任务的选中候选（下标列表，空=全部）生成为新知识草稿，每个候选一份新条目/草稿，绝不改写既有条目；草稿保留上游 `upstreamAnalysisRunId`、证据（材料修订 + 定位 + 引文）与授权输入修订清单 `upstreamInputRevisionIds`（落 `knowledge_item_revision.upstream_input_revision_ids_json`，修订复制时随行继承），AI 分类只写 `SUGGESTED` 行、AI 适用性 `confirmed=false`、候选的待核实标记映射为草稿 `needsVerification`。回流前重读任务结果并按任务发起人重校验每份授权输入；证据修订必须在任务授权清单内，否则 400，越界候选下标 400，未成功任务/无候选 409。草稿仍走 FR-05 提交—审核—发布：未人工确认主分类或（操作指南/参数配置/故障案例）适用版本时发布被 409 拦截；已发布修订再次保存草稿 409。重跑分析只新增运行、结果与草稿，不覆盖历史。前端资料详情结果弹窗支持勾选候选并「回流为草稿」。登记用例 `knowledge-analysis-flowback`。
> - **M3 FR-16 交付（2026-12-09；Runner 可用性校验已在 FR-17 交付）**：模板版本治理——版本状态机 `DRAFT → PUBLISHED → DISABLED`，版本行内容不可变；发布仅接受 DRAFT（已发布幂等、已停用 409 提示回退），停用仅接受 PUBLISHED（幂等，记 `disabled_by/disabled_at`），推荐与选链按最高 PUBLISHED 自动回落；回退以任一非草稿历史版本复制内容生成新的 PUBLISHED 版本（`note` 缺省记「回退自 vN」），同样走结构/端点发布校验且不改写历史；删除仅限 DRAFT/DISABLED，PUBLISHED（模板启用版本）与仍被 QUEUED/RUNNING 分析任务引用的版本 409 拒绝。试跑 `POST /analysis-template-versions/{id}/trial` 支持任意状态版本，取 1~10 份可读样本修订按选择顺序（首项为主资料）同步执行一次，产物按 `SOURCE_TRIAL` 落库但不进入资料修订分析历史；失败以 FAILED 结果返回而不报 500；响应含样本输入、聚合产物与相对当前启用版本的差异（范围变更标记 + 步骤级 ADDED/REMOVED/CHANGED/UNCHANGED 与变更字段）。前端模板详情提供试跑/停用/回退/删除操作与试跑结果（输入/产物/差异）展示。登记用例 `knowledge-template-governance`。
> - **M3 FR-17 交付（2026-12-09）**：AI 步骤 Agent Runner 后端——`ai-summary` 插件按步骤 `aiRoute`（MODEL / RUNNER）分派，RUNNER 经 `OneShotAgentRunner`（`SessionOneShotRunner`）走平台默认 Agent 节点 one-shot 会话（权限模式 plan，只读、不读写文件、不调工具）；服务端把授权资料（目录 ref + 正文）、输出 Schema 与 FR-13 证据规则内联进 prompt，按 `maxInputTokens` 预算校验，超限即失败并要求缩小章节（正文不截断）；结果取 EOF 正文 JSON（容忍代码围栏），仍按 FR-13 校验形状、证据授权范围与目录引用。步骤新增可空列 `ai_session_id`（`ddl-auto` 自动加列）记录会话 ID，参数快照记 `route/sessionId/timeoutSeconds/structuredVia`，模型直连的 `ai_endpoint_id`/`ai_model` 为空；Runner 未装配、节点不可用或超时一律步骤失败，不自动切回模型直连。模板发布前校验 Runner 能力已装配且平台默认节点在线（补齐 FR-16 发布校验），同一步骤不允许 RUNNER 与模型端点并存。前端模板步骤编辑支持路由选择，试跑与资料分析结果展示路由与 Runner 会话 ID。登记用例 `knowledge-analysis-runner`（发布门禁/one-shot 执行/会话可回溯/FR-13 校验）。
> - **M3 FR-18 交付（2026-12-09）**：输入指纹复用与受影响重算——指纹分量固定为资料修订 ID 与内容摘要、插件 ID@版本、提示词版本、模板版本、步骤配置、AI 端点/模型（模型直连记端点 ID+模型+baseUrl，Runner 记路由）、基础解析产物摘要、上游产物哈希与授权输入（修订、访问模式、敏感级、项目）及调用身份，键序规范化后 SHA-256；成功步骤另存规范化 `outputs_json`，供下游指纹与跨任务复用。执行前按指纹查历史 SUCCEEDED 步骤，命中且产物存在即复制产物与执行快照（端点/模型/参数/会话 ID/输出）并记 `reuse_source_step_run_id`，不执行插件、不计尝试；复用前与产物落库前均按任务发起人重校验授权，权限变化即使内容未变也失效。配置/版本/提示词/上游等任一变化即重新执行，并按分量对比写 `invalidated_reason`（如「输入指纹变化（模板版本、步骤配置），重新执行」），重试时保留既有理由；步骤视图与前端步骤表新增「复用 / 失效」列。登记用例 `knowledge-analysis-fingerprint`。
> - **M3 FR-19 交付（2026-12-09）**：批量与多资料任务——`knowledge_analysis_batch` + `knowledge_analysis_batch_item` 台账，一次批量选择资料（`materialIds`，按各自最新修订）或指定修订（`revisionIds`）发起同一已发布模板版本的分析；发起阶段逐项预校验，不可读/不存在/无可用修订/分类不兼容的条目直接记 SKIPPED 并写明原因，可执行条目入 PENDING 后经 devmind-task（type=`knowledge.analysis.batch`，任务超时按配置钳制 60s～2h）执行。逐项状态 PENDING/RUNNING/SUCCEEDED/FAILED/SKIPPED，每项记录分析运行 FK、尝试次数、原因与起止时间；批量状态 QUEUED/RUNNING/SUCCEEDED/PARTIAL/FAILED——部分成功即 PARTIAL（说明含「部分失败：成功 X/N（失败 F，跳过 S）」），零成功即 FAILED，绝不把部分失败包装成全量成功；全部条目在发起前被跳过时直接 FAILED 不派发任务。并发数可配（默认 2、上限 8，超出 400）以有界虚拟线程信号量执行，单任务额度 `analysisBatchMaxItems`（默认 50）可配；任务取消/超时后剩余条目记 SKIPPED 并写明原因。重试支持指定 `itemIds` 逐项重试或空=全部失败/跳过条目重试，仅复位未成功条目并保留尝试次数累计；排队/执行中批次 409 拒绝重试，SUCCEEDED 条目不可重试。批次创建人（或管理员）可见，他人访问 404；异步执行按批次创建人建立运行并逐项重校验读取权限。REST `/analysis-batches`（列表/创建/明细/重试），前端分析任务页新增「批量分析」抽屉：任务列表展示状态、进度（成功/失败/跳过/待执行）、说明与可重试状态，明细弹窗展示逐项清单（资料、状态、原因、分析运行与产物入口、尝试次数），支持逐项与整体重试，排队/执行中每 4s 轮询。登记用例 `knowledge-analysis-batch`。
> - **M4 FR-20 交付（2026-12-09）**：扩展采集渠道——`link/1` 链接采集插件（HTML 转 Markdown 登记、ETag 作源修订号、`allowedHosts` 清单校验重定向与实际目标、跳清单外主机逐项预失败、凭据走 FR-07 SECRET 受控配置）与 `dir/1` 目录采集插件（相对路径游标、格式白名单、递归、单文件大小上限逐项预失败、删除后重试从连续确认位置续跑、重放幂等不产重复修订），两者统一复用 FR-08 原件/修订/游标/失败语义，配置界面提供连接测试、范围预览与运行状态。对话转草稿：common 新增 `ChatTranscriptProvider` SPI（chat 模块实现，仅暴露 user/assistant 非空正文），知识模块新增 `GET /chat-transcripts`（仅本人清单）、`GET /chat-transcripts/{chatId}`（本人或管理员，他人 404）与 `POST /chat-drafts`；贡献者勾选消息并填写已确认结论转草稿，草稿恒为待核实（无原文证据），溯源（`knowledge_item_revision.upstream_chat_id` + `upstream_chat_seqs_json`，可空加列随 `ddl-auto` 演进）写入修订并随修订复制随行继承，所选 seq 必须是该会话流水子集（清单外/空选 400，上限 200 条）；前端审核发布页新增「对话转草稿」抽屉（选会话、勾选消息、一键填入结论），详情页展示来源会话与所选消息序号。来源撤回/撤权信号接入 FR-09 收敛复核随 FR-09 顺延。登记用例 `knowledge-link-collect`、`knowledge-dir-collect`、`knowledge-chat-draft`。
> - **M4 FR-21 交付（2026-12-09）**：组合检索与权限化知识输出——`GET /knowledge-ingest/search` 的关键字改为可选（空关键字至少一个筛选非空，全空 400），新增 `kind`（MATERIAL/ITEM，空=两者）、`domain`/`contentType`（匹配修订分类编码）、`product`/`version`/`env`（只作用于条目适用性明细，EQ/IN/RANGE/ALL 匹配、维度无明细=未声明不命中，未知不等于通用）、`sourceId`（只作用于资料，SQL 预过滤）、`status`（资料 ACTIVE/ARCHIVED、条目 DRAFT/PENDING_REVIEW/PUBLISHED/ARCHIVED，空各自取默认，非法值 400）组合筛选；关键字空时命中不产摘要，条目命中返回适用性摘要。条目候选默认走已发布指针路径，其余状态按修订取每条目最新并去重，权限逐命中实时校验（资料级 ACL / 条目结论授权或证据可读交集），版本区间按数字分段比较（2.0-3.0 含端点、3.0.1 不命中）。权限化知识输出：common 新增 `PublishedKnowledgeProvider` SPI（文档/问答/方案生成等下游经 `ObjectProvider` 探测，缺席按无命中降级），知识模块实现按指定操作者检索经授权的已发布知识（走已发布指针路径，权限失败关闭），命中返回分类编码与适用性摘要，证据位置（资料修订 + 定位类型 + 定位值）仅在证据可见时随命中返回；条件全空返回空清单，limit 钳制 1～100（缺省 20）。检索前端新增筛选栏（类型/业务领域/内容类型/状态/来源实例/产品/版本/环境），条目命中展示适用性摘要。实测规模下沿用 DB 过滤未引入 Lucene/FTS（见 §10 O5）。登记用例 `knowledge-combined-search`。
> - **M5 交付（2026-12-17）**：补删除能力——此前条目与分析运行只有归档/历史留存路径，草稿误建、试运行结果等垃圾数据无法清理。FR-22 知识条目删除：`DELETE /item-revisions/{id}`（DRAFT 修订作者/审核人/ADMIN 可删，ARCHIVED 审核人/ADMIN 可删，PENDING_REVIEW 须先退回、PUBLISHED 任何角色 409）与 `DELETE /items/{id}`（条目下无 PUBLISHED/PENDING_REVIEW 修订时级联删除全部修订、分类挂接、适用性明细、证据、结论授权与双向关系行，最后一个修订删除后条目行随删不留空壳），条目状态按剩余修订重推导并重指 `current_published_revision_id`，`latest_revision_no` 保持高水位不复用；删除整体事务包裹并写 `knowledge_access_audit`（DELETE）。FR-23 分析运行删除：`DELETE /analysis-runs/{id}`，终态（SUCCEEDED/FAILED/SKIPPED）可删，QUEUED/RUNNING 409；被回流草稿上游、批次台账、资料修订当前选链指针引用的运行 409 并指明引用方；其他运行步骤的 `reuse_source_step_run_id` 指向被删步骤时置空降级不阻塞；级联删除步骤执行行与 `artifact_type=ANALYSIS_STEP` 产物。创建人本人或持 `admin.knowledge.action.manage-analysis` 管理员可删，非创建人无管理授权按 404（审计 ACL_DENY）；该端点刻意不登记 API 权限目录（创建人可能仅有贡献权限），授权在服务层收口。前端知识库列表（草稿条目行删除）、条目详情（删除修订/删除条目）与资料详情分析链页签（终态运行删除）补删除入口。登记用例 `knowledge-item-delete`、`knowledge-analysis-run-delete`。

## 1. 目的

服务小公司在中间件安装、运维、培训、产品介绍、投标、投标参数维护和开发知识共享方面的持续积累。将内部文档、外部资料、现场经验、业务记录和 AI 对话转为可查找、可核验、可更新的知识资产。首阶段覆盖收集、加工、分析、审核及发布闭环，为后续文档、问答和方案生成提供带版本与出处的依据。

**边界**：本能力不是通用文档编辑器（CAP-03），不是正式问答产品，不承担旧知识库数据迁移与接口兼容。旧模块的解析、索引、分块资产不默认复用；是否复用按 §3 逐项判断。

**成功标准**：用户能手工检索资料、核对版本和环境、定位具体修订及章节，并以原文证据创建和发布知识。M0 使用 [首轮资料盘点](../design/knowledge-source-inventory.md) 的现有样本验证人工工作流，另用缺证样本验证待核实状态。多资料 AI 分析自 M2 起验收。

## 2. 功能需求

### M0 最小闭环（先验证价值）

- **FR-01 手工提交与统一接收网关**。文件上传和结构化表单经网关提交；协议必填协议版本、来源类型与实例、原记录 ID、原始内容及格式、提交或同步身份、经校验的访问范围。手工入口可由网关分配记录 ID。协议统一承载原始链接、来源修订与更新时间、采集时间、维护人、标题、业务领域、知识内容类型、标签和适用条件。两个分类维度均允许暂缺并分别标记待确认，版本或环境未知时保留未知状态。提交携带幂等键，同一来源身份以相同请求重试时返回已有修订，同键异请求返回冲突。接收回执须在原件、资料修订及接收记录均可靠登记后返回。资料修订判定沿用 FR-08，M0 先覆盖手工提交及重试。
- **FR-02 原件、格式与托管附件**。文件原件复用 CAP-32 `AttachmentStore`，在资料修订中关联 `attachmentId`；结构化记录和文本保存收集快照，网页保留原 URL 和抓取快照，对话保留所选内容与原消息引用。首版允许 `.docx`、`.pdf`、`.pptx`、`.xlsx`、`.md`、`.txt`；旧 `.doc/.ppt/.xls` 首版明确拒绝，转换路径见 O3。网关校验后缀、实际内容、大小及处理额度；沿用附件当前单件限制，页数、解包规模及表格单元格上限以样本压测定值。受支持格式中的图片、扫描页和不可解析区域须标记为待转写或部分解析，保留原始位置。
  **托管约束**。知识原件是受管附件。新增 common SPI `AttachmentReferenceGuard`，覆盖列表、元数据、`/raw`、更改共享范围及全部删除路径。托管标记随附件登记持久化，授权守卫不可用时拒绝访问。通用 `AttachmentContentResolver.resolve`、`resolveAny`、`meta` 对托管附件返回空结果。知识网关在校验当前用户或分析任务对具体资料修订的权限后，使用携带该授权上下文的内部接口读取原件或元数据。多个守卫负责同一资产时取允许范围的交集。未授权读取按 404 处理，历史引用有效期间拒绝删除，过期清理跳过托管原件并记录原因。
- **FR-03 静态加工**。按内容格式选择解析器，保存可阅读正文和稳定原文定位。DOCX 保留章节与表格，PDF 保留页码，PPTX 保留页号与可读备注，XLSX 保留表头、工作表、单元格及单位，MD/TXT 保留标题层级或行号。解析、直接字段提取、来源映射、规范化及规则校验均可作为结构化分析步骤执行。保留标题、分类、版本等字段的原始值、提取或映射值及出处。解析器设置超时、页数/单元格/解包大小上限，失败可重试，不阻塞接收回执。
- **FR-04 双维度分类与适用性**。业务领域和知识内容类型各自使用平台维护的稳定编码。采集插件可分别提交原分类或映射建议，原始值保留。资料级分类可多值，一份资料可覆盖多个领域或内容类型；每条知识独立确认主业务领域和主内容类型，供归属、筛选及专项分析。来源渠道、文件格式、产品与适用条件分别登记。适用性包含产品及别名、产品版本、操作系统及架构、部署方式、项目或环境；按内容类型扩展源版本与目标版本、测试条件、规格或许可、受众及依赖版本。区分文档修订和产品版本，支持精确版本、明确版本集合、有证据的版本范围和未知状态；未知不等于通用。适用性按维度落规范化明细并关联证据，不以整块 JSON 代替可查询字段。跨版本手册可保存一份原件，并产出各自定位到相关章节的知识条目。
- **FR-05 审核、发布与证据**。贡献者在已授权的资料修订上选择章节、页码或单元格，填写结论、分类和适用条件，创建首条知识草稿并绑定证据。允许保存草稿、显式提交审核，审核人可退回、发布或归档。发布知识须确认两维分类。版本敏感的安装、升级、回退和参数条目需确认适用版本或有证据的范围。缺证时草稿标记待核实，补足证据后方可发布。重复、补充、并存、替代及冲突关系保留双方证据，替代关系由审核人确认。新资料修订触发受影响知识复核，已发布记录的历史引用继续指向原修订。已确认的分析成果可作为新草稿回流并保留上游证据。未发布内容仅在满足资料访问权限的作者、审核人和 ADMIN 范围内可见，越权按 404 处理。
  **生效范围**。条目发布时固化证据范围交集 `effective_scope_snapshot` 供审计，读取时仍执行 §7 的实时权限校验。敏感级取来源最高值，项目维度复用 CAP-62 `ProjectAccessChecker`，未声明范围的来源按 `RESTRICTED` 处理。扩大结论的可见范围按 §7 单独审核和授予。
- **FR-06 基础查找与证据阅读**。支持组合筛选业务领域、知识内容类型、产品、产品版本、来源、环境及状态，并以标题、目录和正文定位资料，再读取命中的完整章节。首版用 DB 过滤/全文能力，索引为可重建的派生数据；返回结果保留权限与证据位置，为后续应用提供经授权的已发布知识及其修订。所有读取经 `KnowledgeAccessGateway`，不得由 Controller 直查 Repository。章节读取设大小/Token 上限，超限分页，不静默截断。

#### 首版分类字典与专项插件映射

| 业务领域 | 主要内容 |
|---|---|
| 产品知识 | 自研产品功能、技术参数、版本特性、产品限制 |
| 研发知识 | 架构设计、技术选型、接口设计、研发规范 |
| 基础技术知识 | Kafka、Redis、MySQL、Linux 等第三方技术 |
| 实施交付知识 | 安装部署、系统集成、环境配置、升级迁移 |
| 运维故障知识 | 故障排查、性能调优、监控、应急处理 |
| 测试质量知识 | 性能测试、兼容性测试、国产化适配 |
| 售前投标知识 | 技术应答、投标素材、竞品分析、投标决策 |
| 项目行业知识 | 客户案例、行业需求、项目经验 |

| 知识内容类型 | 内容示例 | 建议专项分析插件 |
|---|---|---|
| 概念原理类 | 技术原理、运行机制 | 概念提取 |
| 操作指南类 | 安装部署、升级迁移 | 操作步骤与前置条件提取 |
| 参数配置类 | 配置参数、配置文件 | 参数与约束提取 |
| 故障案例类 | 故障现象、解决方法 | 现象、原因与解决方案提取 |
| 架构方案类 | 技术架构、高可用方案 | 架构、组件与依赖分析 |
| 规范标准类 | 研发规范、技术标准 | 规则与约束提取 |
| 测试验证类 | 性能报告、兼容性报告 | 指标、环境与结论提取 |
| 产品能力类 | 功能说明、产品特性 | 功能与能力边界提取 |
| 需求条款类 | 招标要求、客户需求 | 条款与响应条件提取 |
| 经验决策类 | 技术选型、项目复盘 | 决策依据、风险与经验提取 |
| 参考资料类 | 官方文档、技术参考资料 | 内容摘要、来源与适用性分析 |

M0 初始化两套分类字典，M2 起用内容类型推荐已注册的专项插件。Kafka 安装步骤和配置参数可以同属实施交付知识，分别归操作指南类和参数配置类。多个版本可使用相同分类组合，各自保留版本适用性和原文证据。培训资料按主题归入业务领域，按讲义、实验手册等实际内容选择类型。

### M1 统一收集网关与增量来源

- **FR-07 采集插件与来源实例**。通过 SPI 注册插件，管理员可为同一插件配置多个来源实例，设置启停、连接凭据引用、采集范围、触发方式、分类映射、维护人及可见范围。首批接入文件上传、经验或结构化表单录入（M0 已交付），以及一个业务系统增量来源。指定链接、目录或订阅自动采集和 AI 对话转草稿在 M4 接入。同步实例支持连接测试、范围预览、游标、运行记录及失败重试。来源身份或范围变化时显式确认游标处理方式。凭据引用复用 common `SecretCipher`（独立 domain），密文落库、日志脱敏。插件实现随服务部署，来源实例与已发布模板钉住插件 ID+版本；启动校验禁止移除仍被启用的实例/模板引用的插件版本。
- **FR-08 资料修订、判重与可靠接收**。按来源实例和原记录 ID 识别资料。有可靠源修订号时，以资料和源修订号判重。相同源修订号对应不同内容时记录异常并保留待核查。新的源修订号始终登记新修订，即使内容相同。无源修订号时，先按提交幂等键识别重试，再串行比较该资料当前修订的内容摘要。连续相同内容复用当前修订，内容变化追加本地修订，允许 A → B → A。已确认的旧请求重放仍返回原接收结果。内容摘要可用于复用符合权限和处理条件的产物。增量游标仅推进至连续确认的位置。附件落盘与数据库事务之间通过补偿和孤儿清理处理部分失败。唯一索引覆盖来源资料身份、资料本地修订号、可靠源修订号及来源实例下的提交幂等键，内容摘要使用普通索引。
- **FR-09 业务系统增量同步**。首个业务来源在 M1 启动前选定（O1），实现映射、游标、定时/手动触发、范围预览、失败重试和逐项结果。同步必须经统一网关，不得直写资料表。来源撤回或撤权有信号时触发访问收敛与复核；无信号时定时重新校验授权。首个来源未按时选定则 M1 只交付插件框架与文件/表单路径，业务同步顺延到 M1.1，不阻塞 M2。

### M2 分析链（单 AI 后端）

- **FR-10 分析插件与线性模板**。分析 SPI 支持结构化和 AI 两类插件。管理员以已注册插件配置有序模板，包括步骤、版本、输入输出、启停条件、超时、重试和 AI 执行配置；M2 只要求线性模板的创建、版本化与发布，试跑、停用、回退和运行时动态发布在 M3。发布时检查步骤依赖、输入类型和执行端能力。新增插件实现随服务部署，不在 M2 做插件热加载。
- **FR-11 录入选链与任务固化**。录入表单分别展示业务领域和知识内容类型，并以内容类型优先推荐分析链模板及专项插件，业务领域、格式和适用条件用于缩小候选范围。贡献者可选兼容链或仅基础解析。混合内容可按章节选择相应专项步骤，实际执行顺序由已发布模板决定。自动收集按来源规则及双维度分类匹配默认链，类型未知或匹配不明确时基础解析后进入待选队列，可提示 AI 建议类型供确认。实际选链落到资料修订和本次提交记录。任务固化所选分类、模板版本、插件配置及授权输入修订清单。重新选链可基于同一修订发起新任务并保存历史结果。
- **FR-12 顺序执行、失败恢复与产物**。编排器按固定顺序执行，逐步持久化输入指纹、产物、状态、尝试次数和失败原因。必要步骤失败时暂停依赖步骤，非必要步骤跳过须记录理由。相同输入及配置的成功步骤可复用，失败后从受影响步骤重试；M2 先做同任务内重试与复用，跨任务指纹复用和受影响重算在 M3。批量或多资料分析记录实际读取、成功、失败和跳过的清单。异步调度复用 `devmind-task` 的 `AsyncTaskHandler`（type=`knowledge.parse`/`knowledge.analysis`），任务框架负责调度、租约和运行级重试，知识模块负责步骤状态与产物；不新建统一 Job 表。devmind-task 是底座模块，按其 `api` 包做编译依赖属平台既成例外；若后续 SPI 上移 common 则同步切换。
- **FR-13 模型直连与结构化结果**。同一 AI 插件定义统一输入、提示词和结构化输出；M2 只接模型直连，Runner 在 M3。模型调用使用 `ModelEndpointProvider` 定位 CHAT 端点，正文走 `OpenAiCompatChatStream`（完整正文、看门狗），需要函数/结构化输出时走 `OpenAiCompatToolChat`；不得使用仅用于连接测试、会截断的 `OpenAiCompatChat`。任务记录端点、模型与调用参数。步骤声明输入修订/章节选择器和 Token 预算，超预算要求缩小范围或失败并给出可操作错误，不静默截断。结构化校验输出形状、引用存在性和授权范围；端点缺失/停用即步骤失败，不静默降级。
- **FR-14 内容理解与多资料分析**。AI 使用正文、目录和静态字段，按要求读取完整章节及表格上下文，生成摘要、分类建议、候选知识、适用条件、差异、冲突及证据缺口。候选结论携带资料修订和章节、页码或单元格。汇总区分版本或环境差异与同条件冲突，缺证、解析失败或版本未知时标记待核实。静态值、AI 建议与人工确认值分别保存。AI 仅获得任务授权的最小材料，读取前和产物落库前均重新校验资料权限。
- **FR-15 分析成果回流审核**。已确认的分析成果可作为新草稿回流，保留上游 `analysis_run`、证据和授权输入清单。草稿走 FR-05 的审核发布；已发布条目修订不可改写，重跑分析只新增结果和草稿，不覆盖历史。

### M3 模板治理、Runner 双后端与恢复增强

- **FR-16 模板版本治理**。支持草稿、试跑、发布、停用与版本回退；已注册能力的流程配置可运行时发布。版本不可变，回退生成新的发布版本；被运行中任务或启用模板引用的版本禁止删除。试跑展示样本输入、产物和与现版本的差异。发布时检查步骤依赖、输入类型、模型端点和 Runner 可用性（Runner 可用性随 FR-17 的执行后端落地）。
- **FR-17 Agent Runner 后端**。同一 AI 插件可按显式配置改走 `OneShotAgentRunner`；服务端准备授权材料并内联到 prompt，遵守单次输入预算，超出则要求按章节选择；Runner 只读（plan）执行，记录会话 ID，结果按 FR-13 校验。Runner 不可用/超时即步骤失败，不自动切回模型；后端切换在任务记录中体现。按需查阅章节的 Runner 工具另接只读访问层（O2），首版不交付。
- **FR-18 输入指纹复用与受影响重算**。输入指纹包含资料修订 ID 与内容摘要、插件 ID/版本、模板版本、配置哈希、提示词版本、AI 端点/模型、上游产物哈希，以及授权输入的范围和敏感级。全部一致才复用；权限变化即使内容未变也必须失效。上游产物、配置或版本变化时重新执行受影响的后续步骤，并记录失效原因。
- **FR-19 批量与多资料任务**。支持批量选择资料/修订发起分析，逐项记录读取、成功、失败、跳过及原因；失败项可单独重试；并发数和单任务额度可配。部分失败不得包装成全量成功，汇总页必须显示清单。任务列表展示进度、产物和可恢复状态。

### M4 扩展渠道与检索

- **FR-20 扩展采集渠道**。链接插件处理经授权的网页和内部 Wiki。目录或订阅插件支持自动采集。对话插件允许贡献者选择消息和已确认结论转草稿。业务同步及批量采集统一复用原件、修订、游标及失败语义。配置界面展示试跑结果及接收和处理状态。外部采集校验重定向与实际目标，凭据复用 FR-07 的受控配置。来源撤回/撤权信号接入 FR-09 的收敛与复核。
- **FR-21 组合检索与权限化知识输出**。支持按业务领域、内容类型、产品、版本、来源、环境、状态组合筛选，按标题、目录、正文定位资料并读取完整章节；索引为可重建派生数据，权限和证据位置随结果返回。为后续文档、问答和方案生成提供经授权的已发布知识及修订。M4 根据实测数据决定是否引入 Lucene/FTS；不因检索需要恢复向量链路（CAP-116 结论）。

### M5 生命周期治理（删除）

- **FR-22 知识条目删除**。草稿修订（DRAFT，含被退回后回到 DRAFT 的修订）可由作者本人、审核人或 ADMIN 删除；条目级删除要求该条目下不存在 PUBLISHED 与 PENDING_REVIEW 修订（即全部修订均为可删状态时）级联删除全部修订、分类挂接、适用性明细、证据、结论授权与关系行。PENDING_REVIEW 修订须先退回为草稿方可删除；PUBLISHED 修订任何角色不可删除（含 ADMIN），保持 FR-05「发布即留痕、不可改写」语义，下线仍走归档；ARCHIVED 修订/条目可由审核人或 ADMIN 删除。删除修订时以该修订为源或目标的 `knowledge_relation` 行一并删除；条目下最后一个修订删除后条目行随删，不留空壳。删除动作写入 `knowledge_access_audit`（动作 DELETE，记录删除人与修订范围）；删除后该条目的历史引用（其他条目证据指向其资料修订的不受影响）按 404 处理。删除须整体事务包裹，部分失败回滚不留半删状态。
- **FR-23 分析运行删除**。终态（SUCCEEDED/FAILED/SKIPPED）分析运行可由创建人本人或持有 `admin.knowledge.action.manage-analysis` 的管理员删除，级联删除步骤执行行与 `artifact_type=ANALYSIS_STEP` 产物；QUEUED/RUNNING 运行 409 拒绝。被以下任一方引用的运行 409 拒绝并说明引用方：已回流草稿的上游（`knowledge_item_revision.upstream_analysis_run_id`，保住 FR-15 追溯链）、批次台账（`knowledge_analysis_batch_item.analysis_run_id`，批次历史不随运行删除改写）、资料修订当前选链指针（`knowledge_material_revision.analysis_run_id`，须先经 FR-11 重新选链切走指针）。其他步骤的指纹复用来源（`reuse_source_step_run_id`）指向被删步骤时该引用置空，复用记录降级为「来源已删除」，不阻塞删除。删除动作写审计；试跑产物（SOURCE_TRIAL）不进入资料修订分析历史，随其运行删除一并清理。
- **FR-24 分析模板删除**。持有 `admin.knowledge.action.manage-analysis` 的管理员可删除整个分析模板，级联删除其全部版本；模板下仍有已发布版本时 409 拒绝（须先停用，保持 FR-16「已发布不可删」语义），任一版本被排队/执行中分析任务引用时 409 拒绝并指明版本；历史已完成运行引用的版本快照随模板一并删除，口径与单版本删除一致（只挡 QUEUED/RUNNING）。删除须整体事务包裹，不留半删状态。前端「AI 分析」页签模板列表提供删除入口（操作列，确认弹窗说明级联范围）。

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
| `devmind-attachment` | 在列表、元数据、`/raw`、改共享范围及全部删除路径调用 `AttachmentReferenceGuard`。通用内部解析接口排除托管附件，另提供校验知识授权上下文的读取接口 |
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
| `AttachmentReferenceGuard` | common 模块 | `isManaged`、`canRead`、`canDelete`、`canChangeScope`。attachment 以 `ObjectProvider` 收集，知识模块实现。内部托管读取校验附件、资料修订、用户或任务及读权限 |

## 5. 数据模型

以下为逻辑表结构。关系数据落平台数据库，单机生产可使用 PostgreSQL。文件原件落现有附件存储，大型解析产物可存为受控附件。知识数据独立建表，旧 `kb_*` 表不读写。持久化遵循 CLAUDE.md 的 `@Lob`/`@JdbcTypeCode` 与 Jackson 3 约定。

| 逻辑表 | 主字段及约束 |
|---|---|
| `knowledge_source_instance` | `id` PK；插件 ID/版本、来源标识、配置版本、凭据引用、规则、状态、游标、维护人、可见范围。唯一 `(plugin_id, source_key)` |
| `knowledge_source_run` | `id` PK；来源实例 FK、配置快照、触发方式、游标前后值、状态、逐项接收和失败记录、起止时间 |
| `knowledge_submission` | `id` PK；来源实例 FK、`submission_key`、请求指纹、协议版本、原记录 ID、源修订、内容摘要、提交身份、访问范围快照、状态（RECEIVED/VALIDATED/REGISTERED/PENDING_REVIEW/REJECTED）、资料/修订 FK、错误、接收时间。`(source_instance_id, submission_key)` 唯一 |
| `knowledge_material` | `id` PK；来源实例 FK、原记录 ID、维护人、访问模式、敏感级、项目 FK（可空）、状态。唯一 `(source_instance_id, source_record_id)` |
| `knowledge_material_revision` | `id` PK；资料 FK、本地修订号、可靠源修订号（可空）、内容摘要、原件 `attachmentId`（可空）、内容快照、源位置、采集时间、来源字段、选链记录、解析状态。`(material_id, revision_no)` 和 `(material_id, source_revision)` 唯一，内容摘要使用普通索引 |
| `knowledge_material_grant` | `id` PK；资料 FK、主体类型（USER/DEPT/ROLE/PROJECT）、主体 ID、权限（READ/REVIEW/MANAGE）、授权人、时间。唯一 `(material_id, subject_type, subject_id, permission)` |
| `knowledge_material_revision_domain` / `_content_type` | 修订 FK、分类编码、值来源（ORIGINAL/SUGGESTED/CONFIRMED）、是否主分类；修订+编码+值来源唯一，支持多值 |
| `knowledge_ingest_anomaly` | `id` PK；来源实例、原记录 ID、源修订、已有修订 FK、来件摘要、详情、状态、时间 |
| `knowledge_artifact` | `id` PK；资料修订或步骤执行 FK、产物类型、结构版本、正文或受控文件引用、原文定位、输入指纹、时间 |
| `knowledge_business_domain` / `knowledge_content_type` | 编码唯一、名称、启停状态；平台维护的稳定分类 |
| `knowledge_analysis_template` / `knowledge_analysis_template_version` | 模板标识；版本 FK、支持的内容类型/业务领域、有序步骤、插件版本、配置、发布状态（DRAFT/PUBLISHED/DISABLED）、发布人/时间、停用人/时间。唯一 `(template_key, version)` |
| `knowledge_analysis_run` | `id` PK；资料修订 FK、授权输入修订清单、模板快照、状态、创建人、起止时间、错误 |
| `knowledge_analysis_step_run` | `id` PK；运行 FK、步骤序号、插件 ID/版本、配置快照、AI 路由/指定端点、实际调用端点/模型/参数快照、Runner one-shot 会话 ID、输入指纹（含分量快照 JSON）、输出快照、失效原因、复用来源步骤 FK、状态、尝试次数、产物 FK、错误、起止时间 |
| `knowledge_analysis_batch` | `id` PK；批次名称、模板/模板版本 FK、并发数、状态（QUEUED/RUNNING/SUCCEEDED/PARTIAL/FAILED）、总数/成功/失败/跳过计数、创建人、起止时间、错误；按创建人与状态查询 |
| `knowledge_analysis_batch_item` | `id` PK；批次 FK、序号、目标资料/修订 FK（修订可空）、状态（PENDING/RUNNING/SUCCEEDED/FAILED/SKIPPED）、原因、分析运行 FK（可空）、尝试次数、起止时间；批次与状态普通索引 |
| `knowledge_product` / `knowledge_product_version` | 产品、别名及产品下唯一的版本标识；`(product_id, version_label)` 唯一，保留归一化排序键 |
| `knowledge_item` | `id` PK；主业务领域、主知识内容类型、产品 FK（可空）、状态、当前发布修订 FK、创建人、时间 |
| `knowledge_item_revision` | `id` PK；条目 FK、修订号、结构化结论、适用性摘要、生效范围快照、敏感级、审核状态/人/时间、发布时间、上游分析运行 FK、上游授权输入修订清单（JSON）、对话转草稿溯源（来源问答会话 ID + 所选消息 seq 清单 JSON，可空）。唯一 `(item_id, revision_no)` |
| `knowledge_item_revision_domain` / `_content_type` | 条目修订 FK、分类编码、值来源、是否主分类；支持多值 |
| `knowledge_item_applicability` | `id` PK；条目修订 FK、维度（PRODUCT/VERSION/OS/ARCH/DEPLOY/PROJECT/ENV/SOURCE_VERSION/TARGET_VERSION/TEST_CONDITION/SPEC/LICENSE/AUDIENCE/DEPENDENCY）、操作符（EQ/IN/RANGE/ALL/UNKNOWN）、值/起止/单位、证据 FK、确认人/时间 |
| `knowledge_item_grant` | `id` PK；条目修订 FK、已审核可共享结论、主体类型/ID、授权人、状态、时间及失效原因。仅授予本修订的审核结论 |
| `knowledge_evidence` | `id` PK；条目修订 FK、资料修订 FK、产物 FK（可空）、定位类型（SECTION/PAGE/CELL/LINE）、定位值、引文、时间 |
| `knowledge_relation` | `id` PK；源/目标条目修订 FK、关系类型（DUPLICATE/SUPPLEMENT/PARALLEL/SUPERSEDE/CONFLICT）、状态（PROPOSED/CONFIRMED/REJECTED）、双方证据 FK、确认人/时间 |
| `knowledge_access_audit` | `id` PK；主体、资源类型/ID、动作、允许/拒绝、原因、时间；由访问网关统一写 |

- 普通唯一索引不使用部分唯一约束，避免 H2/PG/MySQL 与 `ddl-auto=update` 语义差异。
- **存量环境升级 M1 须手工补列**：`knowledge_source_instance.trigger_mode` 为 M1 新增的 `NOT NULL` 列，PG 上 `ddl-auto=update` 对非空表加无默认值 NOT NULL 列会失败（contains null values），随后启动查询炸 `column ... does not exist`（2026-12-08 194 实例实踩）。升级前手工执行：`ALTER TABLE knowledge_source_instance ADD COLUMN IF NOT EXISTS trigger_mode varchar(16); UPDATE knowledge_source_instance SET trigger_mode='MANUAL' WHERE trigger_mode IS NULL; ALTER TABLE knowledge_source_instance ALTER COLUMN trigger_mode SET NOT NULL;`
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
| 配置、试跑、发布、停用、回退、删除分析链版本 | `GET/POST /analysis-templates`，`GET /analysis-templates/{id}`，`DELETE /analysis-templates/{id}`（FR-24 模板级删除，级联全部版本），`POST /analysis-templates/{id}/versions`，`GET /analysis-templates/{id}/versions`，`POST /analysis-template-versions/{id}/trial`（body `revisionIds`，1~10 份，首项为主资料），`POST /analysis-template-versions/{id}/publish`，`POST /analysis-template-versions/{id}/disable`，`POST /analysis-template-versions/{id}/rollback`（body `note` 可选），`DELETE /analysis-template-versions/{id}` |
| 发起、查看或重试分析 | `POST /analysis-runs`，`GET /analysis-runs`，`GET /analysis-runs/{id}`，`GET /analysis-runs/{id}/result`，`POST /analysis-runs/{id}/retry`，`POST /analysis-runs/{id}/steps/{stepId}/retry` |
| 分析成果回流 | `POST /analysis-runs/{id}/drafts`（body `candidateIndexes`，空=全部）|
| 知识草稿、提交与审核 | `POST /items` 创建首条草稿并绑定证据，`PUT /item-revisions/{id}/draft` 保存草稿，`POST /item-revisions/{id}/submit` 提交审核，`POST /item-revisions/{id}/review` 审核，`POST /item-revisions/{id}/drafts` 从已有修订创建草稿 |
| 条目删除（FR-22） | `DELETE /item-revisions/{id}`（仅 DRAFT 修订，作者/审核人/ADMIN），`DELETE /items/{id}`（条目下无 PUBLISHED/PENDING_REVIEW 修订时级联全删，审核人/ADMIN 可删 ARCHIVED） |
| 分析运行删除（FR-23） | `DELETE /analysis-runs/{id}`（终态且无引用，创建人/manage-analysis 管理员） |
| 查询知识 | `GET /items`，`GET /items/{id}`，`GET /items/{id}/revisions`，`GET /item-revisions/{id}` |
| 关系提案与确认 | `POST /item-revisions/{id}/relations`，`GET /items/{id}/relations`，`POST /relations/{id}/review` |
| 条目结论授权 | `GET/POST /item-revisions/{id}/grants`，`DELETE /item-revisions/{id}/grants/{grantId}` |
| 资料/知识检索与章节读取 | `GET /search`，`GET /material-revisions/{id}/outline`，`GET /material-revisions/{id}/sections/{sectionRef}` |
| 复用既有接口 | 网关经 `AttachmentStore` 写入托管原件，资料端点经授权内部读取接口取回原件；`GET /api/attachments/{id}/raw` 经 `AttachmentReferenceGuard` 校验；`ModelEndpointProvider` 选端点；`OneShotAgentRunner` 跑 Runner；`devmind-task` 运行查询/重试 |

网关确认接收返回资料与修订 ID 及处理状态；分析接口返回任务/运行 ID。列表接口统一分页；越权资源按 404 返回。

## 7. 安全

- **角色与权限**：区分来源/模板管理员、资料贡献者、审核发布人、访问授权人和阅读者。菜单/操作权限由 CAP-103 三级权限承载；资料级授权由 `KnowledgeAccessGateway` 承担，不复用菜单权限做数据隔离。
- **资料级 ACL**。资料访问取来源授权、资料授权（`knowledge_material_grant`）和项目可见性（CAP-62）的交集，缺省拒绝。带证据的条目及其分析产物按证据资料实时交集校验，发布快照供追溯。敏感级取来源最高值，未声明范围的来源按 `RESTRICTED` 处理。
- **结论授权及撤权**。只有来源策略允许且经审核可共享的结论可以通过 `knowledge_item_grant` 授予指定主体，绑定具体条目修订。仅凭此授权只能读取该结论，证据、引文、来源位置、原件及其搜索摘要仍按来源实时鉴权。任一来源撤回、来源授权收缩、项目成员缩减或资料授权收缩时，涉及该证据的扩展授权暂停生效，复核通过后须重新授予。读取和检索先按当前权限拦截，索引及派生范围随后刷新。
- **全路径校验**：原件、解析产物、分析结果、索引、证据链接、下载、附件列表与 `/raw` 均按资料权限检查；未授权按 404 处理，不暴露存在性。未发布内容仅作者/审核人/ADMIN 可见。
- **附件托管**。`AttachmentReferenceGuard` 覆盖列表、元数据、`/raw`、改共享范围、手工删除、批量删除、过期清理和系统删除。通用内部解析接口拒绝托管内容，知识专用读取须校验用户或任务的资料权限。托管原件长期保存，共享范围及删除由知识资料生命周期管理。清理任务跳过并记录原因。
- **凭据**：来源连接凭据复用 `SecretCipher`（独立 domain），密文落库，日志/异常脱敏；仅服务端受控配置可读。外部采集校验重定向、实际目标与授权范围，防 SSRF。
- **AI 与 Runner**：AI 仅获得任务授权的最小材料；Runner 使用只读（plan）任务权限；服务端校验结构化输出、引用存在性和授权范围；AI 产物未经人工审核不得发布。提示词与材料不进普通日志；单任务设 Token/费用/时长预算。
- **审计**：`knowledge_access_audit` 记录读取、下载、审核、发布、授权与拒绝原因；审核记录保留操作人、时间和修订。
- **上传与解析**：后缀 + 实际内容双重校验；限制大小、页数、解包规模和单元格数；解析器超时；扫描件/图片/不可解析区域标记待转写，不静默丢弃。

## 8. 里程碑

| 里程碑 | 范围 | 交付结果 |
|---|---|---|
| M0 | FR-01～06 | 上传和表单、托管附件与守卫、静态解析、双维分类与适用性确认、手工建草稿和审核发布、证据访问及基础检索。用现有样本完成手工闭环，另验缺证草稿流程 |
| M1 | FR-07～09 | 采集插件 SPI、来源实例与连接测试/预览/游标/运行记录、修订判重与接收 inbox、一个业务系统增量来源（未选定则顺延 M1.1，不阻塞 M2） |
| M2 | FR-10～15 | 线性分析模板、选链与任务固化、步骤执行/重试、模型直连与结构化结果、单/多资料分析、成果回流审核 |
| M3 | FR-16～19 | 模板试跑/发布/停用/回退、Runner 双后端、输入指纹复用与受影响重算、批量任务与清单（FR-16～19 已交付，2026-12-09） |
| M4 | FR-20～21 | 链接/Wiki/目录/订阅/对话渠道、组合检索与权限化知识输出（FR-20、FR-21 已交付，2026-12-09：链接/目录采集插件 + 对话转草稿、组合检索 + `PublishedKnowledgeProvider` SPI；Wiki/订阅渠道待交付） |
| M5 | FR-22～24 | 知识条目删除（草稿/已归档可删，已发布保持不可删）、分析运行删除（终态可删，被引用拒绝）与分析模板删除（仍有已发布版本或被运行中任务引用拒绝）；前端知识库列表/详情、分析任务页与「AI 分析」模板列表补删除入口（FR-22、FR-23 已交付，2026-12-17；FR-24 已交付，2026-12-18） |

每个里程碑交付后在同一提交回写本 CAP 头部状态、`docs/capabilities/README.md` 与 `docs/design/system-overview.md`。

## 9. 验收标准

| 阶段 | 验收项 |
|---|---|
| M0 | 用 Runner 部署指南、环境迁移 Runbook 和 admq 构建指南，通过基础检索手工定位正确的资料修订及章节，登记发行物、操作系统和已知版本，选取原文证据创建首条草稿，提交并完成审核发布。另用一条缺少同版本佐证的投标参数样例，验证待核实状态与发布拦截。该样例可用脱敏构造数据。重复或并发提交同一请求只登记一次，支持格式可定位到页、章节或单元格，超限与不支持格式有明确错误。 |
| M0 | 普通附件接口以及 `resolve`、`resolveAny`、`meta` 均无法读出未获授权的托管内容。已授权用户或任务可经知识网关读取，删除及清理路径保护被引用原件。结论授权只返回审核过的共享结论，证据及原件继续校验来源。来源撤权后，扩展授权暂停，历史引用继续指向原修订。 |
| M1 | 上传与业务同步的同格式文件使用同一解析器，各有来源与权限。模拟部分失败后重试，验证游标、接收记录和原件一致。同源修订号异内容进入异常待核查，新源修订号即使内容相同也保留新修订。无源修订号时，验证连续相同内容判重、A → B → A 保留三个修订、重放旧幂等键返回历史回执。连接测试、范围预览、运行记录和失败重试可用。首个来源未选定则只验收插件框架与文件及表单路径。 |
| M2 | 同一上传入口提交两类资料并选不同链；同一修订另选链重分析保留旧结果；更新模板期间已提交任务按原模板执行；依赖缺失时模板发布失败。同一 Kafka 资料中的安装、配置章节分别推荐操作指南和参数配置插件（样本取得后执行）；内容类型未知时保留待选状态。AI 输出带证据位置；无效证据、越权引用、未审核内容不能成为已发布知识；AI 超时后从相应步骤恢复，静态产物可用。输入超预算时明确失败/要求缩范围，不静默截断。分析成果回流为草稿保留上游任务、证据与授权输入清单；未确认主分类或版本敏感适用版本不能发布，已发布修订不可改写，重跑分析只新增草稿。 |
| M3 | 同一 AI 插件分别以模型与 Runner 执行，产物进入同一审核界面；Runner 离线时步骤失败且不静默切回模型。模板试跑/发布/停用/回退可用，被引用版本不可删除。修改资料授权后，未变的输入指纹也失效并重算；批量任务输出成功/失败/跳过清单，部分失败不包装成全量成功。 |
| M4 | 对话草稿能回溯原消息；链接内容更新生成新修订，自动采集失败可定位并重试；按版本检索可读取对应完整章节；授权用户能查看原件，未授权用户无法通过索引、引用、附件列表或 `/raw` 访问。来源撤权后访问收敛与复核生效。登记用例 `knowledge-link-collect`、`knowledge-dir-collect`、`knowledge-chat-draft`、`knowledge-combined-search`。 |
| M5 | 草稿修订可删、PENDING_REVIEW 先退回后可删、PUBLISHED 任何角色删除均被 409 拒绝；条目级删除级联清理修订/证据/关系/结论授权且不留空壳，越权删除按 404。终态运行可删并级联步骤与产物；QUEUED/RUNNING、被回流草稿引用、被批次台账引用、被修订当前选链引用的运行均 409 拒绝并指明引用方；指纹复用来源置空后复用记录不报错。模板级删除级联清理全部版本；仍有已发布版本或任一版本被 QUEUED/RUNNING 任务引用时 409 拒绝并指明版本。登记用例 `knowledge-item-delete`、`knowledge-analysis-run-delete`。 |

计划把关键验收登记为 `knowledge-ingest-revisions`、`knowledge-analysis-chain`、`knowledge-analysis-templates`、`knowledge-analysis-selection`、`knowledge-analysis-execution`、`knowledge-analysis-batch`、`knowledge-analysis-model`、`knowledge-analysis-multi`、`knowledge-analysis-flowback`、`knowledge-template-governance`、`knowledge-evidence-access`、`knowledge-access-guard`、`knowledge-source-runs`、`knowledge-link-collect`、`knowledge-dir-collect`、`knowledge-chat-draft`、`knowledge-item-delete`、`knowledge-analysis-run-delete` 隔离回归用例。实现时在 `tests/e2e/catalog.json` 登记，由 `python tests/e2e/run.py --suite regression --isolated` 执行。共享实例仅执行 smoke，测试数据、日志与报告落 `tmp/`。遵循 [E2E 测试规范](../core/e2e-testing-standard.md) 和 [测试套件说明](../../tests/README.md)。

## 10. 风险与开放问题

| 编号 | 事项 | 处理口径 |
|---|---|---|
| R1 | 扫描 PDF、复杂合并单元格及图片内容解析不完整 | 保留原件和缺失位置，进入待转写或人工补录；OCR 依样本验证后排期 |
| R2 | 附件落盘与数据库提交部分失败 | 可重试回执、幂等键、补偿清理和托管引用共同保证一致性；失败可重放 |
| R3 | 模型或 Runner 结果不符合约定，或误引其他版本证据 | 固化授权输入，服务端校验结构和引用，保留失败状态，由审核人检查适用性 |
| R4 | 资料撤权后仍有历史索引或分析结果 | 所有访问路径重校验资料权限，刷新索引与派生访问范围；审计拒绝记录 |
| R5 | 附件守卫跨模块改动影响现有附件页/清理 | guard 契约测试 + 附件模块回归；托管判定按“任一声明托管即托管、可读可删取交集” |
| R6 | ACL 组合导致查询性能下降 | 网关先做 SQL 过滤再做服务端校验；按实测加索引/缓存，不用后置过滤 |
| R7 | 范围再次膨胀导致返工 | M0 以手工草稿及证据闭环和缺证样例验收，新增渠道及 AI 能力须回写对应里程碑 |
| O1 | 首个业务来源及采集额度 | M1 启动前选定；未选定则 M1 只交付插件框架与文件/表单，业务同步顺延 |
| O2 | Runner 自主章节阅读及搜索规模 | 先交付一次性授权材料分析和结构化筛选；按真实任务验证后扩展只读工具和搜索实现 |
| O3 | 旧 `.doc/.ppt/.xls`、OCR、压缩包 | 首版不支持；按样本收集情况决定是否引入转换/OCR，单独立项 |
| O4 | 容量与成本假设 | 文档量级、单文件上限、并发分析数、Token/费用预算在 M2 前用样本压测定值 |
| O5 | 检索实现选型 | M0 用 DB 过滤/全文；M4 按实测决定是否引入 Lucene/FTS；不默认恢复向量链路 |
| O6 | 插件版本退役 | 启动校验禁止移除被启用实例/模板引用的版本；退役窗口与灰度策略实施前确认 |
| O7 | 旧知识库数据迁移与接口兼容 | 明确不在本能力范围；旧 `kb_*` 表与源文件只读保留，迁移另行立项 |
| O8 | 来源撤权信号 | 有信号即触发；无信号按定时重新校验授权，频率按来源能力配置 |
