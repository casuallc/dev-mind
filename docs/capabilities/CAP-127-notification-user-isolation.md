# CAP-127 通知用户隔离

> 能力 ID：CAP-127 ｜ 分类：底座 ｜ 状态：已实现 ｜ 日期：2026-12-24
> 决策记录：
> 1. 采用**完整用户隔离**：项目类事件（构建/部署/测试/发版/集成/需求/安全等）只发给该项目成员，个人域（会话/问答/工时/全局仓库）只发给归属人，平台级事件（备份失败、工作区清理/释放、测试 emit 等）只发给管理员；外部推送与防打扰偏好同样按用户隔离。否决「仅前端过滤」「只做个人域」等半隔离方案。
> 2. **存量广播不动**：上线前已存在的 `recipient` 为空的历史通知保持原可见性（全员可按广播查看/标己读），不做回填迁移；新产生的通知一律按接收人扇出落行（每个接收人一条），显式定向事件（CAP-62 TargetedNotificationEvent）维持单条。
> 3. 扇出在 `NotificationService.emit` 内统一完成，业务模块无需感知成员关系；跨模块取「项目成员/管理员」名单经 `devmind-common` 新 SPI `NotificationAudienceProvider`（`devmind-project` 实现，`ObjectProvider` 探测，缺省回落旧广播语义以免单测/裁剪部署失联）。
> 4. WS 通知流补鉴权：握手经 `AccessTokenVerifier` 校验 `?access_token=` 或 Bearer，未认证直接 401 拒绝握手；连接绑定用户名，快照与增量只推送本人可见（本人 + 历史广播）的通知。
> 5. 外部通道（log/bark/wecom/feishu）一次逻辑事件每个通道最多实际发送一次（同一通知内容不分人头重复轰炸），是否发送按「任一接收人通过其个人防打扰门槛」判定，各接收人行 channelStatus 记录各自门槛结果。

## 1. 目的

CAP-06 通知中心落地后，除了 CAP-62 的成员变更定向站内信外，几乎所有通知都是广播（`notifications.recipient` 为空）：项目 A 的构建失败全站可见、个人问答等待输入全站可见，且 `/ws/notifications/stream` 无鉴权、任何匿名连接都能收到全部广播实时帧；防打扰偏好表 `notification_prefs` 的 `user_id` 列固定写死 `"local"`，实质是全局偏好，任何管理员修改会改变所有人的推送行为。随着多用户使用与项目成员模型（CAP-62/108）铺开，通知的内容敏感性与推送打扰面都需要按用户隔离。

本能力把「谁能收到、谁能看到、谁的偏好生效」收敛到用户维度：通知行按接收人落库、列表/未读/已读/动作只对本人可见（历史广播保留原状）、WS 流按用户鉴权并只推本人通知、偏好按当前登录账号独立保存。

## 2. 功能需求

### M1 接收人扇出与 WS/偏好隔离（已实施）

- **FR-01 接收人解析与扇出**：`NotificationService.emit` 统一解析接收人：
  - 草稿显式给出 `recipient`（定向通知，如 CAP-62 成员变更）→ 仅该接收人一条；
  - 否则有 `projectId` → 该项目全部有效成员（ACTIVE 且非系统身份 `local`）各一条；成员为空时回落有效管理员；仍为空时回落为旧广播行（`recipient` 为空，仅兼容无 SPI 兜底/测试场景）；
  - 否则（平台级事件）→ 有效管理员（`role=ADMIN`、ACTIVE、非 `local`）各一条；为空回落广播行。
  - 去重（`dedupMinutes` 窗口）按「事件类型 + 实体 + 接收人」逐接收人判定：某人已收过只跳过该人，其他接收人照常落行。
