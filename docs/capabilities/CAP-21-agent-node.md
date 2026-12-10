# CAP-21 远程 Agent 节点管理（Remote Agent Runner）

> 能力 ID：CAP-21 ｜ 分类：底座 ｜ 状态：草案 ｜ 日期：2026-09-02

## 1. 目的

平台部署在 Linux 服务器后，仍能调度 **Windows 开发机上的 Claude Code 等 agent** 开启会话。
Windows 办公机普遍在 NAT/防火墙后、入站不可达，因此采用**反向连接**模式：
节点侧跑一个轻量 **agent runner**（Java 瘦 jar），主动以 WebSocket 长连接注册到服务端，
服务端经此连接下发会话指令，runner 在本地拉起 agent 子进程并把**解析好的事件流**回传。

```
浏览器 ⇄WS⇄ Linux devmind-app ⇄WS 长连接（runner 发起）⇄ Windows agent-runner ⇄spawn⇄ claude 子进程
```

**事件解析下沉 runner**（已定）：runner 复用 `devmind-session` 的 `CliProcessLauncher` +
`CliEventParser`，claude stream-json 的 schema 接触点只在 runner 一侧，CLI 版本升级
不需要动服务端；服务端只面对稳定的内部 `SessionEvent` 协议，对 CLI 细节无感。

**runner = Java 瘦 jar**（已定）：不换语言——事件解析在 runner 意味着解析器是 runner 的
核心资产，直接复用 Java 实现避免双端各维护一份。节点机装 JRE 21 即可（jlink 免安装包属后续）。

## 2. 功能需求

- **FR-01 节点注册与认证**：服务端「节点管理」生成注册 token（只显一次，库存哈希）；
  runner 配置 `serverUrl + token`，启动时连 `WS /ws/agent` 注册：
  上报 name / os / labels / capabilities（可用 agent 种类，如 claude）/ runner 版本。
  非法 token 拒绝接入并落审计。
  （连接流水已并入 [CAP-71](CAP-71-agent-audit-log.md) 节点审计日志：升级为全量交互
  分类留痕 + 分页检索 + 可配保留期。）
- **FR-02 心跳与在线状态**：runner 周期心跳（默认 15s）；超时未心跳标记 OFFLINE，
  该节点上的 RUNNING 会话标记失联（不直接判 FAILED，等节点重连上报真实结局）；
  断线自动重连（指数退避），重连后服务端按会话清单对账。
- **FR-03 远程会话调度**：`sessions` 加 `agent_node_id`（NULL = 本地，现状兼容）；
  创建会话指定目标节点 → 服务端经节点连接下发 `launch` 指令
  （sessionId / workdir / taskSpec / model / permissionMode）。
  节点离线时创建请求直接失败（409 + 明确提示），不产生挂死会话。
  **项目可配默认执行节点**（`projects.agent_node_id`，空 = 继承平台默认）；
  **平台可配全局默认执行节点**（`agent_nodes.is_default`，全平台至多一个，2026-09-03 补）。
  有效节点优先级：会话显式指定 > 项目默认 > 平台默认 > 本机——适配「服务端部署在无 AI
  能力的 Linux 机器」场景：部署后注册一个 runner 节点并设为平台默认，所有会话即自动调度
  到该节点，本机无 claude 也完全可用。平台默认节点离线时创建失败（409 明确提示），不静默
  回落本机；禁用/删除默认节点自动清除标记。
- **FR-04 事件回传与中继**：runner 本地完成 stream-json 解析，把 `SessionEvent`
  （含 state 翻转）流式回传；服务端中继三处：落库（`session_events`）、
  WS 广播给前端订阅者、驱动服务端会话状态机。前端对本地/远程会话**无感知**，
  同一套看板与终端视图。
- **FR-05 远程交互**：`input` / `authorize` / `kill` / `suspend` 指令随节点连接下发，
  runner 映射为本地子进程操作（写 stdin / permission_result / 杀进程树）。
  指令必须带 sessionId 且校验该会话归属此节点。
- **FR-06 远程工作目录**：workdir 语义 = **节点本地路径**。CAP-25 起由 runner 托管
  （launch 帧携带 repo 块：clone/fetch/会话 worktree/结束 push 全自动）；无 repo 块时
  回退节点侧「项目 → 本地路径」映射（runner 配置文件），代码节点自理。
