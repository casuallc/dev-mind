# Dev-Mind 更新日志

> 本文件随分发包一起发布，控制台「更新日志」页面读取并渲染。
> 仅 `## [版本号] - 发布日期` 形式的段落对控制台可见；`## [Unreleased]` 永远不展示。
> 变更类型使用二级小节：新增 / 优化 / 修复 / 破坏性变更（兼容 Added/Improved/Fixed/Breaking）。
> 每个发布段落带 `- 提交：<shortsha>` 元信息行，作为「当前部署」对照与下一段落的生成锚点。
> **发布段落由 scripts/changelog-gen.py 在打包时自动生成（CAP-87 M4），勿手工新增**；
> 想人工润色下一版公告，写在 `## [Unreleased]` 段内，打包时优先并入并清空。

## [Unreleased]

<!-- 可选：在此人工起草下一版公告，打包时优先转正并清空；留空则按提交记录自动生成。 -->

## [0.1.0-20261224+8ae3d23] - 2026-12-24

- 提交：8ae3d23
- 关联：CAP-127

### 新增

- **frontend**：通知 WS 连接携带 access_token，防打扰偏好文案改为当前账号个人偏好（f7dfebc）
- **notification**：通知用户隔离——接收人扇出/逐人去重/偏好按用户/外部通道按次去重/WS 握手鉴权（9ccab9a）

### 修复

- **auth**：系统设置页签扁平化为通知通道/防打扰/数据备份三个平铺页签（e3c9d8b）

## [0.1.0-20261223+af312ac] - 2026-12-23

- 提交：af312ac

### 新增

- **frontend**：Agent 节点详情页新增 Runner 配置查看与生成抽屉（af312ac）
- **agent**：新增节点 runner.json 完整配置生成与 27 项参数说明端点（b7b848d）
- **auth**：新增后台系统设置菜单，用户通知与数据备份并入页内页签（8abae38）

## [0.1.0-20261223+401156a] - 2026-12-23

- 提交：401156a
- 关联：CAP-125

### 新增

- **frontend**：数据备份新增传输目标配置（仅本地/挂载盘/SSH 分段选择与条件字段）与记录表传输状态列、传输失败重传按钮（CAP-125 M2）（11cb14c）
- **backup**：备份产物传输（CAP-125 M2：LOCAL_DIR/SSH 复制 + sha256 复核、远端仅清理 devmind- 前缀且月度归档豁免、传输失败持久化+backup.transfer_failed 通知、POST /{id}/transfer 重传、SSH 字段联表与 shell 元字符校验、/transfer 权限点与 12 项单测）（2576eb5）
- **site-crawler**：CAP-125 M1 网站爬取 CLI 工具——BFS 递归+语义容器/readability 正文提取+Playwright 渲染回退+SQLite 增量续跑+robots 礼貌抓取，rabbitmq.com 冒烟 12 页 0 失败（606b1f9）
- **frontend**：设置页新增「数据备份」视图（CAP-125：状态卡/非 PG 整页置灰/策略表单/分页记录表 sha256 Tooltip 与错误展开/立即备份轮询刷新，保存与触发按权限门控）（1b4f65e）
- **auth**：登记数据备份菜单 top.settings.tab.db-backup 与 manage-db-backup 写权限点（CAP-125，纯增量）（7c06ff6）
- **backup**：新增 devmind-backup 模块（CAP-125 M1：配置/记录两表、小时级 tick 调度、pg_dump 子进程备份+大小/SHA-256/pg_restore --list 校验、每日保留+月度归档、失败与超期 P1 通知、/api/backups REST、非 PG 显式不可用，33 项单测）（0e78588）
- **knowledge**：知识问答交互对齐 /chats——草稿式新会话（输入即开问不落空会话）、无会话自动进草稿、会话标题搜索、回答生成中锁输入、首问后自动刷新列表标题（8464f46）

### 修复

- **site-crawler**：PageRow 补齐 file 字段——--full 重抓命中内容哈希判重时 AttributeError 崩溃，SQL 同步补 file 列（rabbitmq 542 页全量验证通过）（16aa3fe）

## [0.1.0-20261223+b0669fd] - 2026-12-23

- 提交：b0669fd
- 关联：CAP-124

### 新增

