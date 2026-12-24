# Dev-Mind 系统总览（架构与功能现状）

> 本文档是**现状视角**的活文档：回答「系统现在有什么功能、整体怎么实现的」。
> 与 [docs/capabilities/](../capabilities/README.md)（CAP 档案，历史/演进视角）分工：能力交付后回写 CAP 状态，**同时更新本文相应小节**。
> 与 CLAUDE.md 分工：CLAUDE.md 是开发红线与索引（给 AI/开发者），本文是系统全景（给所有人）。
>
> 最近全面核对：2026-10-26（对照代码模块逐一核实）。

## 1. 平台定位与技术栈

积木式研发能力平台，本地优先：Agent 会话管理 + 构建/部署/测试/发版执行器 + 需求主线（Requirement/Design/WorkItem）。

- 后端 Java 21 · Spring Boot 4.1.1（REST + WebSocket + JPA），单体仓库平铺 Maven 多模块，每能力一个模块；
- 前端 React 19 + Vite 6 + Ant Design 5 + TS，`src/features/<能力>` 自包含；
- 存储：H2 文件库（本机）/ PostgreSQL / MySQL（按部署环境外置配置），schema 靠 `ddl-auto=update` 演进；
- Agent 执行体 = headless claude，**服务端零执行**，一切经 runner 节点执行（WS 反向连接 + 帧协议）；
- 能力间只依赖 `devmind-common` 的 SPI，调用方 `ObjectProvider<T>` 探测注入。

## 2. 总体架构

```
浏览器(React SPA)
   │ REST /api · WS /ws（会话事件流、日志 Hub、通知）
   ▼
devmind-app（组装入口，瘦 jar）
   │  能力模块（下表）· 跨模块走 common SPI
   │  H2/PG/MySQL ── 结构化数据、附件元数据、知识/文档、审计
   │
   │ WS 帧协议（launch/exec/terminal/file/workspace_query/collect_output…，带版本门控）
   ▼
agent-runner 节点（Go 单二进制，可 Windows 服务/systemd/launchd 托管；Java 瘦 jar 仅供历史回滚）
   │  拉起 claude 子进程 · 执行构建/部署/测试脚本 · 工作区 git 操作
   │  上下文包经 GET /api/agent/context/{sid}?token= 拉取物化
   ▼
外部：GitLab/GitHub（push/MR/PR/Release）· Jira（拉需求/回写工时）· 飞书（通知+机器人）· 模型端点（EMBEDDING/CHAT/DECISION）
```

关键路由：**会话/问答/one-shot 一律下发 runner**——`agentNodeId` 显式指定 → 项目默认节点 → 平台默认节点 → 皆无 409 不回落；节点离线 launch 抛 409。

## 3. 能力地图（当前生效）

### 3.1 会话与 Agent 执行

| 能力 | 现状 | 依据 |
|---|---|---|
| 项目开发会话 | headless claude + 需求粒度 worktree（`feature/req-<id>`），cwd 上抬「项目+用户」，多库聚合，流式输出，工作区实时视图+远程终端（持久 shell/补全/取消） | CAP-05/31/34/42/50/51/53/54/58/59/60 |
| 通用问答 | 无项目纯问答（/chats），CLI 或 MODEL 执行体（服务端直连 CHAT 端点 SSE） | CAP-30/49 |
| 场景化上下文 | 场景模板 + 上下文包（文档/Skill 等注入 CLAUDE.local.md + settings 白名单），服务端装配 runner 拉取 | CAP-33/34/40 |
| 节点管理 | Go 节点注册/心跳/指令下发，按 OS/架构托管六个 Go 包槽位并支持界面升级、换包失败恢复；节点级外网代理、文件浏览器、九分类审计日志 | CAP-21/43/65/71/121 |
| 出口隧道 | 服务端按域名规则经节点代理访问内网（反向隧道流） | CAP-70 |
| 产出链路 | 退出前回传 + collect_output 即时回传 + 手动推送为需求文档；二进制走附件通道 | CAP-37/39/83 |
| 决策引擎 | laya 边车（分诊/打分），评测+微调闭环+checkpoint 准入闸门，classify 服务托管 | CAP-55/56/57 |

### 3.2 研发主线与流程

