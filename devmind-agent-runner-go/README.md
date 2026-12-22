# DevMind Go Agent Runner

> **维护状态：现役执行体。** 新部署、功能开发与协议适配均在本模块进行。Java Runner 自 2026-12-11 起停止维护，仅供历史回滚与兼容参考。

Go runner 通过现有的 `/ws/agent` 接口接入 DevMind。目标节点需要安装 Claude CLI 并配置可用的 Claude 账号。发布包内的 runner 无需 Go 或 Java 运行时。

## 架构与开发

- [架构设计](ARCHITECTURE.md)定义目标包结构、依赖方向、生命周期和 Java 迁移顺序。
- [模块开发约定](AGENTS.md)规定后续变更必须遵守的规则和评审依据。

## 当前项目结构

| 目录 | 职责 |
| --- | --- |
| `cmd/devmind-agent-runner-go` | 命令行入口、配置解析和 Windows 服务入口 |
| `internal/protocol`、`internal/control` | 下行帧类型、控制连接、心跳重连和上行队列 |
| `internal/runner` | 命令分发和会话编排 |
| `internal/workspace` | 问答沙箱、项目路径映射、Git 工作区及只读查询 |
| `internal/claude`、`internal/process` | Claude CLI 参数和流式消息、跨平台进程管理 |
| `internal/sessionio`、`internal/transfer` | 上下文和附件落盘、DevMind HTTP 上传下载及校验 |
| `internal/verify` | CAP-73 产物 manifest、ZIP 安全校验与增量补丁 |
| `internal/tunnel` | CAP-70 反向出口隧道客户端（二进制流帧、白名单、TCP relay） |
| `cmd/package-runner` | 跨平台构建、发布归档和 SHA-256 清单 |
| `deploy` | 配置模板和三种服务管理脚本 |

## 构建

从仓库的 `devmind-agent-runner-go` 目录执行，构建机使用 Go 1.25 或更新版本。

```text
go test ./...
go run ./cmd/package-runner -version v0.1.0
```

发布走 `scripts/build-dist.sh` 统一打包：自动生成 `v<基线>-go<协议>.<构建戳>` 单调版本（协议号取
`internal/protocol/control.go` 的 `CurrentVersion`），六平台包产出到 `tmp/go-runner/release`
并随分发包装进 `runner/go/`（`--skip-go-runner` 复用已有产物）；管理员再从包内取文件经
「Agent 节点 → Runner 包」页面上传托管。只需 Go 发布包时仍可直接跑 package-runner。

默认输出到 `../tmp/go-runner/release`。Windows 生成 ZIP，Linux 和 macOS 生成 tar.gz，均覆盖 amd64 和 arm64。归档包含 runner、对应平台的服务脚本、配置模板和许可证。全量构建还会生成 `devmind-agent-runner-go-<版本>-all.zip`，内含六个平台包和 `SHA256SUMS-<版本>.txt`，可在 Runner 包页一次上传更新全部槽位。可使用 `-target darwin/arm64` 等参数构建单个平台（单平台模式不生成汇总包），或用 `-output` 指定输出目录。

开发时可以直接运行 `go build ./cmd/devmind-agent-runner-go`。本仓库验证时使用 `-o ../tmp/go-runner/<文件名>` 将二进制放到 `tmp/`。

## 配置

1. 解压对应平台的包到长期使用的本地目录。在 DevMind 平台创建独立节点。
2. 将 `runner.example.json` 复制为 `runner.json`。填写实际 `serverUrl`，跨机器使用 `wss://`。服务模式建议为 `claudePath` 配置绝对路径，并将 `claudeConfigDir` 指向运行账号可用的 Claude 配置目录。
3. 将节点 token 写入 `runner.token`，用 UTF-8 保存为单行，并将读取权限限于运行账号和管理员。运行账号需要能写工作目录及 Windows、macOS 的日志目录。

配置文件中的相对路径基于该配置文件所在目录。可先用 `-config runner.json -check-config` 检查配置、token 和 Claude CLI 路径。省略 `-check-config` 即以前台模式运行。前台调试还可以用 `DEVMIND_RUNNER_TOKEN` 注入 token，以及用 `-server-url`、`-workspace-root` 等命令行选项覆盖配置。

使用 `projectPaths` 将 DevMind 项目 ID 映射到节点上的已有目录，例如 `{"projectPaths":{"project-id":"./repositories/app"}}`。路径相对于配置文件解析，对应 Java 的 `project.<id>`。会话关闭后保留映射目录。无仓库且无映射的会话使用 `<workspaceRoot>/_session/<sessionId>` 沙箱。

使用 `worklogRoot` 或 `-worklog-root` 指定工作日志草稿根目录，缺省为服务账号的 `~/worklog`。每个用户使用自己的持久目录，已有草稿和 Git 元数据会保留。

