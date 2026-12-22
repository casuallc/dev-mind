# CAP-124 个人待办（Todo）

> 能力 ID：CAP-124 ｜ 分类：个人效率 ｜ 状态：已实现 ｜ 日期：2026-12-22
> 决策记录：待办做成**独立模块 devmind-todo + 独立三张表**，与工作日志（devmind-worklog）
> 完全解耦——`worklog_entries` 的 TODO/DOING 语义已被 CAP-90 日计划条目占用，混入会漏进
> 日报/周报与工时统计；待办无项目归属、无工时、无对外关联（需求/Jira/KR/计划一律不挂），
> 属主私有（owner-only，无管理端横查）。进度语义钉死：有子任务 → 按勾选比例推导；
> 无子任务 → 用户手填；DONE 强制 100，反向不重置。

## 1. 目的

开发者日常有大量「不构成需求、不进工作日志、不值得建工单」的私事型待办（读完某篇文档、
跟进一次沟通、跑一趟流程）。当前平台只有工作日志条目（按日组织、进日报/周报统计）与
计划项（周方向），都不适合承载这类「无日期归属、随手记随手勾」的轻量事项。

需要一个个人级待办清单：标题 + Markdown 正文 + 子任务勾选 + 进展记录 + 标签/优先级/截止日期，
列表按「未完成优先、到期日临近优先」排序，只属于本人，不进任何报表。

## 2. 功能需求

### M1 后端（devmind-todo）

- **FR-01 待办 CRUD**：`POST/PUT/DELETE /api/todos(/id)`。字段：title（必填 ≤256）、
  contentMd（Markdown，CLOB）、status（TODO/DOING/DONE/DROPPED，非法值 400）、
  priority（HIGH/MEDIUM/LOW，默认 MEDIUM）、tags（List\<String\>，≤8 个、单个 ≤32 字符，
  服务端 trim + lowercase + 去重后归一化为 `,reading,fitness,` 形态入库，空存 NULL）、
  dueDate（可空）、progress（0–100，可空）。
- **FR-02 列表查询**：`GET /api/todos?status=&priority=&tag=&keyword=&page=0&size=20`，
  返回 `{items,total,page,size}`；size 取值 1–200，越界 400。keyword 同时模糊匹配
  title 与 content_md（CLOB 比较走 `lower(cast(x as string))`）。tag 为精确匹配
  （`,work,` 不命中 `,workout,`）。默认排序：未完成（TODO/DOING）在前 → due_date 升序
  （NULL 排最后，显式 `Sort.NullHandling.NULLS_LAST`）→ 优先级 HIGH>MEDIUM>LOW →
  updated_at 倒序；已完成/已放弃组内按 updated_at 倒序。
- **FR-03 进度语义**：有 ≥1 条子任务 → progress = round(done*100/total)，服务端在每次
  勾选/增删子任务时重算，前端手填值被忽略；无子任务 → progress 取用户手填值。
  状态置 DONE 强制 progress=100；DONE 改回 TODO/DOING **不重置** progress；
  DROPPED 不动 progress。
- **FR-04 子任务（checklist）**：`POST /api/todos/{id}/items`、
  `PUT/DELETE /api/todos/{id}/items/{itemId}`（content 和/或 done，done 为 Boolean 包装）。
  子任务按 sortNo 升序返回。每次变更后按 FR-03 重算父待办进度。
- **FR-05 进展记录**：`POST /api/todos/{id}/notes`（contentMd 必填非空白）、
  `DELETE /api/todos/{id}/notes/{noteId}`。追加式、可删除，按 created_at 倒序返回。
- **FR-06 详情聚合**：`GET /api/todos/{id}` 返回 TodoDetailView = 待办本体 +
  子任务（sortNo 升序）+ 进展记录（created_at 倒序）。
- **FR-07 标签清单**：`GET /api/todos/tags` 返回本人全部待办的去重标签集合
  （服务端解析 tags 列），供前端筛选下拉。
- **FR-08 属主隔离**：所有读写按当前登录人过滤；他人 id 一律 404（读/改/删同口径）。
  子资源寻址必须同时校验 itemId/noteId 属于该 todo 且 todo 属于当前用户，否则 404
  （防 IDOR）。无管理端横查接口。