| 能力 | 现状 | 依据 |
|---|---|---|
| 研发主线 | Requirement/Design/WorkItem + Relation 追溯网 | CAP-13 |
| 需求流程 | 分析/方案 Tab 可跳过，方案后自动拆分+固化 WI，WI 中文状态跳会话 | CAP-38/52 |
| 自动编排 | WI DONE → depends_on 就绪自动派发；→ 自动构建 → 自动部署 TEST（项目级开关，默认关）；生产/发版永远人工 | CAP-15/17/72 |
| 开发中验证 | 增量补丁链：推 HEAD→增量构建→补丁部署→冒烟，PROD 禁绑（MVP 全链落地） | CAP-73 |
| 需求工时 | 会话时长自动汇总 + Jira 工时同步 + worklog 回写 | CAP-27 |
| 指挥中心 | 全局聚合首页（dashboard） | CAP-16 |

### 3.3 执行器（构建/部署/测试/发版）

统一执行底座（步骤链 + 日志 Hub，CAP-12），四大执行器各自实体与状态机，**全部 runner 化**（exec 帧下发节点执行，CAP-36）；脚本测试套件（kind=script，JUnit XML 回收，CAP-69）；测试资产与执行平台 v2（CAP-104：模块分层、CaseSpec 版本/评审、资产导入闸门、环境预检、证据哈希链、人工判定与 JSON 报告；M1.5 预构建 ZIP 程序包与输入/输出契约，平台不构建；M2 方案编排/快照/基线/证据包；M3 SHARD/MATRIX、统计与大文件证据上行）；制品登记存储（devmind-artifact）。安全扫描（CAP-66）定稿未实施。

### 3.4 知识

**CAP-119 M0（FR-01～06）/ M1（FR-07/08）/ M2 FR-10～15 / M3 FR-16～19 / M4 FR-20/21 已交付（2026-12-09）/ M5 FR-22/23 已交付（2026-12-17）**：旧知识库（CAP-04/44/45/46/84/85/86/92 的多库容器、Tika 摄入、Lucene BM25 检索、飞书导入、分诊与绑定问答）已于 de3b8ea6 随旧 `devmind-knowledge` 删除，`kb_*` 表与源文件只读留档。重建的 `devmind-knowledge` 落地 FR-01～06（见 [CAP-119](../capabilities/CAP-119-knowledge-collection-analysis.md)）：

- **统一接收**：`/api/knowledge-ingest`（JSON/文件），协议版本、幂等键与内容摘要判重；稳定原记录 ID 下的源修订重放/追加/异内容异常，无源修订号时 A→B→A 保留新修订；接收回执在资料、修订、解析产物落库后返回。
- **托管原件**：文件原件复用 CAP-32 `AttachmentStore`，经 `AttachmentReferenceGuard` 收敛列表/元数据/`/raw`/删除/清理路径；知识网关鉴权后读取原件，未授权一律 404。
- **静态加工**：MD/TXT/PDF/DOCX/PPTX/XLSX 解析为可读正文与稳定定位（章节/页码/单元格），章节读取按大小上限分页。
- **分类与证据**：业务领域、知识内容类型双维多值分类与主分类确认；适用性按维度落明细；知识条目的证据绑定到具体资料修订与原文位置，证据失效可识别。
- **审核发布与授权**：草稿→提交→审核（发布/退回）→归档；发布须有证据、已确认主分类，版本敏感类型须确认适用版本；新变更走新草稿，历史修订不可改；资料授权（USER/ROLE READ）与结论授权（USER/ROLE）分离，结论授权只放大结论可见性，证据与原件继续按来源实时鉴权。
- **检索与阅读**：关键字检索可读资料与已发布结论，命中带原文位置；后台入口 `/admin/knowledge`（菜单组 `admin.knowledge`），权限经 CAP-103 ACTION 收紧。

**M1 已交付 FR-07/08（2026-12-07，FR-09 业务增量来源顺延 M1.1）**：采集插件 SPI（`CollectionContracts`：configSchema/testConnection/preview/collect，SECRET 字段声明）+ 来源实例管理（同插件 sourceKey 唯一、manual 内置来源禁删/禁停、SECRET 凭据经 `SecretCipher`（域 `knowledge-source`）加密落库、视图恒脱敏）+ 同步运行（`knowledge.sync` 任务经 devmind-task 提交，run 状态机 RUNNING/SUCCESS/PARTIAL/FAILED、条目 RECEIVED/REPLAY/FAILED，幂等键 `sync:{record}:{revision|摘要}`，游标只推进连续确认位置、PARTIAL 可重试续跑）；E2E 专用 `e2e-collect` 插件（e2e profile，配置驱动条目 + 失败模拟 + expectToken 断言解密凭据到达插件）+ `knowledge-source-runs` 回归用例；前端来源实例管理（schema 驱动配置表单、连接测试/预览、运行记录与重试）。

