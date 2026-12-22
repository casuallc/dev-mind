# CAP-121 Go Runner 包托管与界面升级

> 能力 ID：CAP-121 ｜ 分类：底座 ｜ 状态：已实现 ｜ 日期：2026-12-11
> 决策记录：后续执行体统一为 Go，不再扩展 Java runner 升级能力；Go 发布包按 OS/架构分槽托管，
> 节点 hello 显式上报 runnerKind/runnerArch，升级目标由服务端匹配。Windows 运行中的 exe 由独立
> 辅助进程在旧进程退出后替换，重启失败恢复旧二进制。新建节点的一键安装同步只生成 Go 配置与
> 原生服务，不再下载 Java JAR；私有 CA 显式下发给安装器和 runner，不恢复 trust-all。
> M5 起安装脚本自动内置平台 CA：优先运维显式配置（devmind.agent.install-ca-file），否则从服务端
> 自身 TLS keystore 导出自签/私有链；公开 CA 与纯 HTTP 不注入，-CAFile/--ca-file 保留为覆盖项。

## 1. 目的

CAP-21 FR-09 只支持全局单份 Java JAR，Go runner 收到 upgrade 帧仍固定返回手工安装提示。
本能力补齐 Go 发布包上传、下载、节点版本比对和界面手动升级，使 Go 节点无需逐台手工换包。
Java runner 保留现状供历史回滚，不进入新包管理和节点升级链路。

## 2. 功能需求

### M1 服务端 Go 包托管

- **FR-01 分槽托管**：Go 包支持 windows/linux/darwin × amd64/arm64 六个槽位；每个槽位最多一份，
  同槽上传替换，不同槽互不影响。存量 Java 单行包及无类型参数的既有端点保持原行为。
- **FR-02 发布包校验**：只接收 `cmd/package-runner` 生成的规范文件名和归档：Windows=.zip、
  Linux/macOS=.tar.gz；从文件名提取版本、OS、架构；检查归档内预期 Go 可执行文件存在，拒绝路径穿越、
  重复可执行文件和平台/扩展名不匹配。元数据记录完整包 SHA-256、大小和原文件名。全量构建额外生成
  `devmind-agent-runner-go-<version>-all.zip`，含六平台归档及 SHA-256 清单；上传时先校验六槽完整、
  版本一致、清单匹配和全部槽位防倒退，再统一写入，任一校验失败不改变现有槽位。
- **FR-03 节点身份**：Go hello 上报 `runnerKind=go`、`runnerArch=runtime.GOARCH`；服务端规范化
  落库并在节点视图返回。未上报或 Java 节点不提供升级入口，服务端同样拒绝误升级。
- **FR-04 下载与升级**：Go runner 以节点 token 下载对应槽位，校验长度和 SHA-256；升级帧携带
  `runnerKind/targetOs/targetArch`，runner 再校验与自身平台一致。节点列表、详情按 Go 节点对应槽位
  比较版本，只批量升级有匹配托管包的在线 Go 节点。既有 `install-script` 同步改为按目标机架构
  下载 Go 包，生成 `runner.json` + 权限收敛的 token 文件，并注册原生 Windows 服务或 systemd；
  私有 CA 通过显式文件同时供安装下载和运行期 WSS 校验。

### M2 Go runner 自升级

- **FR-05 忙碌语义**：有活跃会话时非强制升级回 `upgrade_ack{ok:false,reason:"busy"}`；force=true
  先取消并等待会话退出，超时不换包。同一节点同时只允许一个升级。
- **FR-06 暂存与校验**：在 runner 可执行文件所在目录的私有升级目录下载归档，限制大小并校验
  SHA-256；只提取预期可执行文件到暂存路径，以 `-check-config` 验证新二进制与现有配置兼容。
- **FR-07 换包重启**：暂存成功后启动同版本 runner 副本作为升级辅助进程，再回 ok ack 并退出。
  辅助进程等待旧 PID 退出，备份旧二进制、原子换入新二进制，并按原运行形态重启 Windows 服务、
  systemd/launchd 服务或原命令行进程。不得依赖 shell 拼接路径或参数。
