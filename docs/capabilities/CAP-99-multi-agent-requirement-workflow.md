# CAP-99 多 Agent 需求协作与人工阶段接管

> 能力 ID：CAP-99 ｜ 分类：流程层/Agent 底座 ｜ 状态：定稿未实施 ｜ 日期：2026-10-28
> 依赖：CAP-05/34（会话与 Runner）、CAP-03/37/40/83（文档、产出、附件）、CAP-51/52（需求工作区与快捷流程）、CAP-62（权限）。
> 决策记录：
> 1. 本文是本轮需求对应的实施基线，代码尚未落地；模型名称与 CLI 版本在适配阶段验证，不在本文预设。
> 2. 将“阶段、执行器、模型、输入来源、人工确认点”分开配置。Codex 与 Claude Code 是不同执行器；同一执行器可按阶段使用不同模型。
> 3. 保留 CAP-52 快捷模式，增加可选阶段模式；不强迫所有需求恢复为多会话流程。连续阶段的执行器、模型、权限和评审边界一致时可合并执行。
> 4. 人工文档与 AI 产出使用同一套版本化交接契约，跨 Agent 不依赖私有会话历史。工作单元先出草稿，阶段模式默认在启动开发前人工确认。
> 5. 首期协作是阶段接力，同需求代码写入串行；并行修改代码需要独立工作树与汇合机制，另行设计。

## 1. 目的

支持以下需求开发方式，并允许单条需求覆盖项目默认配置：

| 使用方式 | 分析 | 设计 | 工作单元生成 | 开发 |
|---|---|---|---|---|
| 跨 Agent 协作 | Codex | Codex | Codex | Claude Code |
| Claude Code 多模型 | 模型 A | 模型 B | 模型 B | 模型 C |
| Codex 多模型 | 模型 A | 模型 B | 模型 B | 模型 C |
| 人工分析 | 上传/编辑分析 | AI | AI | 指定 Agent |
| 人工分析和设计 | 上传/编辑分析 | 上传/编辑设计 | AI | 指定 Agent |
| 人工设计直接拆分 | 从需求描述取背景 | 上传/编辑设计 | AI | 指定 Agent |

现状核查：

- `RequirementFlowService.startPlan` 固定调用一个规划会话，产出分析、设计和工作单元，齐备后 `handlePlanOutput` 自动接开发。
- `CreateSessionRequest.model` 已支持模型覆盖，优先级为请求显式值 → 场景预设 → 全局配置；需求流程创建会话时尚未传入阶段模型。
- `AgentLaunchCommand` 有 model，无执行器类型；Runner 启动时固定选择 Claude 或 fake，并固定使用 Claude 的事件解析、消息和授权协议。
- `SessionExecutor` 已有启动进程 SPI，但只抽象启动不足以完整适配另一种 CLI。
- 文档已有 analysis/design 类型及版本化能力，工作单元已有 spec、依赖校验；这些能力继续复用。

## 2. 功能需求

### M1：人工接管与阶段配置

**FR-01 流程模式与阶段配置。** 提供“快捷规划”和“阶段协作”两种模式。阶段协作包含 ANALYSIS、DESIGN、BREAKDOWN、DEVELOPMENT，审查可后续扩展。每阶段分别配置 executorType、model、scenarioCode、agentNodeId、输入来源和完成后是否确认。项目可保存模板，需求启动时生成配置快照，后续修改模板不影响已启动流程。

配置优先级：本次显式覆盖 → 需求配置 → 项目模板 → 场景/平台默认。同一字段单独解析；模型与执行器兼容性在解析完毕后验证。执行器未安装、节点不支持或模型不可用时明确失败，不静默改用其他 Agent。

**FR-02 人工文档入口。** 分析、设计 Tab 增加“上传文档”“在线编辑”“选择已有文档”。首期支持 UTF-8 Markdown/TXT，预览与修改后保存为文档版本；原始文件保留附件关联。Word/PDF 作为后续解析能力，未提供解析器前明确说明不能直接作为阶段正文使用，不能把普通附件上传成功冒充阶段输入就绪。

上传时明确文档角色 analysis/design。支持只上传设计，不强制补一份无实际价值的分析；此时需求描述仍作为背景。重复上传生成新版本，不覆盖既有历史。已有文档必须属于当前需求或经显式复制生成当前需求文档，禁止凭任意 docId 跨需求串用。

**FR-03 从指定起点继续。** 提供以下操作，运行前展示输入版本、将生成的产物、执行器/模型及暂停点：

- “AI 完整规划”：从需求描述生成分析、设计、工作单元草稿。
- “基于分析生成设计与工作单元”：选定分析版本，不重写人工分析。
- “基于设计生成工作单元”：选定设计及可选分析版本，不重写设计。
- “仅生成设计”：完成后进入设计评审，再由人决定是否拆分。
- “仅重新拆分”：保留上游文档，生成新的工作单元草稿。