- **FR-07 节点管理 UI**：`features/agent` 自包含目录——节点列表（在线状态/os/版本/
  最近心跳/运行中会话数）、生成注册 token、禁用/删除节点；创建会话表单加「执行节点」
  下拉（默认本地）。**一键安装脚本**（2026-09-03 补做，2026-10-10 改服务端下发）：创建节点弹窗
  给出「下载即装」一条命令（`curl | sudo bash` / `irm | ps1`），脚本由
  `GET /api/agent-nodes/{id}/install-script?os=windows|linux&token=` 服务端生成
  （`AgentInstallScripts` 单一来源；`?token=` 节点 token 自证且归属校验，登录态无 token 给参数化版；
  serverUrl/downloadUrl 随请求入口推导，优先 X-Forwarded-Proto/Host 兼容反代），也可直接下载脚本文件。
  脚本流程 = 解析 java(21+) → 下载 runner 包 → 写 agent.properties → **默认注册系统服务**
  （2026-10-10 起：Windows 经 WinSW 注册服务（自动下载，`-WinSwUrl`/`WINSW_URL` 可离线覆盖）、
  Linux 写 systemd unit `devmind-agent.service` 并 `enable --now`，均注入
  `DEVMIND_RUNNER_SERVICE=1` 承接自升级退出码 42）；无管理员/root 权限自动降级后台常驻
  （Windows `Start-Process -WindowStyle Hidden`，Linux `nohup`，日志落 runner.log），
  `--no-service` / `-NoService` 可强制后台模式。**https 自签证书部署**（2026-10-10 起）：
  页面为 https 时一条命令自动带降级兜底（`curl` 失败重试 `-k`、ps1 try/catch 后置
  `ServerCertificateValidationCallback`）；脚本内下载 runner 包同样校验失败自动降级并提示，
  随后自动给 agent.properties 写入 `insecure=true` 承接 runner 运行期 wss/https 全链路
  （`--insecure` / `-Insecure` 可显式强制）。CA 签名站点不受影响。
- **FR-08 runner 瘦包**：独立可执行 jar（只含 session runtime 依赖子集 + WS 客户端），
  `java -jar devmind-agent-runner.jar [agent.properties]` 启动（args[0] 为配置文件路径，
  缺省 `./agent.properties`，properties 格式）；配置项 = serverUrl(必填) / token(必填) /
  workDir / permissionMode / executor / 项目路径映射(project.<id>) / claude 路径(claudePath) /
  并发上限(maxConcurrent) / insecure（2026-10-10 起，默认 false；=true 时对服务端的
  wss/https 全链路信任一切证书并关闭主机名校验，仅供自签 https 内网部署；JDK HttpClient
  关主机名校验只能靠内部系统属性 `jdk.internal.httpclient.disableHostnameVerification`，
  由 AgentRunnerMain 加载配置后第一时间置位，统一走 `RunnerHttp.newClient(config)`）。
- **FR-09 runner 版本维护与手动升级**（2026-09-03 补做）：节点页「Runner 包」页签上传
  `devmind-agent-runner.jar` 由服务端托管（**全局单份，上传即替换**；版本从包内
  `runner-version.txt` 提取、sha256 入库；强校验含 `SelfUpdater.class`，无自升级能力的
  旧包拒收；**按版本串尾部构建时间戳 `-byyyyMMdd.HHmm` 防倒退**——旧构建覆盖新构建 409
  拒收，前端弹确认框后带 `?force=true` 降级重传，无时间戳的历史 dev 构建不比对直接放行）。节点列表行内「升级」按钮（仅 ONLINE）→ 服务端 WS 下发 upgrade 指令 →
  runner 校验后由 **SelfUpdater 独立进程**完成换包重启（Windows 运行中 jar 不可覆盖）。
  **有活跃会话时 runner 回 busy 推迟，不杀会话**。在线老版本 runner 不认识 upgrade 帧，
  需先手工部署到含升级能力的基线版本；升级后日志落 jar 旁 `runner.log`（首次手工启动
  仍是控制台）。hello 版本自动比对升级仍不做。
  **版本串口径（2026-09-04）**：`runner-version.txt` = `@runner.version@`（pom 属性
  `${project.version}-b${maven.build.timestamp}`，如 `0.1.0-SNAPSHOT-b20260904.1019`）——
  每次构建唯一，节点 hello 上报后与托管包版本字符串比对出「可升级」（恒等于
  project.version 的旧口径比对永远不触发）。节点列表版本列对不一致行标「可升级 → 目标
  版本」橙色 Tag（离线节点 tooltip 注明上线后再升），表头汇总「N 个节点可升级」并提供
  「全部升级」（批量下发现有单节点升级接口，仅 ONLINE 且版本不一致者；忙节点推迟）。
  **强制升级与活跃会话可见（2026-09-09 补做）**：升级回 BUSY 时前端弹窗列出该节点
  活跃会话（`GET /api/agent-nodes/{id}/active-sessions`，session/chat 两模块经 common 的
  `AgentNodeSessionsProvider` SPI 供数，活动三态 RUNNING/WAITING_INPUT/WAITING_AUTH），
  可「终止并升级」→ `POST /{id}/upgrade?force=true` → upgrade 帧带 `force` 字段 →
  runner 先 killAll 并等会话排空（exit 帧 + 托管工作区 push/清理上行，上限 30s 超时照走，
  残留由 hello 对账兜底）再下载换包。旧 runner 忽略 force 字段仍回 busy，前端提示先手工
  部署基线。批量升级确认弹窗提供「强制升级」勾选。

## 3. 插件化接口

- 服务端 `SessionExecutor` SPI 新增远程实现（CAP-05 预留的扩展点）：
  `launch()` 不再返回本机 `Process`，而是经节点连接发指令、以事件流构造
  逻辑会话句柄（写 stdin = 发 input 指令，读 stdout = 收 event 帧，destroy = 发 kill）。
  现有 `CliProcessLauncher` / `FakeProcessLauncher` 零改动。
