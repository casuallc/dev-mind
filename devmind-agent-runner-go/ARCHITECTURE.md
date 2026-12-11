# Go runner 架构与开发约束

Go runner 是 DevMind 现役节点执行体，承接并延续 Java runner 的节点职责，保持协议、任务状态和持久工作区兼容。Java runner 自 2026-12-11 起停止维护，仅供历史回滚与兼容参考。本文件定义目标结构和开发约束。当前实现与运行方式见 [README](README.md)。

## 目标包结构

下表中的包随对应功能落地。迁移已有代码时沿用可复用的实现，保持现有启动命令和服务脚本入口。

| 包或目录 | 职责 | 演进方式 |
| --- | --- | --- |
| `cmd/devmind-agent-runner-go` | 读取配置、构造依赖、接入服务管理器、转发关闭信号 | 保留现有入口与配置格式 |
| `internal/protocol` | 定义帧信封、按命令区分的请求和应答、JSON 字段及版本常量 | 从 `runner` 提取线协议类型 |
| `internal/control` | 管理控制 WebSocket、认证、心跳、退避、单写队列和断线通知 | 从 `runner` 提取连接循环 |
| `internal/runner` | 分发命令、协调会话与任务生命周期、维护活动任务和连接对账 | 保留编排，按职责迁出 I/O 实现 |
| `internal/claude` | 生成 CLI 参数，编解码 stream-json，转换会话事件 | 保留已有适配，进程控制迁入 `process` |
| `internal/process` | 进程启动、超时、进程树终止、输出收尾，封装 Windows 与 Unix 差异 | 从现有 Claude 进程管理提取，供多个执行入口复用 |
| `internal/workspace` | 工作目录解析、作用域校验、Git worktree、收口、释放和重启对账 | 先统一问答沙箱，再接项目映射及托管工作区 |
| `internal/transfer`、`internal/sessionio` | `transfer` 负责 DevMind HTTP 传输、认证和校验。`sessionio` 负责上下文、文件附件和会话产物的目录布局 | 随上下文和产物链路迁出 `runner` 中的实现 |
| `internal/execjob`、`internal/terminal` | 执行任务、构建和测试包流程，以及终端会话和命令生命周期 | 共用工作区和进程管理，按协议分别收尾 |
| `internal/verify` | CAP-73 产物 manifest、ZIP 校验和增量补丁算法 | 不依赖控制通道或 Git，由 `runner` 编排、 `workspace` 提供受限目录 |
| `internal/toolchain` | 节点工具链探测、版本解析和执行期运行时选择 | 共用进程树控制，探测只使用节点授权的路径 |
| `internal/nodeops`、`internal/tunnel`、`internal/update` | 节点文件和受管服务操作、出口数据通道、发布包安装与回滚 | 各自实现相应控制帧及本地边界 |
| `cmd/package-runner`、`deploy` | 跨平台构建、发布归档、校验清单和服务安装 | 保留发布与部署入口 |

### 依赖方向

- 入口构造 `runner` 及其依赖。`runner` 调用控制通道和业务包，把类型化的线协议转换成各业务包的参数。
- `control` 依赖 `protocol`，通过回调交付下行帧及连接状态。业务包通过返回值或事件回调报告工作结果，上行统一由编排层提交给 `control`。
- `claude`、`execjob`、`terminal` 和 `nodeops` 复用 `process`。`sessionio` 使用明确的工作区句柄和 `transfer`，由 `workspace` 决定目录归属。底层包禁止反向依赖 `runner`。
- 接口由使用方在需要替换实现的边界定义，例如任务执行器或协议测试使用的传输替身。包内调用优先使用具体类型。新增业务帧先确定包归属，再接入分发。

## 会话与任务生命周期

| 阶段 | 约束 |
| --- | --- |
| 受理 | 校验标识、任务类型、容量及所需参数，原子地登记任务。有效 `launch` 先发 `launched{ok:true}` 表示已受理。远程 I/O、Git 和子进程启动走后台。 |
| 准备和运行 | 任务持有自己的取消上下文。准备阶段和执行阶段共用输入顺序，按任务和进程范围限制缓存。缓存耗尽或准备失败时按帧契约反馈并收尾。 |
| 退出 | `finish` 按会话契约关闭输入，`kill` 和 `suspend` 触发取消。依次排空输出、完成适用的产物和工作区收尾、发送 `exit`。对可能重入的取消和清理保持幂等。 |
| 断线和重启 | 按现有协议保留仍在运行的会话，重连用 `hello.activeSessions` 对账。断线期间产生的事件按现有协议处置。重启后从已验证的持久记录恢复需要继续管理的资源，校验进程和工作区归属后再操作。 |