`execAllowlist` 默认为空。默认模式按程序名或绝对路径逐行执行字面参数。显式设置 `execShell`（例如 `bash` 或 Git Bash 的绝对路径）时，节点上报协议 v27，并使用与 Java runner 一致的整段脚本执行方式、逐行首项前缀匹配和内置命令豁免。此兼容模式由管理员授权整段脚本，适用于可信的项目构建和部署步骤。配置中的 `workDir` 是无仓库且无项目映射时的执行目录，缺省为 `workspaceRoot/work`。CAP-66 可通过 `scanToolPaths` 为 `sca`、`sast` 和 `secrets` 指定二进制或工具目录。

`labels` 配置节点标签数组。只在非空时随 hello 上报，服务端据此更新节点标签。

hello 上报进程运行账号、托管方式、可识别的服务名和进程工作目录。Windows 服务名来自服务启动参数，systemd 和 LaunchAgent 模板提供服务名。自定义部署可通过 `DEVMIND_RUNNER_SERVICE_NAME` 或配置文件的 `serviceName` 提供名称。LaunchAgent 沿用服务端现有的 `process` 类型。

Runner 启动后在后台统计 `workspaceRoot` 下普通文件的逻辑大小，每 10 分钟刷新，hello 和 heartbeat 使用最近成功的统计。符号链接目标和根目录外的映射项目、工作日志目录均排除。

构建工作区默认保留 24 小时（`buildGcHours`），取最近一次构建步骤使用时间。首次巡检默认在启动 10 分钟后（`gcInitialDelayMinutes`），之后每 360 分钟巡检（`gcIntervalMinutes`）。`buildGcHours: 0` 关闭构建目录回收。回收范围限于独占 `workspaceRoot` 下由对应项目 Git 缓存登记的 detached 构建工作树。正在使用、人工锁定和归属未确认的目录保留。

问答沙箱及旧布局的会话目录默认保留 14 天（`gcDays`），需求工作树默认保留 7 天（`worktreeGcDays`）。两项均可设为 0 关闭相应回收。仓库工作区需全部登记在对应 Git 缓存、无用户改动，且远端分支已包含本地提交。持久用户工作区、映射目录、工作日志根以及含未知文件的多仓聚合目录会保留。

Runner 建立控制连接前会核对托管会话及存量 Java 布局中的 `.runner-pid`。可核实的孤儿 Claude 进程及其已核实子进程会被回收，原工作区保留。进程创建时间缺失或可执行文件不匹配的记录保留，以免误回收。Linux 使用 pidfd 执行回收。

`toolchainPaths` 可为 `java`、`mvn`、`node`、`npm`、`docker`、`git` 或 `python` 指定可执行文件或 bin 目录，例如 `{"toolchainPaths":{"java":"./jdk/bin"}}`。启动探测优先使用配置路径，找不到版本时回退到节点 PATH。Go 默认每 10 分钟重探测，`toolchainRefreshMinutes: 0` 只保留启动探测。非空工具链快照随 hello 上报，探测变化也随下一次 heartbeat 上报。

使用私有 CA 或自签名证书的 `wss://` 节点可通过 `caFile` 或 `-ca-file` 配置经独立渠道核验过的 PEM 证书。该设置仅用于此 runner 的 DevMind 连接，仍校验主机名与证书有效期。CAP-121 FR-11 起，一键安装脚本由服务端自动内置平台 CA（自签/私有链从服务端 TLS keystore 导出，或经 `devmind.agent.install-ca-file` 显式指定），安装时自动写出 `ca.pem` 并配置 `caFile`；手工部署或需更换 CA 时才用到本项。

## 界面升级

CAP-121 起，管理员可在「Agent 节点 → Runner 包」上传 `cmd/package-runner` 生成的 Go 发布包，平台按
windows/linux/darwin × amd64/arm64 六槽分别托管。节点 hello 上报 `runnerKind=go` 与实际架构后，
列表或详情页只为其匹配同平台包；下载、归档校验和换包由 runner 完成。Windows 服务、systemd、
launchd 与裸进程均可恢复运行，新版本启动检查失败时尝试恢复旧二进制。

有活跃会话时升级默认推迟，管理员确认后才能强制终止并升级。升级 ok 应答仅表示独立辅助进程已接管，
最终成功以节点以目标版本重新 ONLINE 为准。不认识自升级协议的旧 Go runner 仍需最后手工部署一次新基线。