**M2 FR-10 已交付（2026-12-09）**：分析插件 SPI（`KnowledgeAnalysisPlugin`：类型、配置定义、输入/产出、插件依赖，注册表启动期重复与非法类型快速失败）+ 内置 `structure-basic`/`ai-summary` 插件；`knowledge_analysis_template(_version)` 线性模板版本化（步骤顺序、插件版本钉住、必填/超时/重试、AI 路由与端点，唯一 `(template_key, version)`）；草稿创建校验插件注册/配置键/输入类型/依赖，发布再校验结构与 AI 步骤可解析到可用对话端点（M2 仅 MODEL，端点缺失不降级），重复发布幂等，启动禁止已发布模板引用缺失插件版本；前端分析任务页提供模板/版本编辑、发布与插件目录；E2E `knowledge-analysis-templates`。

**M2 FR-11 已交付（2026-12-09）**：选链推荐（仅兼容的已发布版本，按内容类型命中优先、业务领域其次、发布时间倒序）+ 提交显式选链（草稿/不兼容分类 400）+ 手工默认基础解析、自动收集唯一最佳才自动选链；选链固化到资料修订与提交记录，模板任务快照 `knowledge_analysis_run`/`knowledge_analysis_step_run`（分类、模板版本、插件配置、输入修订清单、步骤顺序/超时/重试），基础解析不建运行；重新选链新建运行留史并切换修订指针；前端提交抽屉推荐链 + 资料详情「分析链」页签；E2E `knowledge-analysis-selection`。

**M2 FR-12 已交付（2026-12-09）**：`KnowledgeAnalysisExecutionService` 按 `step_order` 顺序编排，逐步落状态/尝试次数/输入指纹（SHA-256）/产物/失败原因；必要步骤失败暂停余下步骤（SKIPPED 带理由），非必要步骤失败记理由后继续；运行级重试仅复位未成功步骤并复用成功步骤产物（尝试次数累计、每次执行重新给满 `maxAttempts` 预算）；异步调度复用 `devmind-task`（type=`knowledge.analysis`，提交后另起线程派发避免 afterCommit 写库丢失）；分析产物 `artifact_type=ANALYSIS_STEP` + `step_run_id` 单独存储，基础解析读取/重试只认 `PARSED_TEXT`；前端「分析链」页签提供失败运行重试；E2E `knowledge-analysis-execution`。

**M2 FR-13 已交付（2026-12-09）**：`ai-summary` 插件模型直连——`ModelEndpointProvider` 解析 CHAT 端点（步骤指定优先、不回落默认；缺失/停用/非对话/mock 即失败），`OpenAiCompatToolChat` 一次调用取结构化结果（工具 `emit_analysis` 优先、正文 JSON 回落，不用截断式 `OpenAiCompatChat`）；`sectionRefs` 精确取章节并作为证据引用白名单，`maxInputTokens` 粗估预算超限即失败不截断；校验输出形状、证据授权范围（本任务修订）与目录引用存在性；步骤运行记录 `ai_endpoint_id`/`ai_model`/`ai_params_json`，前端步骤表展示模型；E2E `knowledge-analysis-model`。

**M2 FR-14 已交付（2026-12-09）**：多资料分析（2~10 份授权修订，首项为主资料判定分类兼容性），每份资料携带正文/目录/静态字段与解析失败标记；主资料可按章节精确取文、其余全文参与，预算按全部正文合计且不截断；`ai-summary` 输出摘要、分类建议、候选知识（带 applicability/needsVerification）、版本/环境差异、同条件冲突、证据缺口与待核实项，证据可跨修订但必须落在授权修订与对应目录引用内；解析失败只记缺口不伪造证据；AI 分类建议以 `SUGGESTED` 分源保存，不覆盖原始值/人工确认值；读取前与产物落库前按任务发起人重校验资料权限，撤权即失败/弃产物；新增 `POST /analysis-runs` 与 `GET /analysis-runs/{id}/result`，前端提供多资料入口与结果弹窗；E2E `knowledge-analysis-multi`。