人工替代表示该阶段由人完成，有正式产物；与“跳过该阶段且无产物”明确区分。人工文档互相矛盾或缺少验收条件时，AI 列出待确认事项，不能自行认定人工意图已被改变。

**FR-04 人工确认与修改。** 阶段产出支持“确认继续”“修改后继续”“附修改意见重做”。阶段模式默认在设计与工作单元草稿完成后暂停；用户可预先调整确认点，也可选择全自动模式。人工确认绑定精确产物版本及草稿 revision，旧页面确认返回冲突；等待期间不保留占用节点的 Agent 进程。

**FR-05 工作单元草稿。** AI 先生成持久草稿，用户可修改标题、spec、类型、依赖及执行配置。确认时一次性校验并固化工作单元和依赖；失败整体回滚。复用 `SplitPlanValidator` 的条数、下标、环校验并补齐 spec 非空检查；保留目标 1～3 项、上限 5 项，超限引导缩小需求，不自动截断。spec 必须包含上下文、范围、验收条件，不能仅引用另一 Agent 的对话。

确认固化与启动开发分成两个动作，页面可提供“确认并开发”组合动作。固化幂等，重复点击不得重复创建 WI；开发启动失败保留已固化结果，允许单独重试启动。

**FR-06 上游变更与重规划。** 修改分析使依赖该版本的设计/草稿过期；修改设计使依赖它的草稿过期。过期产物可查看，但不能直接确认或启动开发。已固化 WI 不因重规划静默删除：开发前显示新增/替换清单供确认，开发后生成变更草稿并显示已完成工作影响范围，禁止覆盖执行中任务或重复追加同批 WI。

### M2：跨执行器接力

**FR-07 执行器适配。** 增加 CLAUDE_CODE、CODEX 类型，抽象 `AgentAdapter`：启动、输入、事件解析、权限交互、取消、恢复、上下文物化以及输出归一化。运行时按会话快照选择适配器；fake 仍用于测试。不能只将 Codex 模型名传给 Claude 的 `--model` 参数。

Runner 上报协议版本与可用执行器能力；服务端派发前校验，旧节点不支持 CODEX 时拒绝派发。模型选项来自可配置目录/节点能力并允许经校验的自定义标识，界面不写死“当前最强模型”。具体 CLI 参数、事件格式与恢复限制在适配器实现时根据官方文档及本地版本建立契约测试。

**FR-08 阶段交接包。** 每个阶段运行保存输入快照：需求版本/内容哈希、文档 ID+版本+哈希、依赖工作单元、仓库/基线提交、执行器与模型、预期输出以及验收要求。正文按需作为文件物化，附来源索引；不能只传摘要而丢失人工约束。超过上下文预算时明确阻塞或按章节读取，不静默截掉关键约束。

保留 `.devmind/output/analysis.md`、`design.md`、`wi-plan.json`、`dev-summary.md` 文件契约；每次运行产出绑定 stageRunId，禁止读取上次运行遗留文件冒充本次产出。只登记本阶段声明的输出，人工输入文件不能被自动登记逻辑反向覆盖。

跨执行器或模型切换创建新会话并注入交接包；不尝试把 Claude 私有 resume ID 交给 Codex。相同执行器是否能跨模型续接，以该适配器能力为准。跨节点接力必须具备输入快照和已提交代码同步；首期代码阶段固定同一可用工作区节点，节点不可用时明确等待迁移处理。

**FR-09 可靠推进。** 阶段运行状态：PENDING → RUNNING → WAITING_REVIEW → SUCCEEDED；失败进入 FAILED，可取消为 CANCELLED，上游变化标记 STALE。无评审阶段在产物校验通过后直接 SUCCEEDED。会话结束仅表示执行结束，校验失败不得推进；`WAITING_INPUT` 等会话状态不冒充人工产物评审。

同需求同一写入阶段互斥；重复完成事件以 stageRunId 幂等处理。确认、回退、取消、重试使用 revision 乐观锁；取消流程后迟到的会话完成事件只登记历史产物，不派发下一阶段。重启后根据持久阶段状态和关联会话对账，不能只靠内存回调推进。

**FR-10 保留快捷路径。** 现有 `/flow/plan`、`/flow/dev` 继续兼容。快捷模式仍可“一次规划、一次开发”，阶段模式由独立编排器推进；两者完成事件必须按 flowRunId 路由，避免既触发 CAP-52 自动开发又触发新流程。既有进行中会话保持原语义，新配置只影响之后的运行。

### M3：工作单元分配