2026-12-11 已在 194 的 Windows 服务节点 4 实测：手工换入支持升级的 `.2125` 基线后，通过节点详情页
非强制升级到 `.2130`；服务自动换包重连，默认节点标记和 `.previous` 回滚副本保留，updater 记录
`upgrade completed`，服务端确认 CAP-70 隧道恢复，真实 Claude 问答返回预期标记。包管理页同时完成
六槽展示、真实上传/下载 SHA-256 一致性及旧 Go/Java 节点防误升级验收。

## 安装为服务

在解压目录中运行下列命令。三套脚本都提供 `start`、`stop`、`restart`、`status`、`logs` 和 `uninstall`。
仅首次部署或回滚时需要手工停止服务并替换二进制；卸载服务会保留配置、token 和工作区。

### Linux systemd

```bash
sudo ./service-linux.sh install devmind
./service-linux.sh status
./service-linux.sh logs
```

将 `devmind` 换成已有的运行账号。安装后开机启动，进程异常退出后由 systemd 重启，日志由 journald 管理。

### Windows 服务

在管理员 PowerShell 中执行，输入将运行 Claude 的 Windows 账号凭据，并确保该账号有“作为服务登录”的权限。

```powershell
./service-windows.ps1 install -Credential (Get-Credential)
./service-windows.ps1 status
./service-windows.ps1 logs
```

Go runner 直接接入 Windows Service Control Manager。安装后开机启动并配置失败重启，运行日志位于 `logs/runner.log`。Windows 节点需要原生 `claude.exe`，服务账号还要能访问 Claude 的登录配置。

### macOS launchd

由已登录图形会话、持有 Claude 配置的用户执行。

```bash
./service-macos.sh install
./service-macos.sh status
./service-macos.sh logs
```