**M2 FR-15 已交付（2026-12-09）**：分析成果回流 `POST /analysis-runs/{id}/drafts`——按候选下标（空=全部）为每个候选新建知识条目/草稿，绝不改写既有条目；草稿保留上游 `upstreamAnalysisRunId`、证据与授权输入修订清单（`upstream_input_revision_ids_json`），AI 分类仅落 `SUGGESTED`、适用性未确认、待核实标记随候选带入；回流前重读任务结果并按发起人重校验授权输入，证据越界 400、越界下标 400、未成功/无候选 409；草稿走 FR-05 审核发布，未人工确认主分类或版本敏感类型适用版本时发布 409，已发布修订不可再保存；重跑只新增运行与草稿；前端结果弹窗支持勾选候选回流；E2E `knowledge-analysis-flowback`。

**M3 FR-16 已交付（2026-12-09；Runner 可用性校验已在 FR-17 交付）**：模板版本治理——版本状态机 `DRAFT → PUBLISHED → DISABLED`、内容不可变；发布仅 DRAFT、停用仅 PUBLISHED（均幂等，后者记 `disabled_by/disabled_at`），停用后推荐/选链回落到更低发布版本；回退复制任一非草稿版本生成新 PUBLISHED 版本并记录「回退自 vN」，不改写历史；删除仅限 DRAFT/DISABLED，PUBLISHED 或被 QUEUED/RUNNING 任务引用时 409；试跑支持任意状态版本，取 1~10 份可读样本修订同步执行（`SOURCE_TRIAL` 不进入修订分析历史），返回样本输入、聚合产物与相对当前启用版本的范围/步骤差异（ADDED/REMOVED/CHANGED/UNCHANGED + 变更字段），执行失败以 FAILED 结果返回；前端模板详情提供试跑/停用/回退/删除；E2E `knowledge-template-governance`。

**M3 FR-17 已交付（2026-12-09）**：AI 步骤 Agent Runner 后端——`ai-summary` 按步骤 `aiRoute`（MODEL/RUNNER）分派，RUNNER 经 `OneShotAgentRunner`（`SessionOneShotRunner`）在平台默认节点起 one-shot 会话（plan 只读，不读写文件/不调工具）；授权资料、目录 ref、输出 Schema 与 FR-13 证据规则内联进 prompt，`maxInputTokens` 超限即失败不截断；EOF 正文 JSON（容忍围栏）按 FR-13 同口径校验；步骤记录可空列 `ai_session_id` 与参数快照（route/sessionId/timeoutSeconds/structuredVia），模型直连的端点/模型为空；Runner 未装配、节点不可用或超时即步骤失败，不回落模型直连；发布校验要求 Runner 能力已装配且默认节点在线，RUNNER 与模型端点互斥；前端步骤编辑支持路由选择，试跑/分析结果展示路由与会话 ID；E2E `knowledge-analysis-runner`。

**M3 FR-18 已交付（2026-12-09）**：输入指纹复用与受影响重算——指纹分量含资料修订 ID 与内容摘要、插件 ID@版本、提示词版本、模板版本、步骤配置、AI 端点/模型（模型直连记端点+模型+baseUrl，Runner 记路由）、基础解析产物摘要、上游产物哈希与授权输入范围/敏感级/调用身份，规范键序 SHA-256；成功步骤另存规范化 `outputs_json` 供下游哈希与复用。执行前按指纹查历史 SUCCEEDED 步骤，命中且产物存在即复制产物与执行快照（端点/模型/参数/会话 ID/输出）并记 `reuse_source_step_run_id`，不执行插件、不计尝试；复用前按任务发起人重校验授权，权限变化即使内容未变也失效。配置/版本/提示词/上游任一变化即重算受影响步骤，并按指纹分量对比记录失效原因（「输入指纹变化（模板版本、步骤配置），重新执行」），重试时保留既有理由；前端步骤表新增「复用 / 失效」列；E2E `knowledge-analysis-fingerprint`。