- **FR-02 个人域事件指向归属人**：会话（`WAITING_AUTH` / `WAITING_INPUT` / `SESSION_STARTED` / `session.completed`）、终端工作区闲置提醒、问答（`WAITING_AUTH` / `WAITING_INPUT` / `CHAT_STARTED`）通知的接收人取会话/工作区归属人（`created_by`），同时 `NotificationEvent` 增加 `recipient` 字段（保留 4 参 `of` 兼容旧调用，接收人为空）；`session.completed` 虽带 `projectId` 但属个人会话，只发会话归属人。
- **FR-03 领域事件来源口径**：`DomainEventNotificationListener` 按事件域判定接收人：
  - 个人域（`session.*` / `worklog.*` / `gitrepo.*`）：`actor` 为真实用户（非空、非 `local`/`system`）→ 定向 actor；否则按项目/平台规则；
  - 项目域（`build.*` / `deploy.*` / `test.*` / `release.*` / `integration.*` / `requirement.*` / `flow.*` 等，带 `projectId`）→ `recipient` 空，由 FR-01 按项目成员扇出；
  - 无 `projectId` 且无接收人（备份失败、定时清理完成、工作区释放失败、测试 emit 等）→ 平台级，由 FR-01 发管理员。
  - 各业务模块直接 `notificationService.emit(NotificationDraft)` 的项目作用域调用点已带 `projectId`，自动走成员扇出，无需改动。
- **FR-04 偏好按用户隔离**：`GET/PUT /api/notification-prefs` 读写当前登录账号（执行上下文用户名）的偏好行，`notification_prefs.user_id` 写入真实用户名，不再固定 `"local"`；首次无行时按空偏好默认值返回，保存时建行。启动种子不再创建 `local` 偏好行（存量 `local` 行原样保留不读不写）。`PUT /api/notification-prefs` 从按钮权限改为登录即可（服务只改本人行），后台页保存按钮仍由 `admin.notifications.action.save-prefs` 控制显隐。
- **FR-05 外部通道按次去重与个人门槛**：一次逻辑 `emit` 扇出 N 条接收人行时：
  - 站内中心通道（ws）逐行推给对应用户，不受阈值/免打扰/静默影响；
  - 外部通道（log/bark/wecom/feishu）对每个通道最多实际发送一次：若至少一个接收人按本人偏好（启用、阈值、免打扰时段、事件/会话静默）通过门槛，则发送一次并把该通道结果记到通过者行上；被本人偏好挡下的接收人行仍记各自的 `SKIPPED:threshold/quiet-hours/muted` 状态。单接收人场景与旧行为完全一致。
- **FR-06 WS 鉴权与按接收人推送**：`/ws/notifications/stream` 握手经 `NotificationHandshakeInterceptor` 校验凭据（`?access_token=` 优先，或 `Authorization: Bearer`），经 `AccessTokenVerifier` SPI 验签取用户名；缺失/非法/过期直接 401 拒绝握手（不升级 101）。连接建立后：
  - 初始快照只推该用户未读可见通知（本人定向 + 历史广播）最多 30 条；
  - 增量帧：定向通知只发给用户名匹配的在线连接，广播行（仅存量/兜底）发全部在线连接；ping→pong 不变。
  - 前端通知流连接携带当前 `access_token`，每次重连重新读取 token；退出登录断开后不再重连（未登录不建立连接）。
- **FR-07 存量广播保留现状**：`recipient` 为空的历史通知仍按「全员可见、任何人可标己读」处理（`VISIBLE_TO_USER` 条件不变），不做数据回填/清理；新通知不再产生广播行（除 FR-01 兜底）。
- **FR-08 工具与测试 emit**：通知域工具（`list_notifications` / `count_unread_notifications` / `mark_notifications_read`）沿用执行上下文（智能体工具执行器按 actor 建立的用户上下文）读取/操作当前用户的可见通知；无真实用户上下文时不回退 `local` 而返回失败提示。`POST /api/notifications/emit` 测试通知按平台级发管理员，返回落行结果中优先当前用户的那一条。

## 3. 否决方案

- **只在列表接口过滤、行仍广播**：WS 推送与外部通道（bark/企微/飞书）仍会把人头不对的通知发出去，且无法按用户做免打扰；否决。
- **行挂 JSON 接收人数组**：现有列表/未读/已读 SQL 与 CAP-62 定向单接收人模型冲突，也不利于逐人已读与逐人去重；否决，改为一人一行扇出。
- **历史广播回填给所有现有用户**：会产生大量历史噪音且无法还原当时语义；否决，保留现状（FR-07）。
- **WS 仅靠前端不传 token 做「软隔离」**：匿名连接仍能收到广播帧；否决，握手硬校验。
- **外部通道也逐接收人发送**：一次构建失败给 5 个成员各发 5 条手机推送，打扰放大；否决，按次去重 + 任一通过门槛即发。
- **偏好完全放个人设置页并删掉后台防打扰页签**：会拆掉 CAP-06 FR-07 既有后台入口与按钮权限；本次只改偏好归属语义，入口不迁移（见 O1）。