请求与应答使用原始关联 ID。`collect_output`、`workspace_finalize` 等代表副作用完成的应答，应等上传或推送结束后发送。活动任务表的锁只保护状态更新，文件、网络和子进程操作在锁外执行。

## 协议兼容

修改前交叉核对 [AgentProtocol](../devmind-common/src/main/java/com/devmind/common/agent/AgentProtocol.java)、[服务端组帧和门控](../devmind-agent/src/main/java/com/devmind/agent/registry/AgentConnectionRegistry.java)、Go 的 `internal/protocol` 与 `internal/runner`，并先更新[协议说明](../docs/design/agent-runner-protocol.md)。版本与门控以现行服务端代码为准；[Java 分发](../devmind-agent-runner/src/main/java/com/devmind/agent/runner/AgentRunnerMain.java)仅作历史兼容对照。

- 保持消息类型、字段名、缺省值和错误语义。新增或迁移一类帧时，记录下行字段、上行事件、应答时机、失败/取消、最低协议版本和对应测试。为旧服务端可能省略的字段验证兼容路径。
- 当前 Go 默认上报 v2，管理员配置兼容执行解释器 `execShell` 后上报 v27，Java 常量为 v27。版本门控按累计版本比较。提升上报版本前，逐项验证该版本及此前版本的有效门控契约。独立能力确需提前开放时，先设计并验证服务端能力门控与旧节点兼容行为。
- 保留控制连接关闭码语义。1008 走认证失败退避，4000 走重复实例退避。应用心跳、控制帧和任务输出由单写路径有序发送。
- 无法处理的请求按已知契约返回明确失败。对涉及仓库、代理、权限或强制产物的字段，完整执行对应特性或显式失败。
- v3 的 `exec` 使用 `execId` 关联 `exec_log`、`exec_exit`。工作区准备、脚本运行和输出排空在后台执行，脚本保存于执行临时目录。执行并发按节点配置限制，等待队列最多容纳 64 个任务。回传在写队列满时等待，保持日志在退出帧之前。Java 脚本兼容模式通过节点配置授权，沿用 Java 对行首项的匹配语义，默认模式保留逐条字面参数校验。
- 服务端在 v4 后开放 `collect_output`，同一会话进行中的请求共用一个采集结果，只接受目标节点的应答。Runner 在文本与附件上传完成后回 `output_collected`。会话退出时会等在途采集收尾，再回传最终快照。`launch.kind=worklog` 由 v5 开放，草稿目录按所有者独占，旧文件通过会话时间窗口过滤。
- v7 开放固定工作区收口，v9 开放释放，v10 开放带 `workspaceKey` 的布局。结束会话保留工作树。收口拒绝活动工作区和未确认丢弃的脏工作区，成功后保留带键工作树。释放按同一工作区键校验占用和归属。
- v8 的节点代理按 `git`、`claude`、`exec` 生效。帧省略代理字段时沿用上次配置，显式空 URL 清空配置。任务受理时取得快照。Git 代理仅用于连接 Git 远端的命令。子进程的显式代理环境变量覆盖节点配置，控制连接和平台资产传输各自管理连接。
- v11 的 `workspace_status` 发送 Git 状态变化，`workspace_query` 读取已登记工作区的状态、目录、文本或相对 HEAD 的差异。终态查询依赖当前进程保留的目录身份，释放后原会话的查询失效。v12 的收口操作者署名和 v13 的释放时删除远端分支是可选字段，按相同工作区归属和分支校验处理。
- v14 的决策实验室执行包使用 `exec.bundle.kind=evaluation|finetune` 和任务 ID。Runner 凭节点令牌下载，校验 ZIP 后在临时执行目录提供 `DEVMIND_LAB_SCRIPT` 与 `DEVMIND_LAB_PAYLOAD`。报告和产物指纹沿 `exec_log` 回传，执行目录在 `exec_exit` 之前清理。隔离回归覆盖微调、产物登记和自动回评。
- v15 的 `pkg` 由 `nodeops` 流式接收，帧中的大小和 SHA-256 校验通过后才解包。分类安装目录使用 `classify/packages/pkg-<id>`，同一包的写入互斥。切换目录与发布校验标记后回 `pkg_ack`。安装中断后，同一包的后续请求先按暂存目录和备份恢复一致状态。
- v15 的 `proc` 按实例串行处理 `start`、`stop`、`restart` 和 `status`。直接执行 argv，将输出追加到节点日志。通过 `proc.json` 的 PID 和创建时间核对进程身份，兼容可验证的 Java 记录。独立进程由节点进程操作管理，控制连接断开或 runner 自行退出时继续运行。释放进程树和清理记录后回 `proc_ack`。
- v16 的 `terminal_exec` 通过会话视图定位工作区。终端入口先校验整条命令，再用字面参数和已识别的连接符构造 Bash 输入。`cd` 单独执行并校验目标，返回的目录通过工作区句柄重新核对。每条命令分别对 stdout 和 stderr 定界并限制缓冲，超时或取消关闭整个 shell。同一会话同时执行一条命令，工作区删除或收口前先关闭关联终端，空闲 shell 在 30 分钟后回收。
- v17 的 `terminal_complete` 从最后确认的工作目录独立读取补全候选，按白名单补全命令，目录候选以 `/` 结尾，最多回传 100 条。`terminal_cancel` 取消当前执行，执行回包携带 `cancelled=true` 和退出码 130。后续命令从最后确认的目录启动新 shell，空闲回收同样保留该目录。
- v18 的节点文件操作使用服务端随 `file` 帧下发的根目录白名单。节点重新精确匹配根目录，使用受限目录句柄解析相对路径，拒绝通过符号链接访问文件或目录。列表最多返回 1000 项，文本操作上限为 512 KiB，回包还受服务端 WebSocket 帧大小限制。同目录改名使用系统的禁止覆盖操作。删除非空目录须显式确认递归。HTTP 上传和下载均限制在 100 MiB 并校验 SHA-256，上传校验通过后以同目录改名发布。
- v19 的 `workspace_finalize.deleteRemoteBranch` 和 v20 的 `input.files` 是可选字段。收口先推基线，并在确认远端会话提交已并入基线后删除指定分支。文件附件按输入顺序落盘到会话工作区的 `.devmind/incoming/`，随后向 CLI 发送相对路径。两个字段都通过固定工作区隔离回归验收。
- v21 的反向出口隧道使用独立的 `/ws/agent-tunnel` 连接。`protocol` 中的二进制帧编解码与 Java 共用帧格式，已用 Java 生成的字节样例做双向验证。`tunnel` 负责建连、白名单校验、TCP 转发、流控和断线收尾。整个数据通道已通过 `regression.tunnel-egress-relay` 隔离回归（SOCKS → 隧道 → echo 双向 relay、规则增删快照、未命中拒连），execShell 模式随 runner 启动。
- v22 的开发中验证链接入 `verify_push`、`verify_pack` 和 `verify_patch`，统一回传 `verify_log` 与 `verify_ack`。push 只推送显式需求分支，不创建或重置会话工作树；pack 在 `<project>/verify/<key>` 的独立持久 clone 中 reset 到指定提交、执行构建步骤、生成 manifest 和 ZIP 并经节点 HTTP 上传；patch 下载校验后在独立 staging 解包，仅按本需求 manifest 增改删，保留 manifest 外文件并原子发布节点状态。pre hook 失败不动现场，pre 成功后的失败尽力执行 post hook；覆盖开始后失败明确报告现场可能为混合版本。真实 Spring + Go runner 隔离回归 `regression.verify-in-dev-runner` 覆盖首次全量补丁和同 commit 幂等重验。
- v23 的 `worklog_push` 可选署名字段随 CAP-74 推送链下线不再使用；Go 保留兼容 ack。v24 程序型用例包由 `exec.bundle.kind=test-program` 和资产 ID 标识，服务端门控为 v24。程序执行前校验下载哈希、清单、目标平台和运行时。程序执行后通过 `exec_log` 上报带哈希的结果和附件分片，再发送 `exec_exit`。执行异常和超时沿用 exec 终态，解包工作区在终态上报前清理。回传批次在执行 goroutine 上等待控制通道队列，控制读循环继续处理入站消息。Go 的 WebSocket 集成测试覆盖失败终态和超过队列长度的附件批次。
- v25 将 launch 改为两段式受理：同步段完成纯帧校验、容量检查和登记后立即回 `launched{ok:true}`，工作区准备、上下文拉取及进程启动在后台执行；准备失败通过 system 事件和 exit 帧收尾，准备期间的输入按序缓冲。线格式不变。
- v26 的 `terminal_ws_prepare` 按 term-/req-/sid- 键物化工作区（复用 `OpenRepositories`），成功后将「键 → 聚合根目录」持久化到 `terminal-bindings.json`（JSON 对象、临时文件改名发布，与 Java 格式互通），并钉住目录身份的视图；重启时恢复存活绑定、丢弃失效目录。`workspace_file_write` 以视图受限直写：拒 `.git` 分量与符号链接、父目录自动创建、上限 256 KiB，`expectedSha` 乐观锁冲突时回当前 SHA。绑定工作区的终端切换到写档策略（`git:*` + 构建工具 + 单目标 `>`/`>>` 重定向，重定向父目录须已存在且无符号链接），递归删除根/HOME 与 `info/exclude` 写入为全档位硬块；工作区释放成功即解绑。
- v27 的 `tunnel_reset` 经控制通道下发，`tunnel` 的 Reset 信号槽（容量 1、非阻塞投递）在连接期消费并断开重连；未连接期积存信号拨号前丢弃，对齐 Java `forceReconnect` 的幂等空转。execShell 模式当前上报 v27，该帧已接入实际分发。
- 节点标签随 hello 上报。工具链在后台启动探测并按配置周期刷新，hello 带最新非空快照，heartbeat 只带发生变化的非空快照，遵循服务端现有的可选字段语义。协议集成测试覆盖首次上报、刷新和重连。
- `hello` 上报 `runUser`、`serviceMode`、`serviceName` 和 `workDir`，无法获得的可选值省略。`workspaceBytes` 在首次成功测量后随 `hello` 和 `heartbeat` 上报，空根目录上报 0。后台测量只访问托管根目录，统计失败时沿用最近成功值。
- 建立控制连接前，在托管根目录内按工作区布局读取 `.runner-pid`，校验进程启动时间与节点配置的可执行文件。Linux 同时校验工作目录。进程回收后保留工作区供后续超龄巡检。Go 追加 `go` 标记使用毫秒级精确匹配，旧 Java 记录保留原有的 5 秒容差。无法验证的记录保持原样。
- 构建回收与构建执行共用工作区占用锁，并按项目缓存串行处理 Git 元数据。回收前校验目录路径、detached 状态和 Git 登记归属。删除前在 Git 工作树登记中持久化回收状态。先在受限根目录中清理构建内容，再移除 Git 登记和工作树目录。中断后的工作树拒绝重新执行，可在后续巡检重试移除。每个运行中的 runner 需要独占其托管根目录。
- 会话回收与启动和手动工作区操作共用占用锁。沙箱需超龄且无未解决的进程记录。旧会话和需求工作树的所有仓库均通过归属、工作树状态和当前远端提交校验后，才可开始清理。仓库工作树沿用 Git 登记中的持久回收状态。远端分支及固定用户工作区保留。