**FR-11 逻辑分配与执行方式。** 工作单元可指定负责人 Agent/模型。默认继承 DEVELOPMENT 阶段配置；执行器或模型不同的工作单元按依赖拓扑顺序串行运行，同一工作树上积累修改。全表同一执行配置时允许继续整份清单一个会话，保留 CAP-52 的成本优势。

AI 推荐分配仅生成草稿，人工可以修改。完成情况与验收证据挂 WI，保持 WI DONE、需求验收和收口的既有人工语义。失败重试仅针对指定项及明确受影响的下游，不重跑已验收项。并行执行独立代码任务不在本期范围。

## 3. 否决方案

- 只增加一个需求级 model 字段：无法区分执行器，也无法满足各阶段使用不同模型。
- 强制所有需求拆成四个进程：违背 CAP-52 降低启动与上下文成本的目标。
- 上传为普通附件即视为正式分析/设计：没有角色、版本和确认语义，无法可靠控制重生成。
- 让不同 Agent 读取彼此的完整私有会话存储：协议和运行环境耦合，缺少稳定输入边界。
- 同需求多个 Agent 同时改同一工作树：现有工作区互斥不支持，容易发生覆盖和提交混杂。

## 4. 架构与模块归属

| 模块 | 改造责任 |
|---|---|
| devmind-flow | 配置解析、持久阶段编排、评审门禁、草稿固化、旧流程分流 |
| devmind-project | 需求/WI 关联、WI 执行配置与既有验收状态 |
| devmind-docs / devmind-attachment | 人工文档版本、原始附件、来源及输入引用 |
| devmind-session | 执行器/模型快照、阶段关联、恢复边界与统一会话事件 |
| devmind-common / devmind-agent-runner | AgentAdapter、能力协商、启动协议、上下文物化和产出归一化 |
| frontend requirements | 流程配置抽屉、阶段卡、文档上传编辑、草稿评审与分配 |

流程编排依赖会话及文档接口，执行器不反向依赖业务阶段。复用现有会话输出回传和通知，不引入第二套 Agent 对话系统。CAP-96/97 后续可消费本流程执行能力，本能力不以未实施的持续助手内核为首期前置。

## 5. 数据模型

以下为目标表结构示意，正式实施需生成迁移并做存量数据库升级验证；本轮不执行 DDL。

```sql
requirement_flow_configs (
  requirement_id varchar(32) primary key, project_id varchar(32),
  mode varchar(24), config_json text, revision bigint
);
requirement_flow_runs (
  id varchar(32) primary key, requirement_id varchar(32), project_id varchar(32),
  config_snapshot_json text, status varchar(24), revision bigint,
  created_by varchar(64), created_at timestamp, updated_at timestamp
);
requirement_stage_runs (
  id varchar(32) primary key, flow_run_id varchar(32), stage varchar(24),
  attempt int, source varchar(24), status varchar(24), revision bigint,
  executor_type varchar(24), model varchar(256), agent_node_id varchar(32),
  session_id varchar(32), input_snapshot_json text, output_refs_json text,
  review_comment text, reviewed_by varchar(64), reviewed_at timestamp,
  error_message text, unique (flow_run_id, stage, attempt)
);
requirement_work_item_drafts (
  id varchar(32) primary key, stage_run_id varchar(32), revision bigint,
  items_json text, status varchar(24), applied_mapping_json text,
  unique (stage_run_id)
);
```

`config_json` 的阶段项包含 executorType/model/scenarioCode/agentNodeId/source/reviewRequired；工作单元分配快照放草稿项，固化后保存到 WI。实际新增表须补非空、外键、查询索引和审计字段，按 flow_run_id+stageRunId 做幂等归属。

复用 documents/doc_versions 存正文，输入引用必须可定位历史版本；如现有 API 仅返回最新正文，先补按版本读取能力。会话及 launch 指令新增 executorType、flowRunId、stageRunId；缺省执行器保持 CLAUDE_CODE。数据库以 revision CAS 保证每需求仅一个活动流程；版本化变更和过期传播在事务内完成。

## 6. API 概要

路径均相对 `/api/projects/{pid}/requirements/{rid}`，以下为拟新增接口：

| 方法/路径 | 用途 |
|---|---|
| GET/PUT `/flow/config` | 读取/保存需求阶段配置；写入带 revision |
| POST `/flow/documents/import` | 上传原文件并解析预览，不推进阶段 |
| POST `/flow/documents` | 确认正文与角色，创建文档版本并标记受影响产物过期 |
| POST `/flow/runs` | 指定起点、输入版本和配置快照启动 |
| GET `/flow/runs/{runId}` | 阶段、输入输出版本、会话、评审和错误详情 |
| POST `/flow/runs/{runId}/cancel` | 取消并阻止后续派发 |
| POST `/flow/runs/{runId}/stages/{stageRunId}/review` | 确认/驳回，带 revision、产物版本及意见 |
| POST `/flow/runs/{runId}/stages/{stageRunId}/retry` | 指定失败阶段重试，创建新 attempt |
| PUT `/flow/drafts/{draftId}` | 更新草稿及执行分配，带 revision |
| POST `/flow/drafts/{draftId}/confirm` | 固化 WI；可选 startDevelopment，分别返回固化和启动结果 |