## 4. 架构与模块归属

- `devmind-common`：
  - 新增 SPI `com.devmind.common.notification.NotificationAudienceProvider`（`List<String> projectMembers(String projectId)`、`List<String> admins()`，约定只返回可接收站内通知的有效真实用户）；
  - 新增 SPI `com.devmind.common.notification.AccessTokenVerifier`（`Optional<String> verify(String token)` 返回用户名）；
  - `NotificationEvent` 增加 `recipient` 字段与 5 参 `of`。
- `devmind-project`：`NotificationAudienceAdapter` 实现 `NotificationAudienceProvider`（项目成员取 `ProjectMemberRepository.findByProjectId` 并经 `IdentityService` 校验用户有效且非 `local`；管理员取 `UserRepository` 中 `role=ADMIN`、ACTIVE、非 `local`）。
- `devmind-auth`：`JwtAccessTokenVerifier` 实现 `AccessTokenVerifier`（委托 `JwtCodec.verify` 取 `subject`）；`ApiPermissionCatalog` 移除 `PUT /api/notification-prefs` 的按钮权限规则。
- `devmind-notification`：
  - `NotificationService`：注入 `ObjectProvider<NotificationAudienceProvider>`（第 9 个构造参数）；`emit` 改为解析接收人→逐人落行（去重按人）→分组分发（外部通道按次去重）；`draftFrom` 透传 `recipient`；偏好读写按当前用户（`getPrefsFor(user)`、`defaultPrefs(user)`）；种子不再写 `local` 偏好行；
  - `DomainEventNotificationListener`：按 FR-03 判定个人域接收人，补齐 `gitrepo` 等领域中文标签；
  - `NotificationHandshakeInterceptor` + `NotificationWebSocketConfig` 注册拦截器；`NotificationWsHandler` 按连接用户名路由快照与增量帧；`NotificationRepository` 移除仅广播快照查询；
  - `NotificationTools`：无真实用户上下文时返回失败，不落 `local`。
- `devmind-session` / `devmind-chat`：`SessionManagerService`、`TerminalWorkspaceReminderJob`、`ChatManagerService` 的事件发布点补接收人（归属人）。
- `frontend/src/features/notifications`：`store.ts` 连接 URL 追加 `access_token`，每次重连取最新 token，未登录不连接；`NotificationPrefsPanel.tsx` 文案改为当前账号个人偏好；`api.ts` 无接口变化。
- 依赖方向：`devmind-notification` 仅依赖 `devmind-common`（两 SPI 定义在 common）；实现方 `devmind-project`/`devmind-auth` 由运行时以 bean 提供，`ObjectProvider` 探测，无反向依赖。

## 5. 数据模型

无新表、无列新增、无手工 ALTER：

- `notifications.recipient`（既有列，长度 64，可空）：新行一律写入接收人用户名（扇出逐人一行）；为空仅剩历史广播行与无 SPI 兜底行。
- `notification_prefs`（既有表，`user_id` 主键）：新行的 `user_id` 为真实用户名；存量 `user_id='local'` 行保留不删不读不写。偏好缺失按默认空偏好处理，无迁移脚本。
- 既有索引/查询不变；`NotificationRepository` 删除仅广播未读查询方法。

## 6. API 概要

无新增端点；以下既有端点语义调整：

```
GET    /api/notifications              仅返回 [历史广播 + recipient=当前用户] 的通知
GET    /api/notifications/unread-count 同上口径未读数
POST   /api/notifications/{id}/read    他人定向通知 404（不变）
POST   /api/notifications/read-all     仅标当前用户可见未读
GET    /api/notification-prefs         读写当前登录账号偏好（不再读 "local" 行）
PUT    /api/notification-prefs         登录即可（原按钮权限规则移除）；只改本人偏好
POST   /api/notifications/emit         平台级测试通知→管理员；返回优先当前用户的行
WS     /ws/notifications/stream?access_token=<jwt>   未认证 401；帧只含本人可见通知
```

错误码：WS 握手未认证返回 HTTP 401（不升级）；工具无登录上下文返回工具失败（`INVALID_ARGUMENTS` 以外的既有失败结果）。