- **FR-08 失败恢复**：下载、校验、暂存失败只回失败 ack，旧进程继续运行；换入后启动失败则恢复
  备份并尝试启动旧版本。辅助过程写独立 upgrade 日志，不记录 token。

### M3 前端

- **FR-09 Runner 包页**：仅展示 Go 六槽包；上传时从规范文件名识别目标平台并接收对应 zip/tar.gz，或识别
  `...-all.zip` 一次更新全部六槽，展示版本、SHA-256、大小、上传时间/人并支持下载。上传防倒退确认沿用既有 force 语义。
- **FR-10 节点升级交互**：节点版本列显示 Go/Java 类型；Go 节点有对应包且版本不同时显示可升级，
  单节点与批量升级复用现有确认、BUSY 活跃会话清单和强制升级流程。Java/未知类型不显示可升级。

### M5 安装脚本自动内置 CA

- **FR-11 CA 自动下发**：`install-script` 端点在 serverUrl 为 wss 时向脚本注入平台 CA（base64 内嵌），
  脚本自行写 `<install>/ca.pem`，安装期包下载与 runner 运行期 WSS 校验（runner.json `caFile`）都使用它，
  操作者无需再手工准备 PEM。CA 来源按优先级：①`devmind.agent.install-ca-file` 显式 PEM 路径
  （反代终止 TLS 等场景由运维指向代理 CA）；②服务端自身 `server.ssl.key-store` 证书链——先用 JVM 默认
  信任库验证，不受信（自签/私有 CA）才导出整条链注入，受公开根信任则不注入；③皆不满足不注入。
  纯 ws（无 TLS）不注入。脚本 `-CAFile`/`--ca-file` 参数保留，显式传参覆盖内置 CA。
  前端节点创建弹窗与安装说明同步改为「脚本已自动内置 CA，显式参数仅用于覆盖」。

## 3. 否决方案

- 不继续使用单份全局包并用文件名猜节点类型：跨 OS/架构必然误发，且 Windows/Linux 无法共用二进制。
- 不在 runner 进程内直接覆盖正在运行的 Windows exe：文件占用和 SCM 生命周期会造成半升级状态。
- 不通过 trust-all 或关闭 TLS 校验简化下载：复用现有 CA、主机名和证书有效期验证。
- 不自动按 hello 版本升级：保留管理员显式触发和强制升级确认。

## 4. 架构与模块归属

- `devmind-agent`：RunnerPackage 多槽元数据、归档检查、下载鉴权、hello 元数据、升级目标匹配。
- `devmind-agent-runner-go`：upgrade 协议解码、下载/解包/暂存、辅助换包进程、服务重启与回滚。
- `frontend/src/features/agent`：Go 包管理面板和按节点身份匹配版本的升级 UI。
- `devmind-common` / `docs/design/agent-runner-protocol.md`：记录 upgrade/hello 新增可选字段；
  老 runner 忽略新字段，本能力不提升协议主版本。

## 5. 数据模型

```
runner_packages(
  id, version, sha256, size_bytes, original_filename, uploaded_at, uploaded_by,
  runner_kind NULL,       -- NULL/JAVA=存量 Java；GO=新 Go 包
  target_os NULL,         -- GO 时 windows/linux/darwin
  target_arch NULL        -- GO 时 amd64/arm64
)
agent_nodes + runner_kind VARCHAR(16) NULL, runner_arch VARCHAR(16) NULL
文件：data/agent-runner/runner.jar（存量）
      data/agent-runner/go/<os>-<arch>/<原始规范文件名>（Go 当前槽位）
```

新列允许 NULL，兼容 H2/PG 存量表自动加列；Go 槽位使用固定保留 id，避免引入复合主键迁移。

## 6. API 概要