- **FR-09 权限接线**：菜单 `top.todo`（顶栏「待办」/todos，icon check-square，sortNo=55，
  介于工作日志 50 与设置 60 之间）+ 写动作 `top.todo.action.manage`；写接口在
  ApiPermissionCatalog 映射该动作（GET 不设规则，走菜单授权）；能力侧
  TodoOperationCatalog 注册 `todo.item.manage`（WRITE，ADMIN/DEVELOPER，
  GrantRule.anyOf("top.todo.action.manage")，ResourcePolicies.OWNER_ONLY）。

### M2 前端（features/todo）

- **FR-10 待办页 /todos**：个人级页面（无项目页签条）。标题「待办」+ 状态 Segmented
  （全部/未开始/进行中/已完成/已放弃）；副标题一行说明；筛选行：标签 Select
  （选项来自 FR-07）、优先级 Select、关键词 Input.Search；extra：刷新 + 新建待办
  （无 `top.todo.action.manage` 时隐藏）。FitTable 服务端分页（page/size 传后端）。
  列：标题（点击开详情抽屉）、状态 Tag、优先级 Tag（HIGH 红/MEDIUM 蓝/LOW 默认）、
  标签 Tags（溢出 Tooltip）、进度 Progress、截止日期 YYYY-MM-DD（未完成且过期红字）、
  更新时间（fmtTime）、行操作（完成/放弃/删除，纯文本按钮，仅删除 danger，受 canAction 控制）。
  空态给「新建待办」引导。
- **FR-11 新建/编辑抽屉**：标题、Markdown 正文 TextArea、状态、优先级、标签
  （Select mode="tags"）、截止日期 DatePicker、进度 Slider 0–100（待办有子任务时禁用，
  提示「由子任务勾选推导」）。destroyOnHidden，底部右对齐 取消/保存。
- **FR-12 详情抽屉**：正文 Markdown 渲染（共享 Markdown 组件）；子任务勾选
  （PUT items/{itemId} 后刷新进度）、增删；「当前进展」时间线（created_at 倒序）+
  输入框追加（POST notes）+ 逐条删除。
- **FR-13 路由与菜单**：App.tsx 注册 `/todos`（个人级，不进项目上下文）；
  menuSelectedKey 两处前缀映射；menuIcons 注册 `check-square`。侧边菜单数据来自
  后端 MenuCatalog，前端不另存菜单数据。

## 3. 否决方案

- **否决：作为 `worklog_entries` 的新 entryType 实现**。`worklog_entries` 的 TODO/DOING
  语义已被 CAP-90 日计划条目占用（日粒度滚转、CARRIED 链接、与条目的 TODO→DOING 自动
  状态机）。把个人待办塞进去会漏进日报/周报生成与工时统计，且必须给待办伪造 workDate、
  承接滚转语义，语义错配；另建独立表与模块，互不可见（工作日志接口永不返回待办数据）。
- **否决：管理端查看他人待办**。待办是纯私域数据，不提供 ADMIN 横查/审计界面；
  OWNER_ONLY 资源策略不被 ADMIN 扩展。若未来需要团队任务，走需求/工作项主线而非放宽此边界。
- **否决：外联字段（requirement_id/jira_issue_key/plan_item_id）**。保持零耦合；
  需要追溯时在正文 Markdown 里写链接，不做结构化关联。

## 4. 架构与模块归属

新模块 **devmind-todo**（包 `com.devmind.todo`），分层 model/repo/dto/service/controller/authz，
依赖 devmind-common（错误码/授权 SPI）、devmind-auth（IdentityService.currentActor()）、
spring-boot-starter-web/data-jpa/validation。devmind-app 增加依赖完成组装。

```text
devmind-app ──► devmind-todo ──► devmind-common（ErrorCode / OperationSpec SPI）
                             └─► devmind-auth（IdentityService / 菜单与接口权限目录）
```