## 7. 安全

- 通知可见性以行接收人为准：列表/未读/标读/快捷动作对非接收人一律 404（沿用 `visibleToCurrent` + CAP-108 OWNER_ONLY），ADMIN 也不额外放行定向通知。
- WS 握手硬鉴权，匿名或无效 token 直接 401，杜绝广播帧被未登录连接窃听；快照与增量均按连接用户名过滤，不再存在「无身份只推广播」的旁路。
- 偏好端点只读写当前登录账号行，请求体不含用户标识，无法借 PUT 改他人偏好。
- 管理员名单只含有效 ADMIN 账号，系统身份 `local` 与停用账号不会成为接收人；项目成员名单过滤停用/已删除用户。
- 外部通道配置（webhook/key）仍仅 ADMIN 可读写；外部通道一次逻辑事件最多发送一次，不因扇出放大外发面。

## 8. 里程碑

- M1（已交付）：CAP-127 文档；common 两 SPI 与 `NotificationEvent.recipient`；project/auth 实现；`NotificationService` 接收人扇出/逐人去重/外部通道按次去重/偏好按用户隔离/种子调整；领域监听器与 session/chat 生产者接收人；WS 握手鉴权与按用户推送；通知工具上下文口径；前端 WS token 与偏好文案；单测与 E2E 用例。

## 9. 验收标准

- 单测：`NotificationAudienceFanoutTest`（显式接收人单行、项目成员扇出、成员为空回落管理员、管理员扇出、无 SPI 回落广播、逐人去重、外部通道按次发送与按人门槛状态）；偏好隔离用例（不同用户读写互不影响）；`DomainEventNotificationListenerRecipientTest`（个人域/项目域/平台域判定）；`NotificationHandshakeInterceptorTest`（无 token/坏 token 401、query 与 Bearer 通过并写入用户名）；`NotificationWsHandler` 路由用例（定向只发匹配连接、快照只含本人可见）；既有 3 个通知测试与 flow 两处 `FakeNotificationService` 构造适配；`mvn -q test` 全量通过。
- 前端：`npx tsc -b`、`npm run build` 通过；WS 连接 URL 带 `access_token`。
- E2E（`tests/e2e/cases.py` → `regression.notification-user-isolation`）：
  1. 项目成员 A、B 与项目外 C：项目内事件通知只出现在 A、B 列表且 recipient 为各自用户名，C 与 admin 列表不可见，C/admin 标读 404；
  2. 个人会话/问答类通知（可用测试 emit 显式接收人覆盖 + 真实域事件）不串号；
  3. 平台级测试 emit 只出现在管理员列表；
  4. 偏好：A 保存免打扰时段/静默事件类型后 B 的偏好不变；
  5. WS：无 token/坏 token 握手非 101；带 A 的 token 连接只收到 A 的通知帧，收不到 B 的定向帧。
- 文档：CAP-06「落地现状」与 `docs/design/system-overview.md` 通知/WS 安全边界同步更新。

## 10. 风险与开放问题

| 编号 | 项 | 口径 |
|---|---|---|
| R1 | 项目成员变动后历史通知不跟随 | 通知按落行时接收人固化，退组成员仍能看到自己名下历史；接受（通知是投递事实，不是权限视图） |
| R2 | 管理员/成员名单扇出放大落行数 | 成员规模为团队级（十人量级），每人一行；接受，不引入异步批量投递 |
| R3 | 存量广播行仍全员可见 | 按决策保留现状；新事件不再产生广播行，随时间自然衰减 |
| R4 | 外部通道按「任一接收人通过」发送 | 通知内容不含接收人私有信息（来自项目实体的同一文案）；若未来出现逐人差异化文案需重新设计 |
| O1 | 普通用户的防打扰偏好入口 | 当前偏好 UI 仍在后台「系统设置→防打扰」（仅 ADMIN 可见）；普通用户偏好默认为空，个人设置页入口待后续补（本能力只落数据与权限隔离） |
| O2 | 无 `NotificationAudienceProvider` 的裁剪部署 | 回落旧广播语义；devmind-app 组装必然含 project+auth，仅测试或裁剪场景触发 |
| O3 | 其他 WS 流（`/ws/sessions`、`/ws/chats` 等）鉴权 | 不在本能力范围，各自既有口径不变 |