- **frontend**：待办页 /todos（列表+筛选+服务端分页、新建/编辑抽屉、详情抽屉含子任务勾选与进展时间线，CAP-124 M2）（846e0a5）
- **auth**：登记待办菜单 top.todo 与 /api/todos/** 写操作权限点（CAP-124，纯增量）（e48daf4）
- **todo**：新增 devmind-todo 模块（CAP-124 M1：三表模型/属主隔离/子任务进度推导/进展记录，15 项服务单测）（c21efa6）

## [0.1.0-20261222+a1a688c] - 2026-12-22

- 提交：a1a688c
- 关联：CAP-62

### 新增

- **frontend**：后台项目管理列表补成员管理入口与可见性列（CAP-62 FR-02 ADMIN 通道）（a1a688c）
- **project**：新建项目默认可见性可配 devmind.project.default-visibility（CAP-62 FR-01）（fe02743）

## [0.1.0-20261222+20f6d5a] - 2026-12-22

- 提交：20f6d5a
- 关联：CAP-62, CAP-108, CAP-121

### 新增

- **agent**：安装脚本自动内置平台 CA，免手工准备 PEM（CAP-121 FR-11）（ec5684e）
- **frontend**：非项目成员只读体验——写操作禁用与引导提示（CAP-62 FR-05）（dcc337b）
- **project**：项目视图补 writable 标记支撑只读体验（CAP-62 FR-05）（06d50e0）
- **notification**：通知实例操作接 OWNER_ONLY 授权（CAP-108 M2）（0e3f2b1）
- **chat**：问答实例端点接 OWNER_ONLY 授权（CAP-108 M2）（c9d0e43）
- **flow**：流程与验证入口接数据权限（CAP-108 M2）（3432e50）
- **docs**：文档域接数据权限——项目文档按归属判定/全局文档沿用现状/列表检索范围过滤（CAP-108 M2）（c2ff55d）
- **test**：测试域数据权限接线——操作目录/实例反查 require/全局列表可读范围过滤（CAP-108 M2）（f815943）
- **project**：托管端点补数据权限——构建步骤挂 build.read/manage、发版配置挂 release.read/config（CAP-108 M2）（7f845ba）
- **release**：发版域数据权限接线——操作目录（含 release.config）/实例反查 require（CAP-108 M2）（cb0178f）
- **deploy**：部署域数据权限接线——操作目录/实例反查 require/确认与执行同权（CAP-108 M2）（2edf4bd）
- **build**：构建域数据权限接线——操作目录/实例反查 require/历史项目级判定（CAP-108 M2）（520aad0）
- **dashboard**：仪表盘聚合按可读项目范围过滤（CAP-108 M2）（0d2d6e0）
- **session**：会话域数据权限接线——操作目录/实例反查 require/全局列表可读范围过滤（CAP-108 M2）（c701a60）
- **frontend**：项目成员管理界面——概览页成员卡（列表/添加/移除/负责人转让/可见性切换）（370b39b）
- **project**：项目成员管理闭环——成员增删/角色变更/负责人转让/可见性切换（CAP-62 FR-02）（41320de）
- **worklog**：工作日志支持个人执行节点设置——设置页可选 agent runner 节点（默认跟随路由）；存 worklog_user_settings.agent_node_id，保存即校验节点存在性，空白串清除；AI 生成会话显式路由到该节点（优先于空间亲和），新建空间亲和也取个人设置；补单测与 E2E（存取/400 校验/显式路由/清除后回落亲和）（ebd527c）
- **notification**：站内通知引入接收人——targeted 通知仅当事人可见（CAP-62 FR-04 前置）（76cbc41）

### 优化

- **common**：OwnerOnlyPolicy 上移 devmind-common 供个人域复用（CAP-108 M2）（e4f5cc7）

### 修复

- **session**：已清理工作区禁止继续对话（e2babc4）
- **session**：启动对账前回放历史并续接实时订阅（2f58c71）
- **agent-runner-go**：保留Git失败子命令及脱敏诊断详情（7b37445）

## [0.1.0-20261222+d45345b] - 2026-12-22

- 提交：d45345b

### 新增

- **integration**：连接测试追加 git ls-remote 探测——API（/user）仅需 read_api，PAT 缺 read_repository 时 API 全绿而 clone/push 全 401（194 amdc-console 实踩）；API 通过后对关联仓库探 git 鉴权，失败判整体失败并点名 scope，无可探仓库时文案明示未探测（d45345b）
- **frontend**：查询页 /admin/query（问答+检索两页签，问答默认）——复用 QaView/SearchView；知识收集移除检索/问答页签回归生产动线；补 search 图标映射（1872659）
- **auth**：菜单目录新增「查询」菜单与 tab.qa/tab.search 页签——默认授权 seed 自原 knowledge 对应节点（存量角色零迁移），原 admin.knowledge.tab.qa/search 下架 retired（789cb6d）

### 修复

- **integration**：withToken 支持 BASIC 凭据——"username\npassword" 原样内嵌 URL 含换行必炸，转写为 user:pass userInfo（抽出 userInfoFor）（9b3734f）
- **frontend**：编辑项目回显远端仓库地址——ProjectView 不含 remoteUrl，表单此前恒为空；现编辑 CLONE 项目时拉取主库记录回显 remoteUrl/integrationId（后端 null=保持，原样保存无副作用）（032fd4a）
- **scripts**：build-dist.sh 增加 go 常见安装路径回退探测——本机 go 解压装在 ~/go/go1.26.4 不在 PATH，deploy-194 全量构建直接失败；与 deploy-common.sh 的 JDK 21 回退同思路，取最新版本目录（08135e9）

## [0.1.0-20261218+3b06718] - 2026-12-18

- 提交：3b06718

### 修复

- **knowledge**：ai-summary 提示词注入分类字典编码——AI 此前自由发挥中文名称，FR-15 落库只认字典编码致建议全量静默丢弃（194 实测 230 草稿零分类），现提示词列启用编码并要求原样输出，promptVersion 升 2026-12-18（3b06718）
- **knowledge**：回流适用性残缺行降级为丢弃并强制人工确认——AI 产物 RANGE 缺起止/EQ 缺值/未知算子此前 400 整批草稿，现与未知维度同口径 fail-closed 丢弃该行（9a7d31f）
- **agent-runner-go**：result 事件全量上送不再 8192 截断——一次性执行结构化产出（知识分析 JSON）超 8KB 被截断致解析失败，协议约定仅 assistant 截断预览（5b97d9e）

## [0.1.0-20261218+2fe88b8] - 2026-12-18

- 提交：2fe88b8
- 关联：CAP-119, CAP-122

### 新增

- **frontend**：CAP-122 知识问答页签——会话列表+Markdown 消息流+引用标签跳知识库、RUNNING 轮询与失败重试、总结草稿抽屉可编辑并回流收集（df9c1a3）
- **knowledge**：CAP-122 知识问答后端——owner 隔离多轮会话、分词多路召回权限化检索注入、RUNNER/MODEL 双路由异步回答、引用落库、总结经收集网关回流（contribute 收口）（912d815）
- **knowledge**：CAP-119 FR-24 分析模板级删除——无已发布版本且未被运行中任务引用时可级联删除全部版本，AI 分析页签模板列表补删除入口（423609f）
- **dist**：build-dist.sh 统一打包 Go runner 六平台发布包进 runner/go/（1dde4f3）

### 修复

- **agent-runner-go**：service-linux.sh 兼容 systemd<230 不支持 ExecStart 冒号前缀（219 拒载单元，实测 224 节点）（27e4f89）

## [0.1.0-20261217+bf87df2] - 2026-12-17

- 提交：bf87df2
- 关联：CAP-119

### 新增

- **knowledge**：CAP-119 M5 FR-22/23 知识条目与分析运行删除回归用例（59a71d1）
- **frontend**：CAP-119 FR-22/23 删除入口——条目/修订删除与分析运行删除按钮及确认弹窗（831b6d9）
- **knowledge**：CAP-119 FR-23 分析运行删除——终态可删、引用阻断、复用来源置空降级（cc35041）
- **knowledge**：CAP-119 FR-22 知识条目删除——草稿/归档修订删除、条目级联删除与状态推导（013e2ad）

### 修复

- **knowledge**：修复模板治理与多资料分析两处既有回归——RUNNER 草稿建链按 FR-17 放开、指纹复用场景换新主资料保证真实执行（e25e9cb）

## [0.1.0-20261217+1310d31] - 2026-12-17

- 提交：1310d31

### 修复

- **knowledge**：修复资料删除 500——deleteMaterial 补 @Transactional 包裹派生删除（2a2eb2d）

## [0.1.0-20261216+fa23082] - 2026-12-16

- 提交：fa23082

### 修复

- **frontend**：错误弹窗堆栈默认自动换行并支持切换横向滚动，meta 行自适应排列（8665c1f）

## [0.1.0-20261216+a7ebfb7] - 2026-12-16

- 提交：a7ebfb7

### 新增

- **frontend**：统一错误弹窗支持最大化、异常堆栈分级展示与快捷复制（a7ebfb7）

### 优化

- **frontend**：提取 copyText 至 shared/utils/clipboard 供错误弹窗等复用（fd9d8a7）

## [0.1.0-20261214+da66ce2] - 2026-12-14

- 提交：da66ce2
- 关联：CAP-120

### 新增

- **knowledge**：条目详情改二级页面对齐资料交互，列表操作列收纳高频动作（da66ce2）

## [0.1.0-20261214+c7159d4] - 2026-12-14

- 提交：c7159d4

### 修复

- **knowledge**：回流兜底丢弃存量未知适用性维度并强制人工确认（c7159d4）

## [0.1.0-20261214+70a1173] - 2026-12-14

- 提交：70a1173

### 修复

- **knowledge**：AI 未知适用性维度丢弃转人工而非回流 400（70a1173）

## [0.1.0-20261214+c0a7e2f] - 2026-12-14

- 提交：c0a7e2f

### 修复

- **knowledge**：归一化 AI 证据非法 locatorType 为 SECTION（c0a7e2f）

## [0.1.0-20261214+6a883a6] - 2026-12-14

- 提交：6a883a6

### 修复

- **session**：one-shot finish 兜底强杀宽限可配，防大提示词回合被 20s 强杀（6a883a6）

## [0.1.0-20261214+932f4ae] - 2026-12-14

- 提交：932f4ae

### 修复

- **knowledge**：归一化 AI 证据 locator 的 ref 标题后缀（932f4ae）

## [0.1.0-20261214+dfdf07b] - 2026-12-14

- 提交：dfdf07b

### 修复

- **knowledge**：修复知识收集并发、权限与同步问题（dfdf07b）

## [0.1.0-20261211+ec39b23] - 2026-12-11

- 提交：ec39b23

### 新增

- **agent**：支持 Go Runner 六平台汇总包上传（507541a）

### 优化

- **knowledge**：资料详情对齐项目概览布局（314ba81）

### 修复

- **knowledge**：覆盖空工具参数分析恢复回归（b6e3ab2）
- **knowledge**：兼容空工具参数的 AI 分析结果（1f477e4）
- **knowledge**：分析结果改为单抽屉页签（304e8a8）
- **runner**：兼容内网 HTTP GitLab 凭据工作区（09cdb42）

## [0.1.0-20261211+6fada70] - 2026-12-11

- 提交：6fada70

### 新增

- **agent**：覆盖 Go Runner 忙碌与强制升级回归（0278a22）
- **frontend**：支持 Go Runner 六槽管理与界面升级（e09f2da）
- **agent**：一键安装切换 Go Runner 与原生服务（9aacf80）
- **agent**：支持 Go Runner 校验换包与失败回滚（4d3baa6）
- **agent**：支持 Go Runner 六平台包托管与升级指令（2a07d6a）

## [0.1.0-20261210+4bbef81] - 2026-12-10

- 提交：4bbef81
- 关联：CAP-73

### 新增

- **e2e**：新增 CAP-73 真实 Spring 与 Go runner 验证链回归（9c0a376）
- **runner**：实现 CAP-73 开发中验证链并推进 Go 协议至 v27（57782f4）
- **attachment**：会话与问答附件自动标记来源（f6f116b）
- **runner**：实现 Go v26 终端工作区——terminal_ws_prepare 物化并持久化绑定、workspace_file_write 受限直写（乐观锁/256KiB/.git 与符号链接拒绝）、绑定工作区终端写档策略与重定向，释放即解绑；待 v22 补齐后随 v27 上报激活（3a72988）
- **runner**：实现 Go v27 隧道人工重建——tunnel_reset 经控制通道触发断开重连，未连接期信号幂等丢弃（b17d5af）
- **runner**：开放 Go v21 出口隧道——execShell 模式上报 v21 自动起隧道，新增 regression.tunnel-egress-relay 隔离回归（SOCKS relay/规则快照/拒连），隔离实例 egress 端口改动态分配（91ea64f）
- **knowledge**：资料列表新增删除入口，确认弹窗对齐项目删除交互（847476f）
- **knowledge**：资料删除接口，级联清理修订/产物/分析任务/授权与孤儿原件（1c64f9f）

### 优化

- **knowledge**：资料详情对齐项目详情样式，分析结果迁入抽屉页签消除双层弹窗（61590ed）

### 修复

- **runner**：修复嵌套 os.Root 相对路径导致的工作目录解析错误（77e43ad）
- **integration**：修复克隆仓 HEAD 游离时提交日志停在旧提交——抓取对齐前校验检出分支（游离/检出他枝跳过 ff-only 直接 checkoutReset 重置），提交日志解析 CLONE 镜像优先 origin/ 远端引用（194 dev-mind 本地 master 落后 546 提交实炸）（3154b30）

## [0.1.0-20261210+64c4ce6] - 2026-12-10

- 提交：64c4ce6

### 优化

- **knowledge**：资料详情改二级页面——分析链/授权拆独立抽屉入操作列、原件下载加确认、标题直达详情（64c4ce6）

## [0.1.0-20261210+8e27be8] - 2026-12-10

- 提交：8e27be8

### 优化

- **knowledge**：资料详情抽屉拆分——授权独立抽屉直达、分析结果改二级抽屉、基本信息折叠（8e27be8）

## [0.1.0-20261210+8d90828] - 2026-12-10

- 提交：8d90828

### 新增

- **knowledge**：资料列表操作列收纳高频动作（原件下载/重试解析/授权直达）（479c965）

### 修复

- **chat**：会话回答正文补 remark-gfm，表格等 GFM 语法正常渲染（4fb7994）

## [0.1.0-20261210+dd62e66] - 2026-12-10

- 提交：dd62e66
- 关联：CAP-120

### 新增

- **knowledge**：CAP-120 FR-05 术语中文化（检索状态去裸枚举）+ 授权空态引导（fff51b2）
- **knowledge**：CAP-120 FR-04 表单分层（提交抽屉高级折叠 + 来源新建三步向导）（eeaea54）
- **knowledge**：CAP-120 FR-03 资料状态流水线引导（f22091e）
- **knowledge**：CAP-120 FR-01/02 页签任务化重排 + 全局收集知识入口（9753550）

## [0.1.0-20261209+3422026] - 2026-12-09

- 提交：3422026
- 关联：CAP-119

### 新增

- **knowledge**：CAP-119 M4 FR-21 组合检索与权限化知识输出（258ffe6）
- **knowledge**：CAP-119 M4 FR-20 对话转草稿（655b9c8）
- **knowledge**：CAP-119 M4 FR-20 目录采集插件（4f6effc）
- **knowledge**：CAP-119 M4 FR-20 链接采集插件（edf60ce）

## [0.1.0-20261209+ea60a04] - 2026-12-09

- 提交：ea60a04
- 关联：CAP-119

### 新增

- **knowledge**：CAP-119 M3 FR-19 批量分析任务与逐项清单（ea60a04）
- **knowledge**：CAP-119 M3 FR-18 输入指纹复用与受影响重算（f44b9ec）
- **knowledge**：CAP-119 M3 FR-17 Agent Runner 后端（ac37e17）
- **knowledge**：CAP-119 M3 FR-16 模板版本治理（22ab181）
- **knowledge**：CAP-119 M2 FR-15 分析成果回流审核（8b0970a）
- **knowledge**：CAP-119 M2 FR-14 内容理解与多资料分析（d6ad795）
- **knowledge**：CAP-119 M2 FR-13 模型直连与结构化结果（e2b568a）
- **knowledge**：CAP-119 M2 FR-12 顺序执行、失败恢复与产物（0f038ca）
- **knowledge**：CAP-119 M2 FR-11 录入选链与任务固化（a139c70）
- **knowledge**：CAP-119 M2 FR-10 分析插件与线性模板发布（ea42bde）
- **knowledge**：CAP-119 M1 来源同步全链路 E2E 用例（ad8befa）

## [0.1.0-20261208+89f5ae0] - 2026-12-08

- 提交：89f5ae0
- 关联：CAP-19, CAP-42

### 新增

- **session**：会话归属回退链加项目级兜底（CAP-42 FR-06）（89f5ae0）
- **integration**：Jira 经办人映射平台用户回填需求负责人（CAP-19 FR-10）（a6ab5e8）

## [0.1.0-20261208+6d8cb53] - 2026-12-08

- 提交：6d8cb53
- 关联：REQ-122, WI-86

### 修复

- **session**：空产出也出占位包，覆盖共享工作树残留 CLAUDE.local.md（09c39b1）

## [0.1.0-20261208+3da896a] - 2026-12-08

- 提交：3da896a
- 关联：CAP-119

### 新增

- **knowledge**：e2e 采集插件补充 SECRET 凭据与 expectToken 断言（3da896a）
- **frontend**：CAP-119 M1 来源实例管理界面（bb8ce99）
- **knowledge**：CAP-119 M1 E2E 专用采集插件（e2e profile）（e2577a6）
- **knowledge**：CAP-119 M1 来源同步运行与游标连续推进（8d40cbf）
- **knowledge**：CAP-119 M1 来源实例管理与凭据加密（5e75799）
- **knowledge**：CAP-119 M1 采集插件 SPI 与插件目录（2395b65）
- **runner**：实现 Go 出口隧道客户端与 runner 集成（213a96f）

## [0.1.0-20261207+dcbfd82] - 2026-12-07

- 提交：dcbfd82
- 关联：CAP-119

### 新增

- **knowledge**：新增 CAP-119 知识收集与分析隔离回归用例（91593af）
- **knowledge**：知识收集前端页面与交互（8c7c29b）
- **knowledge**：登记知识收集菜单与操作权限（07943e4）
- **knowledge**：知识草稿审核发布与结论授权（676401f）
- **knowledge**：统一接收网关与授权读取入口（c4bee90）
- **knowledge**：静态解析与章节定位（f1f9e88）
- **knowledge**：新增知识底座模块与数据模型（121b2a8）
- **attachment**：托管附件域内补偿删除（a98f72b）
- **attachment**：托管附件引用守卫与授权读取（aeb9b72）

### 修复

- **knowledge**：草稿保存补事务并先落库分类删除（5ce5735）

## [0.1.0-20261207+de3b8ea] - 2026-12-07

- 提交：de3b8ea
- 关联：CAP-04, CAP-117

### 新增

- **runner**：实现 Go 出口隧道帧编解码（8199392）
- **runner**：验收 Go v20 会话附件和远端分支清理（dc515ef）
- **runner**：开放 Go v18 节点文件操作（b3f2100）
- **runner**：实现节点文件列表和文本读写（ba8a011）
- **runner**：开放 Go v17 终端补全与取消（b50b208）
- **runner**：开放 Go v16 会话终端（76c6d51）
- **runner**：校验终端命令和工作目录（3110a49）
- **runner**：实现持久终端 shell 执行层（1d32ba6）
- **runner**：接入 Go v15 分类服务进程管理（c776ed7）
- **runner**：实现分类安装包分发与换版（98625ad）
- **runner**：验收 Go v14 决策实验室执行包（da6bdea）
- **runner**：开放 Go v13 工作区实时视图（976831a）
- **runner**：接入 Go v10 固定仓库工作区（3d23de5）
- **runner**：验收会话产物回传与 Go v5 工作日志（4ba9e26）
- **runner**：接入 Go v3 shell 执行与隔离验收（b2e6826）
- **runner**：回收超龄会话工作区并上报协议 v2（957fc81）
- **runner**：重启时对账 Java 和 Go 会话进程（1261c38）
- **runner**：自动回收超龄构建工作区（6e0cb0f）
- **runner**：上报 Go 节点运行身份和工作区用量（ed1c633）
- **runner**：上报 Go 节点工具链并校验执行环境（4d6b8fa）
- **runner**：支持 Go 程序型用例包和产物回传（0ba7e54）
- **runner**：接入 Go 决策实验室执行包（625b558）
- **runner**：接入 Go 基础执行帧与构建工作区（63bd9db）
- **runner**：实现 Go 会话产物回传与工作日志草稿（70c1445）
- **runner**：实现 Go 工作区收口合并和推送（e84eadb）
- **runner**：实现 Go 工作区查询与状态推送（b26f443）
- **runner**：补齐 Go 多仓工作区与释放（97c4f81）
- **runner**：添加 Go 项目路径映射与单仓工作区（db783a2）
- **runner**：拆分 Go 控制通道并补齐问答上下文（e9ce746）
- **runner**：新增跨平台 Go runner 和服务部署（fc26d95）

### 优化

- **knowledge**：删除 devmind-knowledge 模块与 CAP-117/118 档案（de3b8ea）

## [0.1.0-20261204+ab43d64] - 2026-12-04

- 提交：ab43d64
- 关联：CAP-117

### 新增

- **frontend**：CAP-117 知识库三视图页面（文档/实体与版本/关联关系）（1559f35）
- **knowledge**：CAP-117 M1 读路径收口 KnowledgeAccessGateway + 审计钩子预留（72be194）
- **knowledge**：CAP-117 M1 修订适用性与关联关系确认制（5e555d5）
- **knowledge**：CAP-117 M1 文档修订与生命周期状态机 + 审核 + 重解析（0b7138e）
- **knowledge**：CAP-117 M1 文档上传与 Tika 解析管线（完整正文不切分）（d6f0933）
- **knowledge**：CAP-117 M1 领域种子与实体/版本 CRUD + 后台知识库菜单登记（2d26f60）

### 优化

- **frontend**：删除知识库前端（features/knowledge 与相关路由/菜单入口）（7118512）
- **knowledge**：删除 devmind-knowledge 模块与相关装配（准备重做知识库）（eb6b8f9）

### 修复

- **knowledge**：服务类加 Knowledge 前缀消除跨模块 bean 名冲突（DocumentService→devmind-docs、RelationService→devmind-project 同名撞车，E2E 起应用即 ConflictingBeanDefinitionException）（c4cc4d4）
- **doc**：去掉知识库文档（3ccc2b6）

## [0.1.0-20261203+3a6db68] - 2026-12-03

- 提交：3a6db68

### 优化

- **frontend**：knowledge 界面清理失效入口（d54d118）
- **frontend**：scenarios/sessions/projects 摘除知识入口（eaedd94）
- **frontend**：chat/shared 知识 UI 剥离（2fcb458）
- **session**：场景解绑知识库（5247b0a）
- **knowledge**：移除方案沉淀跨模块链路（5e5641c）
- **chat**：剥离知识库绑定/检索注入/引用校验/答案反馈（9888b4a）

## [0.1.0-20261203+1fdcf35] - 2026-12-03

- 提交：1fdcf35
- 关联：CAP-48, CAP-66, CAP-116

### 新增

- **model**：CAP-116 M1 EMBEDDING 端点下线（FR-05）（2d055b9）

### 优化

- **frontend**：CAP-116 M1 前端向量面清除（FR-06）（0bf4ba5）
- **knowledge**：CAP-116 M1 去向量瘦身（FR-01~04、07）（e5ab078）
- **frontend**：情报同步设置从常驻横幅改为按钮 + 弹窗，入口置于「同步 NVD」之前（873bbaf）

## [0.1.0-20261201+d70cd4d] - 2026-12-01

- 提交：d70cd4d
- 关联：CAP-51, CAP-66, CAP-104, CAP-114, CAP-115

### 新增

- **security**：漏洞情报页新增「情报同步设置」，一键停止/开启 EPSS/KEV/NVD 同步；设置落 `vuln_intel_sync_settings` 重启后保持，停止时定时同步、手动同步与按需补拉全部禁用，正在运行的批次按检查点协作式中止（不再拉取外网/写库），缓解同步对服务器资源的占用（CAP-66 FR-10-6）
- **frontend**：漏洞情报页同步状态回显、二次确认开关、同步按钮与 NVD 补拉联动置灰；离线配置硬关（`intel-enabled=false`）时界面禁止开启并给出提示

## [0.1.0-20261130+1399bbe] - 2026-11-30

- 提交：1399bbe
- 关联：CAP-90

### 修复

- **worklog**：周报计划素材周口径修正——「上周计划」取被总结周计划项（与「本周已排计划项」同源，原错取上一周），「下周计划」不再注入下周计划项、改由生成依据本周线索产出（推翻 CAP-90 FR-09，{{nextWeekPlan}} 占位退役渲染空串兼容存量自定义模板）（1399bbe）

## [0.1.0-20261126+0ead965] - 2026-11-26

- 提交：0ead965
- 关联：CAP-116

### 新增

- **agent**：节点运行身份上报与「修改执行用户」引导——runner hello 带 whoami/托管形态/服务名/工作目录（一键脚本注入 DEVMIND_RUNNER_SERVICE_NAME），节点列表+详情页展示身份并按 OS/托管形态给出改执行用户的预填命令（一键修改需节点机管理员权限与凭据，不可代办）（0ead965）
- **agent**：隧道人工重建——tunnel_reset 指令（协议 v27）+ 出口规则页「重建隧道」入口，根治隧道假死后的人工恢复手段（cf7e78e）
- **frontend**：CAP-116 开启/重新规划对话框加需求分析/方案设计开关（默认开）并透传 flow/plan（7202aa6）
- **flow**：CAP-116 规划阶段开关——withAnalysis/withDesign 缺省开，关闭经 taskSpec [plan:skip] 编码收窄当次产出范围（不落需求实体），分流豁免缺失判定（3a5d020）
- **agent-runner**：runner 日志默认带时间戳（609b418）

### 修复

- **agent-runner**：隧道建连后 hello 超时未达主动断开重连（根治隧道假死第三形态）（05cb408）

## [0.1.0-20261123+bf0037c] - 2026-11-23

- 提交：bf0037c
- 关联：CAP-114, CAP-115

### 新增

- **frontend**：终端工作区收口/释放操作界面（CAP-115 M3）（8516b30）
- **session**：终端工作区收口/释放/闲置提醒治理（CAP-115 M3）（4f6cbcd）
- **frontend**：CAP-115 M2 终端工作区页面与终端渲染核抽取（6f13924）
- **session**：CAP-115 M2 文件读取附算内容 sha 供编辑器乐观锁（667912a）
- **session**：CAP-115 M2 终端工作区 bash 通道与文件直写（cac7cb5）
- **agent-runner**：CAP-115 M2 终端写档白名单与硬阻断 + 文件直写帧（ad83a8c）
- **session**：CAP-115 M1 终端工作区登记与占用互斥（6fdb1a6）
- **agent**：CAP-115 M1 终端工作区 terminal_ws_prepare 协议帧（v26）与 runner 幂等物化（51d70b6）
- **frontend**：CAP-114 设置页「工作区清理」tab（策略表单：开关/保留天数/执行时间/清理范围 + 上次执行报告展示 + extra 刷新/保存/立即执行一次，权限门控）（1b2e5ce）
- **session**：CAP-114 会话工作区定时清理后端（单行策略配置 + 小时 tick 调度 + 超龄终态候选筛选 + 复用 releaseWorkspaceInternal 释放链路 + 结果报告/站内通知 + 立即执行端点与权限登记）（3799099）

### 修复

- **common**：终端工作区单库多库布局收口/释放按实物证据识别（a0de934）
- **agent-runner**：terminal_ws_prepare 帧校验接受 req-/sid- 前缀工作区键（dd0471c）

## [0.1.0-20261123+5e057ed] - 2026-11-23

- 提交：5e057ed
- 关联：CAP-113

### 新增

- **frontend**：CAP-113 提交文件变更对比与原文查看抽屉（嵌套 Drawer + Segmented 切换，自解析 unified diff 渲染行号/增删着色，删除文件取父提交原文）（7ffa717）
- **integration**：CAP-113 代码库提交单文件 diff 与原文只读端点（file-diff/file-content，numstat 增删统计+截断+二进制标记）（b90c2dc）

### 修复

- **knowledge**：扩展会话权限白名单支持 python/node/java 等常用命令（2b29f51）

## [0.1.0-20261120+cb5cabe] - 2026-11-20

- 提交：cb5cabe

### 修复

- **frontend**：开场任务气泡渲染创建时附带的附件（12a2644）
- **session**：创建附带附件随 SessionView 回显（4ba87c1）

## [0.1.0-20261120+08a7926] - 2026-11-20

- 提交：08a7926
- 关联：CAP-32, CAP-68

### 新增

- **frontend**：问答/会话草稿框支持 Ctrl+V 粘贴图片（af719a4）
- **chat**：问答首条消息支持携带图片附件（b0dd750）
- **flow**：导入 wi-plan.json 支持对象封装格式（含 workUnits/description/scope/tasks/acceptance）（67543ce）

## [0.1.0-20261119+e79d1d9] - 2026-11-19

- 提交：e79d1d9

### 新增

- **frontend**：工作单元 Tab 增加导入 wi-plan.json 入口（c89e089）
- **flow**：支持导入 wi-plan.json 创建工作单元（a6550fe）

## [0.1.0-20261118+a7a1c96] - 2026-11-18

- 提交：a7a1c96
- 关联：CAP-35, CAP-112, REQ-27

### 新增

- **frontend**：需求详情页「关联 Jira」入口与弹窗（CAP-112 M1 前端）（eb6ee79）
- **integration**：LOCAL 需求手动关联已有 Jira issue（CAP-112 M1 后端）（831474c）

### 修复

- **integration**：Jira 来源需求删除后同步可重新导入（REQ-27）（6bf620e）

## [0.1.0-20261118+b3e64a2] - 2026-11-18

- 提交：b3e64a2
- 关联：CAP-111

### 新增

- **integration**：提交日志查看器（搜索/详情/服务端分页），下线分支切换（CAP-111）（2a42e46）

## [0.1.0-20261118+8000095] - 2026-11-18

- 提交：8000095
- 关联：CAP-109, REQ-23

### 新增

- **frontend**：代码库提交历史抽屉（分支切换/抓取）（CAP-109 FR-06）（72aedfc）
- **integration**：代码库提交历史查看与分支切换端点（CAP-109 FR-04/05）（aa4bdbc）
- **frontend**：新增全局活跃会话页 /active-sessions（跨项目聚合+就地操作），首页会话卡片深链（CAP-109）（5a1cda7）
- **session**：/api/sessions 支持 statuses 多状态过滤，新增顶栏活跃会话菜单与会话操作授权（CAP-109）（c8ffc75）
- **frontend**：项目与代码库列表加关键字搜索框与代码库状态筛选（CAP-109 FR-01/02）（cc285ca）
- **project**：项目与代码库列表支持关键字搜索（CAP-109 FR-01/02）（cbf5c35）
- **chat**：问答列表分页加载（最近 10 条 + 活跃恒在 + 状态/关键词服务端化 + 加载更多）（02c8a95）
- **session**：会话列表分页加载（最近 10 条 + 活跃恒在 + 加载更多）（967d809）

### 修复

- **integration**：提交历史支持未检出的远端分支（回退 origin/<branch>）（ab0a18c）

## [0.1.0-20261117+c0ca731] - 2026-11-17

- 提交：c0ca731

### 修复

- **common**：runner 克隆缓存统一开启 core.longpaths，根治 Windows 超长路径仓库 worktree add 失败（5d6a5a3）

## [0.1.0-20261113+6fb20be] - 2026-11-13

- 提交：6fb20be

### 新增

- **sessions**：会话页默认进入空白新对话草稿，不再自动选中最新会话（6fb20be）

### 修复

- **agent-runner**：launch 两段式受理——ack 即时回、准备异步化，根治 15s 确认超时（3283d40）

## [0.1.0-20261112+00ff9e0] - 2026-11-12

- 提交：00ff9e0
- 关联：CAP-34

### 新增

- **session**：会话页新增「工作区」管理页签（节点工作区 + 远端 feature 分支）（00ff9e0）
- **session**：手动清理节点固定工作区（RELEASED 状态 + 释放端点）（45cd9db）
- **session**：收口留痕——收口合并保存提交清单与变更统计，可事后回看（16abbd8）

## [0.1.0-20261112+6da4f9f] - 2026-11-12

- 提交：6da4f9f

### 修复

- **worklog**：日报页选日后补拉全文，周日条 1000 字预览不再当正文展示/保存（6da4f9f）
- **agent-runner**：WS 建连加全程超时，根治服务端重启后通道挂死永不自愈（5f49423）

## [0.1.0-20261111+853015d] - 2026-11-11

- 提交：853015d
- 关联：CAP-66

### 新增

- **security**：漏洞情报接入 NVD 元数据（描述/发布时间/最后修改/CVSS）（d439a4c）

## [0.1.0-20261111+84c09b9] - 2026-11-11

- 提交：84c09b9
- 关联：CAP-103

### 新增

- **security**：漏洞情报后台页——vuln_intel 全表浏览/手工维护/手动同步 EPSS·KEV（84c09b9）

### 优化

- **app**：全局开启 Hibernate JDBC 批量（batch_size=500 + order_inserts/updates）（8b14fb0）

### 修复

- **security**：EPSS 增量落库——分数变化超阈值才写库，阈值可配置（1e9d8fd）

## [0.1.0-20261111+cb4a7e0] - 2026-11-11

- 提交：cb4a7e0

### 修复

- **session**：事件落库线程被 OOM 打死后自愈重启——194 断供两天事故修复（cb4a7e0）

## [0.1.0-20261110+125be49] - 2026-11-10

- 提交：125be49

### 修复

- **worklog**：日报/周报素材剔除已同步为条目的 git 提交（125be49）

## [0.1.0-20261104+c1f4da7] - 2026-11-04

- 提交：c1f4da7
- 关联：CAP-62, CAP-66

### 新增

- **frontend**：CAP-66 路由与导航注册——/security 入项目上下文路由、子导航前缀与菜单选中态（3735c89）
- **frontend**：CAP-66 安全扫描中心——扫描任务/发现列表/抑制管理/扫描配置四视图，发起扫描弹窗、扫描详情抽屉（WS 实时日志+引擎子状态+报告附件+导出）、发现详情抽屉（引入链/EPSS·KEV/修复建议/历史/AI 复核修复/行内抑制）（916e740）
- **auth**：CAP-66 权限与访问规则——project.security菜单+5操作入目录、写接口权限登记、报告上行permitAll（X-Scan-Token）、工具自检仅ADMIN（d9f2dc0）
- **agent-runner**：CAP-66 扫描工具路径注入——scan.<engine>.path独立解析（未知引擎fail-fast），exec帧带DEVMIND_SCAN_ENGINE时prepend PATH，探测不到即失败引导补配置（987d9fb）
- **security**：CAP-66 M3 AI复核与修复——security-review/fix场景种子、直依赖devmind-session发起会话、session.completed事件异步回写复核结论与修复摘要（1dab81c）
- **security**：CAP-66 M2 误报治理——fingerprint抑制（过期自动复现）+CVE抑制库（平台/项目双轨·整组通配·应用层查重）+内部构件白名单（段边界前缀）+EPSS/KEV定时同步与富化+NVD区间修复指导（不编造版本号）（b5539e7）
- **security**：CAP-66 M1 扫描主链路——统一发现模型/三引擎适配（dependency-check·semgrep·gitleaks）/SARIF与依赖树解析/归一化+基线diff（NEW·EXISTING·FIXED）/扫描编排与一次性令牌报告上行/执行日志WS/节点工具自检（5b5104d）
- **common**：CAP-66 项目可见性 SPI ProjectAccessChecker——CAP-62 落地前的探测点，ObjectProvider 缺省放行、落地自动收紧（426eeef）

## [0.1.0-20261104+2ef98a8] - 2026-11-04

- 提交：2ef98a8
- 关联：CAP-62, CAP-108

### 新增

- **frontend**：CAP-108 M1 AI 扩展按钮按 ACTION 门控——无 project.requirements.action.generate-draft 授权不渲染（后端同 key 强校验）（57b546d）
- **copilot**：CAP-108 M1 AI 来源授权闭环——工具线程建立 ExecutionContext（BOT/COPILOT_WEB+actionId 透传）+ 确认凭据校验器（EXECUTING 在途单防伪造复用）（4842dbf）
- **worklog**：CAP-108 M1 工作日志授权——OWNER_ONLY 资源策略（ADMIN 不扩展）+ worklog.entry.create 写边界接入核心授权（51aa6ff）
- **project**：CAP-108 M1 项目资源策略与 Service 授权边界——CAP-62 可见性/成员落地、project/requirement/work_item/AI 扩展六操作接入核心授权、内部自动建单走 system 上下文（b620e93）
- **auth**：CAP-108 核心授权引擎 M1——统一业务操作目录+判定链+审计落库（0000af1）

## [0.1.0-20261103+b21304a] - 2026-11-03

- 提交：b21304a

### 修复

- **sessions**：会话产出抽屉加宽至 DRAWER_SCREEN（70%）——文件列表+Markdown 预览属大内容阅读场景，1080 基准过窄（b21304a）

## [0.1.0-20261103+f00a64a] - 2026-11-03

- 提交：f00a64a

### 新增

- **worklog**：日报视图默认选中昨天（同周报默认上周），进来先看/补昨天而非今天（f00a64a）

## [0.1.0-20261103+c3e4832] - 2026-11-03

- 提交：c3e4832
- 关联：CAP-106

### 新增

- **frontend**：CAP-106 节点页环境变量卡片（KEY=VALUE 文本域、禁存密钥警示、合并优先级说明）+ 工具链快照时间提示（FR-08 O2：快照时间=最近心跳）（1a8d9e6）
- **runner**：CAP-106 FR-03/05/07——agent.properties 支持 toolchain.<key> 显式路径（未知 key 启动 fail-fast）与 toolchainRefreshMinutes（默认 10，0=关）周期重探测；探测结果有变化才随下一次 heartbeat 携带 toolchain（断线期间丢失由重连 hello 恒带兜底）；程序包解包后跑入口前按合并 env 执行期探测，不满足抛 [toolchain] 前缀错误（入口不执行）（a7fbae2）
- **test**：CAP-106 程序型用例预检 env 联动 + 执行期探测 BLOCKED 映射——env 提前到预检前计算喂 requireProgramCompatible（FR-06）；runner 回报的 [toolchain] 前缀错误映射 blocked/PRECHECK 而非 INFRA（FR-07：入口脚本未执行不算程序错误）（b54b85c）
- **execution**：CAP-106 FR-02/FR-06——AgentNodeStepRunner 下发前合并节点 env 基底（节点 env < 调用方 env，帧内 env 即终态 runner 零改动）；requireProgramCompatible 增 env 联动重载：快照缺 key 时合并 env 含 PATH/JAVA_HOME 覆盖则放行下沉 runner 判定，无覆盖维持 BLOCKED 且文案附探测周期/节点页配 env 指引（三分支单测）（7d05013）
- **agent**：CAP-106 节点级环境变量界面化 + 心跳 toolchain 落库——agent_nodes 增 env_json 列（明文 KV 禁存密钥，key 白名单正则/≤64 条/单值 ≤4KB，空值=删 key，null=不动/{}=清空，AgentNodeEnv 编解码校验）；PUT 端点增 env 字段（记录带兼容构造）+ 视图/审计透出；FR-04 heartbeat 帧 toolchain 非空即覆盖落库（不 bump 协议版本）（3009a05）
- **common**：CAP-106 工具链显式路径/env-overlay 探测 + 节点 env SPI——ToolchainDetector 支持 detect(explicitPaths)/detectOne(key, explicit, envOverlay)（显式路径→PATH 覆盖扫目录→JAVA_HOME→PATH 回落链，不依赖 ProcessBuilder 平台相关查找语义）；AgentNodeConnector 增 nodeEnv 默认方法（FR-01/05/07 底座）（573c683）

## [0.1.0-20261103+09e851a] - 2026-11-03

- 提交：09e851a

### 修复

- **integration**：远端 force push 后抓取永久停在旧代码——非快进时重置对齐 origin（09e851a）

## [0.1.0-20261102+93f3e52] - 2026-11-02

- 提交：93f3e52
- 关联：CAP-52, REQ-16

### 新增

- **flow**：开启 AI 规划支持填入用户补充建议（0c93421）

### 修复

- **test**：用例库可空参数与 concat 拼接参数全量补 cast——excludeId/suiteId/moduleId 等 :x is null 裸判断在 PG prepare 期炸 could not determine data type，keyword/tags 在 concat('%',:x,'%') 内被推断成 bytea 炸 lower(bytea)（2026-11-01 于 194 实炸，打开用例库不传关键字必现）；JpqlNullableParamCastTest 巡检网从仅时间类型升级为全覆盖（所有裸 is null + concat 首参），开发注意事项补第二空洞记录（c5636cf）

## [0.1.0-20261102+1272989] - 2026-11-02

- 提交：1272989
- 关联：CAP-105

### 新增

- **copilot**：submit_plan 执行前概览与终态逐步骤推送增强（FR-37）（4188eaf）
- **session**：SessionJobTerminalProbe 实现终态报告（摘要/token 指标/短会话号，FR-37）（5880097）
- **build**：BuildJobTerminalProbe 实现终态报告（耗时/错误摘要/buildId，FR-37）（0f4c8d3）
- **common**：JobTerminalProbe 增加终态报告扩展（JobReport，FR-37）（5f05180）
- **frontend**：需求抽屉加 AI 扩充入口（要点弹层、覆盖确认、原文可恢复、截断提示，CAP-105）（3269129）
- **project**：需求 AI 扩充同步生成端点（CAP-105，默认 CHAT 端点直连、纯生成不落库、409 配置引导、20000 字截断）（e2179ff）

### 修复

- **worklog**：扫描测试 git helper 剥离宿主 GIT_AUTHOR/COMMITTER env，避免测试提交署名被覆盖致 author 过滤全空（3791940）
- **common**：收口 merge 提交显式传 GIT_AUTHOR/COMMITTER env，防宿主注入身份静默覆盖操作者署名（a29672a）

## [0.1.0-20261102+770fc0a] - 2026-11-02

- 提交：770fc0a
- 关联：CAP-28, CAP-87

### 新增

- **frontend**：更新日志列表行内收敛——变更类型/关联编号单行平铺 +N 点击弹窗看全部，变更摘要复用 CopyableLongText 并收窄列宽（CAP-87）（770fc0a）
- **worklog**：定时日报/Git 导入目标日期按执行时刻判断——早于 12 点生成前一天内容，否则当天（CAP-28 FR-05/09）（fc0c87f）

## [0.1.0-20261102+cdb857a] - 2026-11-02

- 提交：cdb857a
- 关联：CAP-04, CAP-33, CAP-41, CAP-44, CAP-46, CAP-61, CAP-76, CAP-84, CAP-86, CAP-87, CAP-88, CAP-89, CAP-90, CAP-91, CAP-92, CAP-93, CAP-94, CAP-100, CAP-101, CAP-102, CAP-103, CAP-104, CAP-105

### 新增

- CAP-102 角色管理与用户管理双页签：角色改为可管理实体（内置 ADMIN/DEVELOPER/VIEWER 保护，自定义角色可选读写/只读基础权限），用户按角色编码分配、登录后菜单随角色授权；后台「用户管理」合并用户与角色两个页签，角色页签可新建/编辑/删除角色并配置菜单权限。关联：CAP-102
- CAP-61 菜单管理与角色菜单权限：菜单目录由后端统一登记（启动同步新增/下架，不物理删历史授权），后台提供角色×菜单可见性矩阵（ADMIN 恒见全部、锁定不可改；2026-10-30 起并入「用户管理 → 角色」）；顶部导航/项目页签/后台侧边菜单改为按角色下发渲染，直敲无权限菜单地址显示无权限提示页。关联：CAP-61
- CAP-93 工作日志目标页「AI 生成 OKR」：年度/季度卡一键发起，AI 基于上一周期真实素材（OKR 进展、周报摘要、条目类型聚合）生成下一周期 OKR 草稿；草稿抽屉内勾选/编辑（标题、权重、季度 O 挂年度 O）后「采纳」批量建目标，可丢弃重来。关联：CAP-93
- CAP-76 M9 智能体工具覆盖工作日志全域：周计划查询/新增/修改、OKR 目标树查询与目标增改、日报/周报/季度复盘查询、日报/周报手工保存（写操作仍走确认单），飞书机器人可自然语言管理计划、目标与报告。关联：CAP-76
- CAP-87 控制台「更新日志」页面：读取随包分发的本地 `CHANGELOG.md`，按版本倒序展示变更类型、说明与关联编号，支持版本/日期/关键词筛选与 Markdown 详情预览。

### 优化

- CAP-86 v3 知识库信息架构两区化：后台新增独立菜单组「知识库」（知识库 / 知识运营 / 质量报告），质量报告从运营页拆为独立入口（生命周期 / 近重复 / 答案反馈 / 检索评测），自动增强并入知识运营第三页签；新增跨库待办队列（待复核、增强失败、负面反馈），库详情为文档/手动上传/飞书同步三页签，库设置改为列表操作列「设置」抽屉（含删除库），旧链接全量兼容。

### 破坏性变更

- CAP-102 用户管理合并角色管理：原「系统 → 菜单权限」独立页面下线（`/admin/menus` 重定向到用户管理 → 角色），菜单目录不再包含 `admin.menus`；自定义角色仅支持读写/只读基础权限，不提供管理员档。
- CAP-92 知识注入收敛为检索：下线知识库 FULL 全量注入、`/knowledge/preview`、注入方式字段与注入预览抽屉；场景资产由知识标签改为绑定知识库，装配时以渲染后的任务说明检索并只注入命中片段（dryRun 预览同样检索但不计命中）；存量 FULL 库启动时归一为 RAG，旧场景知识标签需重新绑定知识库。关联：CAP-92, CAP-04, CAP-33, CAP-44, CAP-46, CAP-84, CAP-86

## [0.1.0] - 2026-10-25

- 提交：f1852db
- 关联：CAP-86, CAP-85, CAP-84, CAP-74, CAP-11

### 新增

- 知识库管理台菜单组化：后台「知识库」拆分为库总览、文档导入、召回验证、治理报告四个子菜单，库详情恢复独立路由与文档/摄入/同步/设置四页签。
- 知识治理与增量同步：Git 本地副本与飞书空间目录支持水位增量同步与删除标记，新增复核/到期提醒、近重复报告与固定评测集指标。
- 知识管理 v2：万级文档本地摄入（文件/文件夹/ZIP）、BM25 + 向量混合检索、文档级聚合高亮与结构化方案输出。
- 发版执行器支持 tag 区间需求归集：从提交信息识别 WI/REQ 引用，发版成功后自动推进验收中需求。

### 优化

- 工作日志周报总结呼应上周计划：生成时注入上周「下周计划」并要求逐条跟进，减少流水账式罗列。
- 知识库问答扩展多库检索与多轮改写，引用快照随会话保存，回答可追溯。

### 修复

- 应用重启时的工单迁移只补缺不覆盖：避免旧库镜像回滚较新的 AI 周报或人工修改内容后再次推送远端。
- 会话产出的二进制文件回传按内容判定编码，避免表格等文件被 UTF-8 解码失败后静默丢弃。