权限接线只增不改：MenuCatalog 加 top.todo 菜单与 manage 动作；ApiPermissionCatalog
加 /api/todos/** 写规则；devmind-todo 自带 TodoOperationCatalog（CAP-108 OperationSpecProvider）。
**禁止改动 devmind-worklog 的实体/服务/控制器/表结构。**

## 5. 数据模型

JPA 自动 DDL（ddl-auto=update），三张新表，主键 Long IDENTITY（平台惯例；
worklog_entries 的 String uuid 是有文档记录的历史特例，不仿效）。无数据库外键；
删除待办由服务层先删子行。

```sql
-- 待办本体
todo_items (
  id          bigint identity primary key,
  user_id     varchar(64)  not null,
  title       varchar(256) not null,
  content_md  longvarchar(16777216),          -- @JdbcTypeCode(SqlTypes.LONGVARCHAR)
  status      varchar(16)  not null default 'TODO',    -- TODO/DOING/DONE/DROPPED
  priority    varchar(16)  not null default 'MEDIUM',  -- HIGH/MEDIUM/LOW
  tags        varchar(512),                      -- 归一化 ,a,b,；空为 NULL
  due_date    date,
  progress    integer,                           -- 0-100，可空
  created_at  timestamp, updated_at timestamp
) index (user_id, status), (user_id, due_date);

-- 子任务勾选
todo_checklist_items (
  id         bigint identity primary key,
  todo_id    bigint      not null,               -- 无 FK，服务层级联
  content    varchar(512) not null,
  done       boolean     not null default false,
  sort_no    int         not null,
  created_at timestamp
) index (todo_id);

-- 进展记录（追加式，可删）
todo_progress_notes (
  id         bigint identity primary key,
  todo_id    bigint      not null,
  content_md longvarchar(16777216),
  created_at timestamp
) index (todo_id);
```

## 6. API 概要

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | /api/todos | 分页列表（status/priority/tag/keyword/page/size），属主隔离 |
| POST | /api/todos | 新建 |
| GET | /api/todos/{id} | 详情（本体+子任务+进展） |
| PUT | /api/todos/{id} | 编辑 |
| DELETE | /api/todos/{id} | 删除（级联子行） |
| GET | /api/todos/tags | 本人去重标签集合 |
| POST | /api/todos/{id}/items | 加子任务 |
| PUT | /api/todos/{id}/items/{itemId} | 改子任务（content/done） |
| DELETE | /api/todos/{id}/items/{itemId} | 删子任务 |
| POST | /api/todos/{id}/notes | 加进展记录 |
| DELETE | /api/todos/{id}/notes/{noteId} | 删进展记录 |

写接口权限：top.todo.action.manage；GET 无独立规则（走菜单授权）。

## 7. 安全

- 全部接口属主隔离，他人 id 一律 404（不区分「不存在」与「无权」，防枚举）。
- 子资源寻址双重校验（itemId/noteId ∈ todo ∧ todo ∈ 当前用户），防 IDOR。
- 无管理端横查接口；ADMIN 不因角色扩展获得他人待办可见性。
- 无凭证、无外部调用、无文件落盘，暴露面收敛于 REST 输入校验（长度/枚举/范围 400）。

## 8. 里程碑

- **M1（已交付）**：FR-01～FR-09 —— devmind-todo 模块、三表、REST、权限接线、服务层单测。
- **M2（已交付）**：FR-10～FR-13 —— features/todo 页面与抽屉、路由/菜单注册、E2E 用例。

## 9. 验收标准

### M1

- `mvn -q test` 全绿（含 devmind-auth 菜单/接口权限目录回归）。
- 单测覆盖：属主隔离（他人读/改/删 404、跨 todo 子资源寻址 404）、非法 status 400、
  DONE 强制 progress=100、子任务比例推导进度与子任务清空后回到手填、标签归一化
  （大小写/空白/去重）与精确匹配（work 不命中 workout）、默认排序（未完成优先、
  due_date NULL 最后、优先级次序）。
- curl 验证：普通用户 POST/GET /api/todos 正常；另一用户 token 访问该 id → 404；
  GET /api/worklog/entries 不含待办数据。

### M2

- `cd frontend && npx tsc -b` 与 `npm run build` 通过。
- E2E `tests/e2e/cap124-personal-todo`（普通用户）：建→改→加子任务→勾选（进度按比例变）
  →记进展→完成（进度=100）→放弃→删除全链；B 用户访问 A 的待办 404；工作日志/日报/周报
  接口不含待办数据。跑完无残留进程。
- 布局自检 `node tests/legacy/ui/e2e-layout-pages.mjs` 无新增 /todos 溢出告警。

## 10. 风险与开放问题

| 编号 | 内容 | 口径 |
|------|------|------|
| R1 | 单用户待办量增长后 tags 列解析成本 | 接受：tags 归一化 varchar(512)，列表页只传回 tag 精确匹配，/tags 全量解析在个人量级无压力 |
| R2 | 无子任务的待办 progress 手填可能与勾选心智冲突 | 缓解：前端在有子任务时禁用 Slider 并提示推导口径 |
| O1 | 是否需到期提醒（通知中心通道） | 待决：本期不做，观察使用率后再立 CAP |