脚本安装用户级 LaunchAgent，登录时自启，进程退出时由 launchd 拉起，日志位于 `logs/runner.log`。 [Apple LaunchAgent 文档](https://developer.apple.com/library/archive/documentation/MacOSX/Conceptual/BPSystemStartup/Chapters/CreatingLaunchdJobs.html)

## 支持范围

- Claude 问答支持图文和文件输入、场景上下文包（schema 1/2，最大 64 MiB）、授权回复、同节点续接、结束、取消、心跳和重连对账。
- 无远程仓库的项目会话支持本地项目路径映射及 Git 提交署名。
- 支持平台分配的带键工作区。单仓和多仓支持准备、复用及释放。多仓独立缓存位于 `<project>/<owner>/<repo>/main`，代码位于 `worktrees/<key>/<repo>`，无工作区键的存量会话继续使用 `work/<repo>`。释放帧拒绝活动工作区，默认保留远端分支。
- 工作区视图从 v11 开放目录树、文本预览、相对 HEAD 的文件差异和 Git 状态。运行中会话按工具事件和定期轮询推送状态，已结束的托管会话可在同一 runner 进程中继续查询，工作区释放后失效。
- `workspace_finalize` 校验工作区归属，在临时 worktree 合并并以普通 push 更新基线。冲突和推送失败保留原 worktree，多仓可重试失败项。带工作区键的会话收口后保留 worktree 并尝试快进旧分支，旧布局在成功后清理。平台收口仍受 v7 门控，带工作区键的请求需 v10。操作者署名和远端分支清理沿用 v12、v19 可选字段。
- 已登记工作目录的会话支持退出前回传 `.devmind/output/`。文本走 JSON，二进制走附件接口，上传失败以事件报告并保留进程退出码。即时回传和工作日志会话可通过 Go 模块验证，平台入口分别受 v4、v5 门控。工作日志回传按会话启动时间过滤历史产物，保留 10 分钟宽限。
- 普通 exec 支持本地目录、指定 Git 分支或提交的构建 worktree、同执行链目录复用、stdout/stderr 和进程树超时。CAP-56 的评测和微调执行包支持下载、ZIP 校验、临时解包与参数绑定。
- CAP-73 开发中验证链（v22）支持 `verify_push`、`verify_pack`、`verify_patch`：显式需求分支推送、独立持久 verify clone、构建产物 manifest/ZIP、节点 HTTP 上传下载、按需求增量补丁及 pre/post hook 恢复。ZIP 校验拒绝路径逃逸、符号链接、重复/缺失/未列出文件和哈希不符；补丁只操作本需求 manifest 范围，保留环境配置与数据。已通过 `regression.verify-in-dev-runner` 真实 Spring + Go runner 隔离回归，包括首次全量同步和同 commit 强制重验零变更。
- CAP-57 分类服务支持从平台分发安装包、启动、查看状态、重启和停止。安装包通过大小和 SHA-256 校验后换版。重新启动 runner 进程后，可凭持久化 PID 和创建时间识别仍在运行的服务。服务管理器是否保留子进程取决于部署方式。
- CAP-58/59 会话终端通过 `execShell` 启用。可按需设置 `terminalAllowlist` 和 `terminalTimeoutSec`，默认使用内置命令白名单和 60 秒超时，空白名单禁用命令执行。字面参数可用引号分组，支持管道和条件连接，`cd` 单独执行。按当前目录补全文件和目录，按白名单补全命令。主动取消后可从最后确认的目录继续操作。
- CAP-115 终端工作区（v26 `terminal_ws_prepare` / `workspace_file_write`）已接入实际分发：准备帧物化 term-/req-/sid- 键工作区并持久化绑定（`terminal-bindings.json`，与 Java 格式互通），重启后自动恢复视图；直写限 256 KiB、自动建父目录、支持 expectedSha 乐观锁（冲突回当前 SHA）。绑定工作区的终端放开写档（`git:*`、构建工具、单目标 `>`/`>>` 重定向，父目录须已存在），递归删除根/HOME 与 `info/exclude` 写入硬块与 Java 对齐；绑定工作区也可用 `terminalWriteAllowlist` 覆盖写档白名单（空表拒一切）、`terminalAllowRedirect` 单独放开未绑定会话的重定向。释放成功即解绑。
- CAP-65 节点文件支持配置白名单内的目录列表、文本预览和保存、改名、删除及 HTTP 上传下载。改名保留同名目标，递归删除须显式确认，上传校验通过后才替换目标。
- CAP-104 程序型用例包支持凭节点令牌下载、校验响应 SHA-256、树形解包、输入文件注入，并通过 `exec_log` 分片回传结果和附件。命令沿用节点执行模式的 `execAllowlist` 规则。执行前探测 Java、Node 或 Python 运行时。下发的 PATH 和 JAVA_HOME 可选择节点侧 `toolchainPaths`、PATH 或 JAVA_HOME 已授权的运行时，缺少运行时或版本不符时按 `[toolchain]` 语义阻断执行。
- CAP-70 反向出口隧道随 v21 启用：独立 `/ws/agent-tunnel` 连接、host 白名单二次校验、TCP 双向 relay、流控与心跳保活，已经过隔离回归（`regression.tunnel-egress-relay`）。隧道人工重建（v27 `tunnel_reset`）已接入实际分发，通过容量 1 的非阻塞信号槽幂等触发断开重连。
- Go 节点默认上报 v2。显式配置 `execShell` 后上报 v27，累计覆盖普通 exec、决策实验室评测和微调、程序型用例包、运行中产物回传、持久工作日志会话、固定工作区和实时视图、开发中验证链、终端工作区及出口隧道。决策实验室所用 Python 解释器须在节点的 `execAllowlist` 中。节点代理可按 `git`、`claude`、`exec` 配置，代理更新从后续任务起生效。
- CAP-121 Go 自升级支持按 OS/架构匹配托管包，下载后校验大小与 SHA-256、解出固定二进制并预检配置，再由独立辅助进程换包和恢复运行；失败尝试回滚。`regression.go-runner-install-script` 与 `regression.go-runner-self-upgrade` 覆盖真实安装上线、裸进程换包重连，以及活跃问答 BUSY/force 取消后排空升级。

## 隔离回归

先按仓库 E2E 指南构建服务端。在本目录执行下列 Windows 示例，使用实际 DevMind 服务端和模拟 Claude CLI 验证图文问答、场景上下文、项目路径映射、工作区实时视图和收口。

```powershell
go build -o ../tmp/go-runner/devmind-agent-runner-go.exe ./cmd/devmind-agent-runner-go
go test -c -o ../tmp/go-runner/claude-fixture.exe ./internal/runner
$env:E2E_GO_RUNNER = (Resolve-Path ../tmp/go-runner/devmind-agent-runner-go.exe).Path
$env:E2E_GO_CLAUDE_FIXTURE = (Resolve-Path ../tmp/go-runner/claude-fixture.exe).Path
python ../tests/e2e/run.py --suite regression --isolated --case regression.chat-
python ../tests/e2e/run.py --suite regression --isolated --case regression.session-mapped-workspace
python ../tests/e2e/run.py --suite regression --isolated --case regression.fixed-workspace-finalize
python ../tests/e2e/run.py --suite regression --isolated --case regression.decision-lab-runner-bundles
python ../tests/e2e/run.py --suite regression --isolated --case regression.classify-runner-lifecycle
python ../tests/e2e/run.py --suite regression --isolated --case regression.node-file-operations
python ../tests/e2e/run.py --suite regression --isolated --case regression.tunnel-egress-relay
python ../tests/e2e/run.py --suite regression --isolated --case regression.verify-in-dev-runner
Remove-Item Env:E2E_GO_RUNNER, Env:E2E_GO_CLAUDE_FIXTURE
```