**M3 FR-19 已交付（2026-12-09）**：批量分析任务——`knowledge_analysis_batch`/`knowledge_analysis_batch_item` 台账，按资料（各自最新修订）或指定修订多选，一次发起同一已发布模板版本的分析；发起前逐项预校验，不可读/不存在/无可用修订/分类不兼容直接记 SKIPPED 并写原因，其余入 PENDING 经 devmind-task（type=`knowledge.analysis.batch`，超时钳制 60s～2h）以可配并发（默认 2、上限 8）有界虚拟线程执行，单任务额度默认 50 可配；逐项记录分析运行、尝试次数与原因，批次状态 QUEUED/RUNNING/SUCCEEDED/PARTIAL/FAILED——部分成功即 PARTIAL 并写明成功/失败/跳过计数，零成功 FAILED，绝不包装成全量成功，全部预跳过时直接 FAILED 不派发；失败/跳过条目支持逐项（`itemIds`）或整体重试，仅复位未成功条目、保留尝试累计，排队/执行中 409；创建人或管理员可见，他人 404；前端分析任务页新增「批量分析」抽屉（任务列表进度/说明/可重试状态 + 明细逐项清单 + 逐项/整体重试 + 执行中 4s 轮询）；E2E `knowledge-analysis-batch`。

**M4 FR-20 已交付（2026-12-09）**：扩展采集渠道——`link/1` 链接采集插件（HTML 转 Markdown 登记、ETag 作源修订号、`allowedHosts` 清单校验重定向与实际目标、跳清单外主机逐项预失败、凭据走 FR-07 SECRET 受控配置）与 `dir/1` 目录采集插件（相对路径游标、格式白名单、递归、单文件大小上限逐项预失败、删除后重试续跑、重放幂等不产重复修订），统一复用 FR-08 原件/修订/游标/失败语义，配置界面提供连接测试、范围预览与运行状态。对话转草稿：common 新增 `ChatTranscriptProvider` SPI（chat 模块实现，仅暴露 user/assistant 非空正文），知识模块新增 `GET /chat-transcripts`（仅本人清单）/`GET /chat-transcripts/{chatId}`（本人或管理员，他人 404）/`POST /chat-drafts`；勾选消息+已确认结论转草稿，草稿恒待核实，溯源列 `upstream_chat_id` + `upstream_chat_seqs_json`（可空加列）写入修订并随复制继承，seq 必须是会话流水子集（清单外/空选 400、上限 200 条）；前端审核发布页「对话转草稿」抽屉 + 详情页来源会话展示。来源撤回/撤权信号接入 FR-09 收敛复核随 FR-09 顺延；Wiki/订阅渠道待交付。E2E `knowledge-link-collect`、`knowledge-dir-collect`、`knowledge-chat-draft`。

**M4 FR-21 已交付（2026-12-09）**：组合检索与权限化知识输出——`GET /knowledge-ingest/search` 关键字改为可选（全空条件 400），新增 `kind`/`domain`/`contentType`/`product`/`version`/`env`/`sourceId`/`status` 组合筛选（AND 关系）；`product`/`version`/`env` 只作用于条目适用性明细（EQ/IN/RANGE/ALL，维度无明细=未声明不命中，未知不等于通用，版本区间数字分段比较含端点），`sourceId` SQL 预过滤资料候选，`status` 按资料/条目两侧口径生效（空各自默认 ACTIVE/PUBLISHED）。条目候选默认走已发布指针，其余状态按修订取每条目最新并去重，权限逐命中实时校验；条目命中返回适用性摘要，前端检索页新增筛选栏。权限化知识输出：common 新增 `PublishedKnowledgeProvider` SPI（下游经 `ObjectProvider` 探测，缺席按无命中降级），按指定操作者检索经授权的已发布知识，命中含分类编码与适用性摘要，证据位置（资料修订+定位）仅在证据可见时随命中返回，条件全空返回空清单、limit 钳制 1～100（缺省 20）。实测规模沿用 DB 过滤未引入 Lucene/FTS。E2E `knowledge-combined-search`。

