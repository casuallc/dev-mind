# CAP-126 Agent Runner 配置查看与生成

> 能力 ID：CAP-126 ｜ 分类：底座 ｜ 状态：已实现 ｜ 日期：2026-12-23
> 决策记录：在 Agent 节点详情「配置」页提供 Go runner 的 `runner.json` 建议稿与全字段说明，
> 配置文本和字段元数据由服务端同一来源生成，避免前端说明与实际 schema 漂移。首版只生成可复制/
> 下载的建议配置，不读取、不覆盖节点正在使用的文件；节点实配查看后续可复用 CAP-65 文件浏览白名单。
> `execShell` 在建议稿中显式给出安全默认路径，解决一键安装只生成最小配置、节点误长期停留协议 v2 的问题。

## 1. 目的

Go runner 的二进制版本与协议版本独立：只有 `execShell` 非空才上报完整协议 v27。现有安装脚本
只写最小 `runner.json`，运维难以发现缺项，也没有统一位置查询每个字段的默认值、合法范围和填写方式。
本能力把完整配置生成和字段级填写指导收敛到 Agent 节点管理界面。

## 2. 功能需求

### M1 配置建议稿与字段手册

- **FR-01 按节点生成**：节点详情「配置」页新增「Runner 配置（runner.json）」入口，支持 windows/linux
  两种目标系统；默认按节点 hello 上报 OS 预选。`serverUrl` 与安装脚本一致，按当前请求入口及
  X-Forwarded-* 推导；wss 时预填 `caFile=ca.pem`。
- **FR-02 完整建议稿**：生成 Go `settings` 全部 27 个 JSON 字段，含连接、工作区、exec/终端策略、
  扫描工具、工具链、回收、Claude、token/CA/日志和并发配置。使用合法 JSON、稳定字段顺序、UTF-8；
  支持复制和下载 `runner.json`。token 只写 `tokenFile` 路径，不生成或回显 token。
- **FR-03 参数说明**：同屏表格列出每个字段的类型、是否必填、默认值、本次生成值、作用、填写方法
  与示例；覆盖空数组与空字符串的差异、相对路径基准、合法枚举键、数值范围及生效方式。
- **FR-04 关键风险提示**：明确 `execShell` 非空才上报 v27，且整段脚本执行仅授权可信项目；
  `execAllowlist` 空表拒绝 exec，显式空 `terminalAllowlist` 拒绝全部终端命令，未配置该字段才是
  内置只读档；绑定工作区写档受 `terminalWriteAllowlist` 控制；改配置后需 `-check-config` 预检并重启。
- **FR-05 权限与审计**：沿用「生成安装脚本」按钮权限 `admin.agent-nodes.action.install-node`，
  新端点登记 API 权限规则；查看/下载均记 `RUNNER_CONFIG` 包管理审计，包含节点、目标 OS 和操作人。
- **FR-06 不冒充实配**：界面和 API 明示返回的是建议稿而非节点当前文件，不承诺远端已生效；
  不新增 runner 协议、不改一键安装脚本既有最小配置行为。

## 3. 否决方案

- **前端硬编码字段手册与 JSON 模板**：Go schema 演进后极易漂移，且 Windows/Linux 分支重复；否决。
- **把生成配置当节点当前配置展示**：平台没有 runner.json 在线读取协议，会误导排障；否决。
- **首版直接远端覆盖配置并重启**：影响在跑会话且 token/路径可能不适配目标机，风险过高；否决。
- **默认留空 execShell**：会继续产生「二进制已升级但协议仍 v2」；建议稿显式填充，风险以文案说明。

## 4. 架构与模块归属

- `devmind-agent`：`AgentRunnerConfigService` 统一生成 JSON 与字段元数据；`AgentNodeController`
  暴露只读端点并复用入口 URL 推导、审计。
- `devmind-auth`：复用既有 install-node 动作，在 `ApiPermissionCatalog` 登记新 GET 端点。
- `frontend/src/features/agent`：新增 `RunnerConfigDrawer`，节点详情配置页挂载；API/types 自包含。
- `devmind-agent-runner-go`：首版无代码改动；字段清单以其 `cmd/.../config.go` 和 README 为事实源，
  Go 新增配置字段时必须同步本能力元数据和建议稿。

## 5. 数据模型

无新表、无节点表字段、无配置持久化。响应中的配置文本按请求即时生成；审计复用 `agent_audit_logs`，
分类 `PACKAGE`、事件 `RUNNER_CONFIG`。

## 6. API 概要

```
GET /api/agent-nodes/{id}/runner-config?os=windows|linux
→ {
  nodeId, nodeName, os, fileName: "runner.json", serverUrl,
  config: "<完整 JSON 文本>", notes: [...],
  fields: [{ name, type, required, defaultValue, generatedValue,
             description, howToFill, example }]
}
```

仅登录用户可访问，并受 `admin.agent-nodes.action.install-node` 按钮权限约束；不支持节点 token
匿名拉取，也不提供写回端点。

## 7. 安全

- 响应不含节点 token、token 哈希、CA 内容或本机密钥路径；只含相对 token/CA 文件名。
- 建议稿中的 exec/终端白名单只是可编辑起点，部署前须按目标机最小化；execShell 属特权兼容模式。
- 生成接口不触发远程执行、不写节点文件、不重启服务；权限与安装脚本生成同级。
- serverUrl 使用当前登录请求入口，不接受客户端自由传入，避免生成指向任意外部主机的连接配置。

## 8. 里程碑

- M1（已交付）：CAP 文档、服务端生成器与 27 字段元数据、权限/审计、控制器单测；前端抽屉、
  复制/下载、OS 切换、全字段表格与类型检查。

## 9. 验收标准

- Windows/Linux 响应覆盖 Go settings 全部 27 个字段且 config 为合法 JSON；字段顺序稳定。
- Linux 默认 `execShell=/bin/bash`，Windows 默认 Git Bash 路径；非空 execShell 的 v27 提示可见。
- serverUrl 正确识别 X-Forwarded-Proto/Host；wss 含 `caFile=ca.pem`，ws 不含 CA 内容。
- 响应与生成文件均无 token 值；非法 OS 400、未知节点 404、无权限 403；每次成功生成写审计。
- 前端可复制/下载配置，参数字段与生成值一一对应；`mvn -q test`、`npx tsc -b` 通过。

## 10. 风险与开放问题

| 编号 | 项 | 口径 |
|---|---|---|
| R1 | Go 新字段与服务端元数据漂移 | 接受首版人工同步；字段测试固定 27 项，Go 改 schema 时同步更新测试 |
| R2 | 通用 execAllowlist 不适合所有节点 | 生成稿仅是起点，表格要求按实际构建命令裁剪，不自动下发 |
| O1 | 查看节点真实 runner.json | 后续通过 CAP-65 白名单读取，需独立授权与脱敏设计 |
| O2 | 在线编辑、预检与重启 | 待真实配置查看落地后另立里程碑，不在首版隐式执行 |