- runner 侧复用同一 SPI：`CliProcessLauncher` + `CliEventParser` 原样打进瘦 jar。

## 4. 依赖关系

- 依赖：CAP-01（节点管理 UI 鉴权；runner 接入用独立 token，不走用户 JWT）、
  CAP-05（会话模型/状态机/事件流，远程会话复用同一套）。
- 被依赖：CAP-15/17 编排层（调度时可选目标节点）。

## 5. 数据模型

```
agent_nodes(id, name, token_hash, os, labels, capabilities, runner_version,
            status[ONLINE|OFFLINE|DISABLED], last_heartbeat_at, created_at,
            is_default)                            # 平台默认执行节点，全平台至多一个
runner_packages(id=1 单行, version, sha256, size_bytes, original_filename,
                uploaded_at, uploaded_by)        # FR-09：全局单份托管包，jar 本体在 data/agent-runner/runner.jar
sessions  ── + agent_node_id (NULL=本地)
projects  ── + agent_node_id (NULL=本机；项目默认执行节点，会话创建未指定时继承)
```

WS 协议（JSON 帧， runner ⇄ 服务端双向）：

```
↑ register{name,os,labels,capabilities,version} / heartbeat / event{sessionId,seq,...} / state{sessionId,state,reason} / exit{sessionId,code,ok,summary}
  upgrade_ack{ok, reason?, activeSessions?}    # FR-09：busy=有活跃会话推迟；ok=true 后 runner 即退出换包
↓ launch{sessionId,workdir,taskSpec,model,permissionMode} / input{sessionId,text} / authorize{sessionId,requestId,accepted,scope} / kill{sessionId} / suspend{sessionId}
  upgrade{version, sha256, sizeBytes, force?}   # FR-09：手动触发；runner 下载校验后才回 ack；force=true 先终止活跃会话
```

## 6. API 概要

```
POST   /api/agent-nodes                 创建节点 + 生成注册 token（只显一次）
GET    /api/agent-nodes                 节点列表（含在线状态/最近心跳/会话数）
POST   /api/agent-nodes/{id}/disable | /enable | DELETE
POST   /api/agent-nodes/{id}/default | /unset-default   设为/取消平台默认执行节点（设定时清除其他节点标记）
WS     /ws/agent                        runner 接入端点（token 认证）
POST   /api/sessions                    现有端点 + agentNodeId?（缺省=本地）
# FR-09 runner 包（上传/升级仅 ADMIN；下载 permitAll + 控制器内「节点token 或 登录态」双认证）
POST   /api/agent-nodes/runner-package           multipart 上传替换（提取版本+sha256，强校验 SelfUpdater；旧构建覆盖新构建 409，?force=true 强制降级）
GET    /api/agent-nodes/runner-package           当前包元数据（无包 404）
GET    /api/agent-nodes/runner-package/download  jar 流（runner 升级用 ?token=；管理页用 JWT）
POST   /api/agent-nodes/{id}/upgrade             手动升级，恒 200：status=ACCEPTED/BUSY/ALREADY_LATEST/REJECTED；?force=true 强制（先终止活跃会话）
GET    /api/agent-nodes/{id}/active-sessions     节点活跃会话清单（SESSION/CHAT，强制升级前展示）
```

## 7. 验收标准

- Linux 服务端 + Windows runner：注册上线 → 看板可见节点 ONLINE；
- 指定该节点创建会话，浏览器实时看到 claude 输出流，与本地会话体验一致；
- 等待输入/授权状态正确翻转，可远程注入输入与授权；
- 杀掉 runner 进程 → 节点 OFFLINE、会话标记失联；重启重连后对账恢复；
- 本地会话（agent_node_id 为空）行为零回归。

## 8. MVP 范围（暂不做）

标签调度/负载均衡（创建会话手工选节点）、hello 版本自动比对升级（FR-09 已做手动升级）、
jlink 免安装包、~~代码同步（worktree 由节点机自理）~~ **已由 CAP-25 接管**（runner 托管
工作区全自动）、多 agent 种类的能力协商 UI、节点间会话迁移。

## 9. 变更记录

- **CAP-30/31（2026-09）launch 帧扩展**：新增 `kind`（"session" 默认 / "chat" 问答沙箱 `_chat/<sid>`）与 `repos` 数组（>1 = 多库聚合目录模式，元素含 name/remoteUrl/baseBranch/branch/token）；`repo` 单字段恒发主库保持旧 runner 降级。会话节点路由加入平台默认节点档（agent_nodes.is_default），节点离线 launch 抛 409 不静默回落本机。
- **CAP-121（2026-12-10）Go 执行体升级**：后续执行体统一为 Go，FR-09 的单份 Java 包仅保留历史回滚；Go 包按 OS/架构分槽，hello 增 runnerKind/runnerArch，界面升级与自升级见 [CAP-121](CAP-121-go-runner-package-upgrade.md)。