**M5 FR-22/23 已交付（2026-12-17）**：生命周期删除——`DELETE /item-revisions/{id}`（DRAFT 修订作者/审核人/ADMIN 可删，ARCHIVED 审核人/ADMIN，PENDING_REVIEW 须先退回、PUBLISHED 任何角色 409 守住发布即留痕）与 `DELETE /items/{id}`（条目下无 PUBLISHED/PENDING_REVIEW 修订时级联删除全部修订、分类挂接、适用性明细、证据、结论授权与双向关系行，最后修订删除后条目行随删不留空壳；条目状态按剩余修订重推导并重指 `current_published_revision_id`，`latest_revision_no` 保持高水位不复用），整体事务包裹并写审计 DELETE。`DELETE /analysis-runs/{id}`：终态（SUCCEEDED/FAILED/SKIPPED）可删、QUEUED/RUNNING 409；被回流草稿上游、批次台账、资料修订当前选链指针引用的运行 409 并指明引用方；其他运行步骤的 `reuse_source_step_run_id` 指向被删步骤时置空降级不阻塞；级联步骤执行行与 `artifact_type=ANALYSIS_STEP` 产物。运行删除由创建人本人或持 `admin.knowledge.action.manage-analysis` 管理员执行，非创建人无管理授权按 404（审计 ACL_DENY），该端点刻意不登记 API 权限目录、授权在服务层收口。前端知识库列表（草稿条目行删除）、条目详情（删除修订/删除条目）与资料详情分析链页签（终态运行删除）补删除入口。E2E `knowledge-item-delete`、`knowledge-analysis-run-delete`。

**CAP-122 知识问答与会话回流已交付（2026-12-18，M1 FR-01～05）**：`devmind-knowledge` 自包含问答（不反向依赖 chat）——多轮会话归属本人（owner 404 收口），提问即异步回答（RUNNING 占位 + 虚拟线程，前端 3s 轮询，FAILED 可重试）；每轮以提问人身份经 `PublishedKnowledgeProvider` 分词多路召回（拉丁词 + 中文二元，去停用二元，按命中词条数合并取 topN）注入上下文，历史内联进一次性 AI 调用（不复用 runner 会话，撤权即时生效）；AI 路由 RUNNER（默认）/MODEL 双通道、不可达不静默降级。回答中 `[n]` 引用解析落库（citations_json），前端引用标签跳知识库条目。会话总结：异步产出标题/正文/双维分类草稿，可编辑后经统一收集网关回流为资料（`qa-collect:` 幂等键，`contribute` 授权 403 收口）。前端在知识库页新增「问答」页签（菜单 `admin.knowledge.tab.qa`）。E2E `knowledge-qa`。

**194 真机验收（2026-12-18）**：RabbitMQ 官网 34 篇文档（部署/运维/使用，link 来源 `rabbitmq-official-docs`）全链跑通——采集 34/34 → RUNNER 路由 ai-summary 全部 SUCCEEDED → 回流发布 **454 条已发布知识**（覆盖 38 个分析运行）→ 问答首轮带引用（5 条注入全部 `[n]` 命中落 citations_json）、多轮追问、总结草稿回流为资料（PARSED）。真机逼出并修复三个缺陷：Go runner `result` 事件 8192 截断致结构化产出解析失败（5b97d9e4，协议约定仅 assistant 截断）；回流适用性残缺行（RANGE 缺起止/EQ 缺值）400 整批（9a7d31f9，降级丢弃+强制人工确认）；ai-summary 提示词未约束分类编码，AI 自由发挥中文名称被 FR-15 字典校验全量静默丢弃（3b067184，提示词注入启用编码清单，promptVersion 升 2026-12-18）。

**CAP-123 知识查询独立菜单已交付（2026-12-22）**：检索/问答从「知识收集」抽出为「知识库」分组下的独立菜单「知识查询」（`/admin/query`，初名「查询」，2026-12-23 更名；页签 问答在前、检索在后）；新增 `admin.query` 菜单与 `admin.query.tab.qa`/`tab.search` 节点，默认授权 seedFromKeys 复制原 `admin.knowledge.tab.*`（存量角色零迁移），原两页签节点下架 retired；知识收集页收敛为 资料→AI 分析→知识库→来源→授权 生产动线。

**CAP-125 网站爬取采集 M1 已交付（2026-12-23）**：`tools/site-crawler/` 独立 CLI（Python，与平台零耦合）——BFS 递归发现 + 语义容器/readability 双路正文提取 + Playwright JS 渲染回退 + SQLite 增量续跑（ETag/内容哈希跳过、断点续抓）+ robots.txt 礼貌抓取；产出带 frontmatter 的 Markdown 可经上传或 `dir/1` 目录采集导入知识库；rabbitmq.com 文档区冒烟通过。M2（平台 `site/1` 采集插件，frontier 游标 + 复用 link/1 安全口径与统一网关）与 M3（渲染边车 HTTP 接入）待实施，见 [CAP-125](../capabilities/CAP-125-site-crawl-collection.md)。

