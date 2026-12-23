# CAP-123 知识查询独立菜单（知识查询）

> 能力 ID CAP-123 ｜ 分类 前端体验 ｜ 状态 **已交付（M1，2026-12-22）** ｜ 日期 2026-12-22
>
> 决策记录。
> - **问题**：「检索」与「问答」是消费侧高频动作，却埋在「知识收集」生产侧菜单的六/七个页签里，与收集/分析/审核/授权的管理动线混在一起；CAP-120 否决的拆页方案（O1）随用户量与问答上线（CAP-122）收益已覆盖成本。
> - **决策**：检索与问答抽出为独立后台菜单（`/admin/query`，初名「查询」，2026-12-23 更名「知识查询」——菜单节点 key/路径不变，`syncCatalog` 启动同步标题，存量库免迁移），页内两个页签——**问答在前**、检索在后；知识收集保留 资料 → AI 分析 → 知识库 → 来源 → 授权 的生产动线。
> - **权限平滑迁移**：新增 `admin.query` 菜单与 `admin.query.tab.qa`/`admin.query.tab.search` 页签节点，默认授权经 `seedFromKeys` 从原 `admin.knowledge.tab.qa`/`admin.knowledge.tab.search`（菜单节点自身从 `admin.knowledge`）复制，存量角色授权零手工迁移；原两个页签节点下架 retired（不物理删，授权留作种子源）。
> - **视图零改动**：`QaView`/`SearchView` 组件原样复用，REST 契约、API 闸（ApiPermissionCatalog）一律不变。

## 1. 目的

把知识「消费」（查与问）从知识「生产」（收集→分析→审核）中分离：消费侧用户少一次页签定位，生产侧页签回归单一任务链。

## 2. 功能需求

### M1 菜单拆分与权限迁移

- **FR-01 新菜单「知识查询」**。后台「知识库」分组新增菜单（`/admin/query`，图标 search，排序紧随知识收集；初名「查询」，2026-12-23 起名「知识查询」），页内 Segmented 两个页签：**问答**（默认）→ **检索**。
- **FR-02 知识收集页签收敛**。KnowledgePage 移除 检索/问答 两个页签，保留 资料 → AI 分析 → 知识库 → 来源 → 授权。
- **FR-03 权限节点迁移**。新增 `admin.query`（MENU）+ `admin.query.tab.qa`/`admin.query.tab.search`（TAB），默认授权 seed 自原 knowledge 对应节点；原 `admin.knowledge.tab.search`/`admin.knowledge.tab.qa` 从目录下架（retired，存量授权保留作种子）。
- **FR-04 视图与跳转不变**。`SearchView`/`QaView` 原样复用；资料/条目详情页仍挂在 `/admin/knowledge/*`，检索命中与问答引用的跳转目标不变。

## 3. 否决方案

| 方案 | 决策依据 |
|---|---|
| 复用原 `admin.knowledge.tab.*` 节点挂到新菜单 | 跨父节点悬挂页签破坏目录树（TAB 的 parentKey 必须指向所属 MENU），授权树展示混乱 |
| 物理删除原页签节点 | 违反目录治理（只 retired 不删），且存量授权是新节点的种子源 |
| 检索/问答拆成两个独立菜单 | 两个页签同属「查询」动线，拆两个菜单徒增侧栏占位 |

## 4. 架构与模块归属

- 后端：仅 `devmind-auth` 的 `MenuCatalog`（新增菜单/页签行 + 下架两行），`MenuPermissionService` 的 seedFromKeys 机制原生支持，无服务代码改动。
- 前端：`frontend/src/features/knowledge/pages/QueryPage.tsx`（新页面，复用同 feature 的 QaView/SearchView）；`KnowledgePage.tsx` 移除两页签；`App.tsx` 注册 `/admin/query`；`menuIcons.tsx` 补 search 图标映射。
- 无新模块、无 SPI、无 REST/DB 变更。

## 5. 数据模型

无表结构变更。`menu_items` 增 3 行（启动同步落库），原 2 个页签行 `retired=1`；`role_menu_grants` 由同步逻辑按 seedFromKeys 补种子。

## 6. API 概要

无新端点。菜单下发走既有 `GET /api/menus/*`。

## 7. 安全

- 页签可见性 = 目录 ∩ 角色授权（前端 usePermittedView + 后端 visibleMenus），ADMIN 恒全量。
- 检索/问答的 API 均为读类或 owner 隔离（CAP-122 问答不设 API 闸、服务层 404 隔离），问答总结回流仍需 `admin.knowledge.action.contribute`（不变）。

## 8. 里程碑

| 里程碑 | 内容 | 状态 |
|---|---|---|
| M1 | 菜单/页签拆分 + 权限种子迁移 + 前端 QueryPage | 已交付（2026-12-22） |

## 9. 验收标准

- 后台「知识库」分组出现「知识查询」菜单，默认落在「问答」页签，可切到「检索」。
- 知识收集菜单不再出现 检索/问答 页签，其余页签与操作不变。
- 原拥有 `admin.knowledge.tab.qa`/`tab.search` 授权的非 ADMIN 角色，升级后无需手工调整即可见新菜单与对应页签（种子复制验证）。
- 检索命中跳资料/条目详情、问答引用跳条目详情均正常。

## 10. 风险与开放问题

-  retired 节点仍在角色授权树中展示（治理口径：只下架不删），不清理；若后续观感差可在授权树过滤 retired。
- 旧链接 `/admin/knowledge?view=search|qa` 不再命中页签（回落默认「资料」页），不做兼容跳转（后台菜单，传播面小）。