复用既有文档查看/编辑、工作单元 CRUD、会话查看及 `/flow/plan`、`/flow/dev`；阶段协作不能绕过新门禁调用旧端点启动同一活动流程。项目模板读写接口在 M1 按现有项目设置约定补充。

## 7. 安全

所有操作校验项目、需求、文档和 run 的归属及当前用户权限；后台派发沿用流程发起人的有效身份，不提升为平台管理员。上传保留大小和类型限制，文件名不作为任意磁盘路径；解析工具隔离运行。人工/AI 文档均为业务输入，不能改变平台权限或直接授权外部写操作。

CLI 凭据由节点现有受控配置提供，不进入配置快照、交接文档或日志。各执行器权限模式独立映射；无法表达相同限制时拒绝启动并说明原因，不能默认放宽。分析/设计阶段禁止项目代码写入必须由运行环境/适配器权限约束，不能仅依赖 prompt。提交、推送和收口保持现有边界。

## 8. 里程碑

- **M1（FR-01～06）**：先用现有 Claude 执行链交付阶段模型配置、人工 Markdown/TXT、从分析/设计继续、草稿评审及版本过期传播。此阶段不能宣传已经支持 Codex。
- **M2（FR-07～10）**：完成执行器协议、Codex 适配器与阶段接力，能力协商、失败恢复及 CAP-52 兼容测试一并交付。
- **M3（FR-11）**：按工作单元分配执行器/模型，依赖驱动串行交接及按项重试。

## 9. 验收标准

以下测试文件为待新增计划，不表示已经执行：

- M1 `RequirementStageFlowServiceTest`：上传分析仅生成设计/草稿；上传设计仅拆分；人工原文不被重写；无人工输入时完整规划可用。
- M1 `WorkItemDraftServiceTest`：编辑、环依赖/空 spec/超限拒绝、确认事务回滚、重复确认幂等；固化成功但开发启动失败可恢复。
- M1 `RequirementStageVersionTest`：上游改版使下游过期；旧 revision 确认冲突；重规划不重复创建 WI、不覆盖开发中任务。
- M1 `tests/e2e-requirement-stage-flow.mjs`：通过页面上传、预览、选模型、确认草稿、启动开发；解析不支持/错误明确可见。
- M2 `AgentAdapterContractTest`：分别使用冻结的 CLI 事件样本测试输入、工具、权限、退出、取消、恢复与错误归一化；真实节点分别完成产出回传与开发验证。
- M2 `RequirementStageRecoveryTest`：重复事件、重启、取消后迟到结果、断线、节点能力不足、过期输出隔离均不重复派发。
- M2 场景验收：Codex 规划 → Claude Code 开发、Claude Code 各阶段不同模型、Codex 各阶段不同模型三种链路均可查看精确执行记录。
- M2 回归 `RequirementFlowServiceTest` 及现有需求工作区测试：原快捷流程仍只起一个规划和一个开发会话，阶段流程不触发旧自动派发。
- M3 `WorkItemAgentDispatchTest`：依赖顺序正确，同需求写会话最多一个；失败可按项重试，已完成项不重复执行，完成验收仍由人确认。

## 10. 风险与开放问题

| 编号 | 问题 | 口径 |
|---|---|---|
| R1 | 多会话增加上下文和模型成本 | 接受可选阶段成本；合并无评审且配置一致的连续阶段，保留快捷模式 |
| R2 | 不同 CLI 的权限和恢复能力不同 | 适配器显式声明能力，做本地版本验证；不支持则明确阻塞 |
| R3 | 修改已有自动流程可能重复启动开发 | 按运行模式/flowRunId 分流，唯一活动流程约束与重复事件回归为上线前置 |
| R4 | 上游文档修改使已有代码失去依据 | 版本快照、过期传播、变更草稿与人工确认，不自动回滚代码 |
| O1 | Word/PDF 的首发支持范围 | 本方案首期 Markdown/TXT；二进制正文解析作为单独后续交付 |
| O2 | 多 Agent 并行编码 | 本期阶段接力与 WI 串行；需隔离工作区、合并和冲突处理后另行开放 |
| O3 | 具体模型及认证方式 | 实施时读取部署节点能力和可用配置；本文不预设账号配额或模型可用性 |