```
POST /api/agent-nodes/runner-package?type=GO&force=false  multipart 上传 Go 单平台包；all.zip 时返回六槽列表
GET  /api/agent-nodes/runner-packages?type=GO              Go 六槽当前包列表
GET  /api/agent-nodes/runner-package?type=GO&os=&arch=     指定槽元数据
GET  /api/agent-nodes/runner-package/download?type=GO&os=&arch=&token=
POST /api/agent-nodes/{id}/upgrade?force=false             仅 Go 节点；服务端选择匹配槽
```

无 `type` 的存量 Java 查询/上传/下载端点不扩展新功能。上传和升级仍仅 ADMIN；下载仍采用
节点 token 或登录态双认证，并保留包下载审计。

## 7. 安全

- token 只用于下载 URL 查询参数并沿用既有鉴权，不进入升级日志、辅助进程参数或响应。
- 上传仅管理员；服务端不信任客户端声明的版本/平台，全部从规范文件名和归档内容核对。
- runner 限制 Content-Length 与实际字节数，归档只解出固定文件名，禁止绝对路径、`..` 和符号链接。
- 升级只在活跃会话处理完成后执行；辅助进程参数为本地绝对路径/PID/服务名，不使用 shell 命令串。
- 新二进制先通过现有配置检查；启动失败恢复旧包。TLS 使用原 TLSConfig，不新增跳过校验开关。

## 8. 里程碑

- M1：CAP 文档、服务端多槽托管与节点身份/目标匹配、单元测试。
- M2：Go 下载暂存、辅助换包、服务/进程重启与失败回滚、Go 单元测试。
- M3：前端 Go 包管理和升级 UI、类型检查。
- M4：隔离 E2E（真实安装脚本上线、真实 WS 升级、重连后版本变化、错误摘要不换包、BUSY/force），
  清理自起进程；194 先手工部署支持升级的基线，再通过界面完成一次真实升级。
- M5：安装脚本自动内置 CA（FR-11）——CA 提供方（显式配置 / keystore 导出 / 公开信任判定）、
  模板注入与覆盖逻辑、单元测试；194 真实安装验证。

验收记录（2026-12-11）：两条隔离 E2E 均通过，真实升级用例同时覆盖活跃问答 BUSY、force 取消并
排空会话后换包。194 节点 4 从 `v0.1.0-go27.20261210.2125` 手工换入基线，再通过真实节点详情页
非强制升级到 `v0.1.0-go27.20261210.2130`；Windows 服务自动恢复、默认标记保留、`.previous` 存在、
updater 记录 `upgrade completed`，服务端出现节点 4「隧道已建立」，真实 Claude 问答返回预期标记。
包管理 UI 已验证六槽、Windows/amd64 上传与下载 SHA-256 一致，以及未上报身份的旧 Go 和 Java 节点
均无升级入口。

## 9. 验收标准

- 六个 Go 槽可独立上传/查询/下载，也可用一个规范 all.zip 统一更新；非法文件名、平台不匹配、缺可执行文件、
  六槽不完整、版本不一致或 SHA-256 清单错误均拒收，校验失败不改变现有槽位。
- Java/未知 runner 无升级入口且服务端拒绝；Go 节点只收到自身 OS/架构的包。
- Windows 服务节点从界面升级后自动重连，hello 版本变为目标版本，隧道恢复；活跃会话默认推迟。
- 错误 SHA、坏归档、配置检查失败不改变运行中旧版本；换包启动失败可恢复旧版本。
- `mvn -q test`、`go test ./...`、`npx tsc -b` 通过，隔离 E2E 通过后无自起进程残留。

## 10. 风险与开放问题

- Go 发布版本目前允许自由字符串，防倒退只对有可比较构建戳的版本强制；发布时应使用单调版本。
- Windows 服务账号必须拥有本目录写权限和启动自身服务的权限，否则升级前检查失败或回滚后需管理员介入。
- 首次接入能力的旧 Go runner 不认识自升级，仍需一次手工部署基线；这是协议演进的一次性成本。
- 升级 ack 只表示辅助进程已接管，最终成功以节点重连、目标版本和隧道状态为准。