M1.1 首个业务增量来源按 CAP-119 规划推进；场景的知识注入尚未恢复。

### 3.5 工作日志

条目管理 + git 扫描导入（CAP-28），WORKLOG 项目 + 真实会话生成日/周报（CAP-41），事实源为数据库（CAP-89，取代 CAP-74 的服务端 git 仓——远程推送与团队仓已退役），计划闭环已落地并收敛（CAP-88→CAP-90：日计划并入条目——条目加 status（DONE 即事实，TODO/DOING 即当日计划）+ 「完成」一步到位 + 日滚转；计划项收窄为 WEEK 唯一计划实体（方向/周间滚转/上周跟进/下周投影结构载体），条目关联 WEEK 项 TODO→DOING 联动保留；周报「下周计划」为下周计划项的单向投影（{{nextWeekPlan}} 注入 + next-plan-preview 确定性重建，人工润色不回写）；AI 建议计划沿用（worklog-plan-suggest 场景，WipRequirementProvider SPI 探测降级）；FR-11 周期末提醒开放后置）。目标层已接入（CAP-91：年度目标 + 季度 OKR 一等数据（`worklog_goals`，O/KR 同表层级校验），周计划项挂 `kr_id` 对齐，KR 派生进度只展示不回写，跨季滚转复用 carried_from_id 链，季度复盘 = OKR 对照 + 计划外聚合的数据驱动投影（review-preview 确定性重建 + AI 成稿），AI 建议计划注入当季 KR 清单并解析产物 KR 标注落库）。

### 3.6 集成与开放

