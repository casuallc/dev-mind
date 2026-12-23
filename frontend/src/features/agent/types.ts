// Agent 节点能力（CAP-21）的类型定义，与后端 devmind-agent 模块对齐

export type AgentNodeStatus = 'ONLINE' | 'OFFLINE' | 'DISABLED'

export interface AgentNode {
  id: number
  name: string
  status: AgentNodeStatus
  os?: string
  labels?: string
  capabilities?: string
  runnerVersion?: string
  /** CAP-121：hello 显式上报的执行体类型（go）与架构；旧 runner 未上报 */
  runnerKind?: string
  runnerArch?: string
  /** 最近一次接入的远端地址（IP:端口），离线后保留便于排查 */
  remoteAddr?: string
  /** 平台默认执行节点：会话/项目未指定节点时调度到此（全平台至多一个） */
  isDefault?: boolean
  /** 工作区磁盘占用（字节，CAP-34 FR-05；旧 runner 未上报为 undefined） */
  workspaceBytes?: number
  /** WS 协议版本（CAP-34 FR-08；未上报的老 runner 按 v1 对待） */
  protocolVersion?: number
  /** 探测到的工具链（JSON 对象串，如 {"git":"2.47"}，CAP-34 FR-07；未上报为 undefined） */
  toolchain?: string
  /** 节点外网代理 URL（CAP-43；空 = 直连） */
  proxyUrl?: string
  /** 代理适用范围 CSV（git/claude/exec，CAP-43；配了代理空 scope 服务端默认 git） */
  proxyScopes?: string
  /** 文件访问根目录白名单（CAP-65；空/缺席 = 文件浏览不可用） */
  fileRoots?: string[]
  /** 节点级环境变量（CAP-106；明文，禁存密钥；执行下发时作 env 合并最低优先基底） */
  env?: Record<string, string>
  /** runner 运行身份（hello 上报；旧 runner 未上报为 undefined） */
  /** 节点侧 OS 用户（whoami 结果，如 NT AUTHORITY\SYSTEM / root） */
  runUser?: string
  /** 托管形态：windows-service / systemd / process（裸进程或未知） */
  serviceMode?: string
  /** 服务/unit 名（未上报为 undefined，引导命令用占位符） */
  serviceName?: string
  /** runner 进程工作目录 */
  workDir?: string
  /** 活跃会话数（列表接口聚合各会话模块 SPI 填充；RUNNING/WAITING_INPUT/WAITING_AUTH 三态） */
  activeSessionCount?: number
  lastHeartbeatAt?: string
  createdAt?: string
}

/** 创建节点响应：token 仅此一次可见 */
export interface IssuedNode {
  node: AgentNode
  token: string
}

export type RunnerOS = 'windows' | 'linux' | 'darwin'
export type RunnerArch = 'amd64' | 'arm64'

/** CAP-121 服务端托管的 Go runner 包；每个 OS/架构槽位各一份，上传即替换该槽位。 */
export interface RunnerPackage {
  id: number
  version: string
  sha256: string
  sizeBytes: number
  runnerKind: string
  targetOs?: RunnerOS
  targetArch?: RunnerArch
  originalFilename?: string
  uploadedAt?: string
  uploadedBy?: string
}

export type UpgradeStatus = 'ACCEPTED' | 'BUSY' | 'ALREADY_LATEST' | 'REJECTED'

/** 手动升级结果（后端恒 200，业务结果看 status） */
export interface UpgradeResult {
  status: UpgradeStatus
  message: string
  activeSessions?: number
}

/** 节点上的活跃会话（GET /agent-nodes/{id}/active-sessions，强制升级前展示） */
export interface NodeActiveSession {
  sessionId: string
  /** SESSION = 项目开发会话；CHAT = 通用问答 */
  kind: 'SESSION' | 'CHAT'
  title?: string
  status: string
  createdBy?: string
  createdAt?: string
}

/** CAP-71 审计日志分类（九类） */
export type AuditCategory =
  | 'CONNECTION' | 'TUNNEL' | 'COMMAND' | 'PROXY' | 'CONTEXT'
  | 'FILE_TRANSFER' | 'RULE' | 'PACKAGE' | 'NODE'

/** 审计结果 */
export type AuditResult = 'OK' | 'FAIL' | 'REJECTED'

/**
 * CAP-71 节点审计日志（GET /agent-nodes/audit-logs，服务端真分页）。
 * nodeId/nodeName 在 REJECTED、代理未命中规则时为空；actor 仅管理操作（规则/包/节点运维）有值。
 */
export interface AgentAuditLog {
  id: number
  createdAt?: string
  category: AuditCategory
  event: string
  nodeId?: number
  nodeName?: string
  actor?: string
  remoteAddr?: string
  /** 代理 host:port / sessionId / transferId / 规则 pattern 等 */
  target?: string
  result: AuditResult
  bytesUp?: number
  bytesDown?: number
  durationMs?: number
  detail?: string
}

// ---------------- CAP-126 runner.json 配置建议与字段说明 ----------------

/** 单个配置参数的完整说明；generatedValue 为 JSON 字面量，不是节点实际配置。 */
export interface RunnerConfigFieldView {
  name: string
  type: string
  required: boolean
  defaultValue: string
  generatedValue: string
  description: string
  howToFill: string
  example: string
}

/** GET /agent-nodes/{id}/runner-config：指定 OS 的完整 runner.json 建议与逐项填写指南。 */
export interface RunnerConfigView {
  nodeId: number
  nodeName: string
  os: 'windows' | 'linux'
  fileName: string
  serverUrl: string
  config: string
  notes: string[]
  fields: RunnerConfigFieldView[]
}

/** CAP-65 节点文件浏览：目录一层条目 */
export interface NodeFileEntry {
  name: string
  dir: boolean
  /** 文件字节数（目录缺席） */
  size?: number
  /** 修改时间（ISO 串，渲染走 fmtTime） */
  mtime?: string
}

/** GET /agent-nodes/{id}/files/list 响应 */
export interface NodeFileList {
  entries: NodeFileEntry[]
  truncated: boolean
}

/** GET /agent-nodes/{id}/files/read 响应 */
export interface NodeFileContent {
  content: string
  size: number
}

// ---------------- CAP-70 出口规则（egress_rules，仅 ADMIN 可见/可配） ----------------

/** 出口规则：host glob 命中即经指定节点反向隧道出访（socks5h/CONNECT，runner 侧解析 DNS） */
export interface EgressRule {
  id: number
  /** host glob：精确或 *.后缀，小写规范化入库 */
  hostPattern: string
  nodeId: number
  nodeName?: string
  enabled: boolean
  sort: number
  remark?: string
  /** 节点 WS 协议版本（<21 = runner 太老无隧道能力，保存时前端警告） */
  nodeProtocolVersion?: number
  /** 隧道在线徽标（缺席 = 节点不在线或协议不支持） */
  tunnelOnline?: boolean
  createdAt?: string
  updatedAt?: string
}

/** GET /egress-rules/status：各节点隧道在线徽标数据 */
export interface EgressTunnelStatus {
  nodeId: number
  nodeName?: string
  nodeStatus?: string
  protocolVersion?: number
  supportsTunnel: boolean
  tunnelOnline: boolean
}

/** 新建/编辑出口规则请求 */
export interface EgressRuleBody {
  hostPattern: string
  nodeId: number
  enabled?: boolean
  sort?: number
  remark?: string
}