## 资源与权限边界

| 资源 | 实现约束 |
| --- | --- |
| 工作区 | 所有外来路径按所属工作区或授权根目录解析。读写、删除和解包覆盖绝对路径、上级目录、符号链接及 Windows 路径测试。持久目录的布局变化要覆盖旧数据读取、并发和释放。 |
| 执行 | 命令、参数、环境变量和工作目录遵循各任务的授权契约。执行及终端的本地白名单由负责包校验。取消、超时和服务关闭要处理该任务的进程树。 |
| 网络与凭据 | 认证、证书校验、请求超时和内容完整性校验集中在通道或传输层。日志、事件和应答中的 URL、参数及错误按来源脱敏。DevMind 专用 CA 配置限定在对应通道。 |
| 上限与重试 | 配置并发、队列字节数、下载和解包上限。重复受理、部分写入、重连和重启要有明确的清理或恢复路径。重试沿用原任务身份或业务幂等条件。 |

## 实施顺序与验收

| 阶段 | 可验收结果 |
| --- | --- |
| 1. 协议与问答基线 | 提取协议、控制通道和会话编排边界。对照 Java 验证普通问答、图文、上下文、附件、授权、续接、取消及重连。 |
| 2. 项目会话与持久状态 | 验证项目映射、单仓/多仓、用户与需求工作区、查询、收口和释放。用存量布局验证切换后的目录识别、transcript 续接和重启对账。 |
| 3. 执行、文件与节点运维 | 接入 `exec`、构建、测试程序和产物链，再增加终端、文件、受管进程、节点代理和隧道。各能力按协议矩阵验收。 |
| 4. 发布与切换 | 补齐 Go 发布包与服务端升级契约，按操作系统和架构验证安装、升级和回滚。使用独立节点灰度，完成活动任务排空、配置映射、持久状态兼容和回滚演练后再迁移存量节点。现有 [Java 升级包服务](../devmind-agent/src/main/java/com/devmind/agent/service/RunnerPackageService.java)只接受 JAR，Go 升级需单独接入。 |

功能开发在对应包运行 Go 测试，协议用例覆盖正常路径及相关失败、取消或重连。真实接口回归遵循[仓库 E2E 规范](../docs/core/e2e-testing-standard.md)。在 README 中记录已验收的能力和配置，在评审中标明此次涉及的协议门控、兼容行为和验证结果。