| 能力 | 现状 | 依据 |
|---|---|---|
| Git 平台集成 | GitLab/GitHub 连接器：push/MR/PR/Release/External Link | CAP-18/22 |
| Jira | JQL+水印增量拉需求；LOCAL 需求手动推送建 issue（createmeta 动态表单） | CAP-19/47 |
| 统一账号 | UserPlatformAccount 个人优先身份链（git PAT/Jira PAT） | CAP-35 |
| 飞书 | 机器人通知通道 + 长连接机器人网关：群内问答、/bind /session /build /deploy；/issue 自反馈；/plan /dev /finish /finalize 对话式需求开发 | CAP-75/77/78 |
| 智能体网关 | 飞书裸文本→LLM 工具选择→受控执行→卡片回复（工具契约+写必确认） | CAP-76 |
| 开放 API | /open-api/v1/** HMAC AK/SK + AI 项目接入助手 | CAP-20 |

### 3.7 平台治理

认证/RBAC（CAP-01）、角色管理（CAP-102）、菜单管理与角色菜单权限（CAP-61）、数据权限（项目成员/可见性 + 个人归属 owner 强制，CAP-62；2026-12-22 随 CAP-108 M2 全站接线：项目作用域模块 session/build/deploy/test/release/docs/flow 列表范围过滤 + 实例端点反查 404/403，个人域 chat/notification OWNER_ONLY 且不因 ADMIN 扩展，ProjectView.writable 支撑前端只读体验；**已知边界：WS 通道无 ExecutionContext，软边界在 WS 线程跳过，chat 手工兜底、session 域订阅路径待复核**）、通知用户隔离（CAP-127，2026-12-24：接收人按项目成员/归属人/管理员扇出逐人落行、列表/标读只对接收人可见、外部通道按次去重与按人门槛、偏好按用户名建行、`/ws/notifications/stream` 握手 `access_token`/Bearer 硬鉴权且快照与增量按连接用户名过滤；存量 `recipient` 为空广播行保留原状）、用量统计（CAP-67）、收藏夹（CAP-64）、控制台更新日志（CAP-87）、通用异步任务框架（CAP-80）、通知中心（CAP-06）、全局仓库登记（CAP-29）、附件管理（CAP-32/68；项目会话与 AI 问答的四个网页上传入口自动标记 `session-upload`/`chat-upload` 来源标签，仅用于来源提示与筛选，非审计事实）。**多租户（CAP-63）定稿未实施。**

### 3.8 已定稿未实施清单

CAP-63 多租户 ｜ CAP-66 安全扫描 ｜ CAP-79 记忆闭环 ｜ CAP-81 远程桌面 ｜ CAP-82 LLM Computer-Use。（CAP-88 计划闭环已实现——M1+M2+M3，FR-11 提醒开放后置；CAP-89 工作日志回 DB 已实现，移出清单。）

## 4. 后端模块清单（以 pom 依赖图为准）

| 模块 | 职责 |
|---|---|
| devmind-common | 公共契约：错误码/SPI/DomainEvent/agent.runtime 会话内核/VerifyToken |
| devmind-auth / project / docs / skill | 认证 RBAC / 项目+研发主线 / 文档库 / Skill 管理 |
| devmind-session / chat | 项目开发会话 / 通用问答 |
| devmind-agent / agent-runner / agent-runner-go | 节点注册与指令下发（WS）、Go 六平台包托管与升级 / 历史 Java 回滚执行体 / 当前 Go 执行体（原生服务与自升级） |
| devmind-execution / build / deploy / test / release | 执行底座 + 四大执行器 |
| devmind-artifact / attachment | 制品登记存储 / 公共附件 |
| devmind-flow | 需求流程 + 编排（DispatchPlanner/WorkItemOrchestrator/PipelineOrchestrator） |
| devmind-integration / open-api | GitLab/GitHub/Jira/飞书连接器 / HMAC 开放 API |
| devmind-model / decision / decision-lab / classify | 模型端点 / 决策引擎 / 评测微调实验室+闸门 / 分类边车管控 |
| devmind-notification / bot / feishu-bot / copilot | 通知中心 / 机器人网关 SPI / 飞书适配 / 智能体工具编排 |
| devmind-task / worklog / usage / bookmark / changelog | 异步任务框架 / 工作日志 / 用量统计 / 收藏夹 / 更新日志 |
| devmind-app / devmind-dist | 组装入口 / 分发包组装 |

## 5. 演进取代速查（读旧 CAP 前先查这里）

- CAP-07 服务器适配 → **CAP-36**（SSH/HTTP 整体下线，模块已删）
- CAP-14 需求流程 → **CAP-38/52**
- CAP-24 用户 Git 身份 → **CAP-35** 统一账号
- CAP-25/31 工作区布局 → **CAP-42** → 粒度 **CAP-51** → cwd **CAP-53**
- CAP-28 报告链路 → **CAP-41** → 存储服务端 git 仓 **CAP-74** → 回 DB **CAP-89**（已实现）
- CAP-04 知识库 → **CAP-44**（容器化/RAG）→ **CAP-84**（v2 混合检索/摄入）→ **CAP-92**（下线全量注入，场景绑库检索）→ **CAP-116**（M1 去向量化，检索收敛单路 BM25）→ **2026-12-07 模块整体删除**（重建档案 CAP-117/118 同批删除）→ **CAP-119 重建**（M0 已交付：统一接收、托管原件、静态解析、双维分类、证据审核发布与授权检索）→ **CAP-122 问答与会话回流**（M1 已交付：多轮问答、引用解析、总结草稿回流收集）
- CAP-34 的 `"local"` 保留值已废除：无本机会话，一切走 runner
- CAP-55 首发分诊模型口径经 **CAP-56** 更正（multilingual 不可用，用 typed-decisions）

## 6. 部署环境现状

| 环境 | 要点 |
|---|---|
| 本机（Windows） | 开发机；后端 :8080 / 前端 :5173 / 本机 runner（WinSW 服务 devmind-agent，C:\Users\kingdee\devmind-runner） |
| 172.20.140.143 | /apusic/dev-mind 端口 8088，PG 156/devmind |
| 172.20.140.224 | 端口 8088，与 143 同库；节点 build-224 / gpu(140.88)；CAP-56 闸门在线 |
| 8.135.37.194 | 平台自举（构建/部署/自更新），admin 密码独立，节点 4 代理必备；正式 runner 为 Go 原生 Windows 服务 `devmind-agent-go`，Java 服务仅保留手工回滚 |
| 172.20.140.88 | GPU 节点：laya 边车（LAYA_DEVICE=cpu 与 vLLM 共卡）+ DECISION 端点 8377 |

部署细节见 [docs/guides/](../guides/)（env-migration-runbook、platform-self-deploy-194 等）与 deploy 脚本（scripts/deploy-*.sh）。
