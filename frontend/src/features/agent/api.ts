// Agent 节点能力（CAP-21）的接口封装：页面只依赖本文件，不直接碰 shared client
import { api } from '../../shared/api/client'
import { getAccessToken } from '../auth/authStore'
import type {
  AgentAuditLog,
  AgentNode,
  AuditCategory,
  AuditResult,
  EgressRule,
  EgressRuleBody,
  EgressTunnelStatus,
  IssuedNode,
  NodeActiveSession,
  NodeFileContent,
  NodeFileList,
  RunnerConfigView,
  RunnerPackage,
  UpgradeResult,
} from './types'

export function listAgentNodes(): Promise<AgentNode[]> {
  return api.get<AgentNode[]>('/agent-nodes')
}

/** CAP-71 审计分页响应（对应后端 PageView） */
export interface AuditLogPage {
  items: AgentAuditLog[]
  total: number
  page: number
  size: number
}

/** 节点审计日志（CAP-71，服务端真分页 page 从 0 起；keyword 匹配详情/节点/来源/目标四列） */
export function listAuditLogs(params: {
  category?: AuditCategory
  event?: string
  nodeId?: number
  result?: AuditResult
  keyword?: string
  page?: number
  size?: number
} = {}): Promise<AuditLogPage> {
  const q = new URLSearchParams()
  if (params.category) q.set('category', params.category)
  if (params.event) q.set('event', params.event)
  if (params.nodeId != null) q.set('nodeId', String(params.nodeId))
  if (params.result) q.set('result', params.result)
  if (params.keyword) q.set('keyword', params.keyword)
  q.set('page', String(params.page ?? 0))
  q.set('size', String(params.size ?? 20))
  return api.get<AuditLogPage>(`/agent-nodes/audit-logs?${q.toString()}`)
}

export function createAgentNode(body: { name: string; labels?: string }): Promise<IssuedNode> {
  return api.post<IssuedNode>('/agent-nodes', body)
}

/**
 * 编辑节点（CAP-34 FR-07 标签 / CAP-43 外网代理 / CAP-65 文件访问根目录 / CAP-106 环境变量）。
 * 字段缺席 = 不动该配置；labels "" 清空标签；proxyUrl "" 清空代理（连同 scopes）；
 * fileRoots [] 清空白名单；env {} 清空环境变量、空值 = 删该 key。
 */
export function updateAgentNode(
  id: number,
  body: { labels?: string; proxyUrl?: string; proxyScopes?: string; fileRoots?: string[]; env?: Record<string, string> },
): Promise<AgentNode> {
  return api.put<AgentNode>(`/agent-nodes/${id}`, body)
}

export function disableAgentNode(id: number): Promise<AgentNode> {
  return api.post<AgentNode>(`/agent-nodes/${id}/disable`)
}

export function enableAgentNode(id: number): Promise<AgentNode> {
  return api.post<AgentNode>(`/agent-nodes/${id}/enable`)
}

export function deleteAgentNode(id: number): Promise<void> {
  return api.del(`/agent-nodes/${id}`)
}

export function setAgentNodeDefault(id: number): Promise<AgentNode> {
  return api.post<AgentNode>(`/agent-nodes/${id}/default`)
}

export function unsetAgentNodeDefault(id: number): Promise<AgentNode> {
  return api.post<AgentNode>(`/agent-nodes/${id}/unset-default`)
}

// ---------------- CAP-121 Go runner 六平台包托管与升级 ----------------

/** 当前全部 Go 托管包；每个 OS/架构槽位至多一条。 */
export function listRunnerPackages(): Promise<RunnerPackage[]> {
  return api.get<RunnerPackage[]>('/agent-nodes/runner-packages?type=GO')
}

/** 上传单平台包返回单个视图；all.zip 汇总包一次更新六槽并返回视图数组。 */
export function uploadRunnerPackage(file: File, force = false): Promise<RunnerPackage | RunnerPackage[]> {
  const form = new FormData()
  form.append('file', file)
  return api.upload<RunnerPackage | RunnerPackage[]>(`/agent-nodes/runner-package?type=GO${force ? '&force=true' : ''}`, form)
}

export function upgradeAgentNode(id: number, force = false): Promise<UpgradeResult> {
  return api.post<UpgradeResult>(`/agent-nodes/${id}/upgrade${force ? '?force=true' : ''}`)
}

/** 隧道人工重建（协议 v27+）：隧道假死时经主通道指令 runner 断开重连出口隧道 */
export function resetNodeTunnel(id: number): Promise<{ status: string; message: string }> {
  return api.post<{ status: string; message: string }>(`/agent-nodes/${id}/tunnel-reset`)
}

/** 节点上的活跃会话清单（强制升级前展示「会终止哪些会话」） */
export function listNodeActiveSessions(id: number): Promise<NodeActiveSession[]> {
  return api.get<NodeActiveSession[]>(`/agent-nodes/${id}/active-sessions`)
}

/** 管理员下载指定 Go 平台托管包（api client 只解 JSON，二进制走原生 fetch + blob）。 */
export async function downloadRunnerPackage(pkg: RunnerPackage): Promise<void> {
  const query = new URLSearchParams({ type: 'GO', os: pkg.targetOs ?? '', arch: pkg.targetArch ?? '' })
  const res = await fetch(`/api/agent-nodes/runner-package/download?${query.toString()}`, {
    headers: { Authorization: `Bearer ${getAccessToken() ?? ''}` },
  })
  if (!res.ok) throw new Error(`下载失败: ${res.status}`)
  const blob = await res.blob()
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = pkg.originalFilename || `devmind-agent-runner-go-${pkg.version}-${pkg.targetOs}-${pkg.targetArch}.${pkg.targetOs === 'windows' ? 'zip' : 'tar.gz'}`
  a.click()
  URL.revokeObjectURL(a.href)
}

/** 参数化安装脚本下载（登录态；token 运行时传入）。内嵌 token 版直接用 installScriptUrl 直链，无需走此函数。 */
export async function downloadInstallScript(id: number, os: 'windows' | 'linux'): Promise<void> {
  const res = await fetch(`/api/agent-nodes/${id}/install-script?os=${os}`, {
    headers: { Authorization: `Bearer ${getAccessToken() ?? ''}` },
  })
  if (!res.ok) throw new Error(`下载失败: ${res.status}`)
  const blob = await res.blob()
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = os === 'windows' ? 'install-runner.ps1' : 'install-runner.sh'
  a.click()
  URL.revokeObjectURL(a.href)
}

// ---------------- CAP-126 Go runner 配置建议 ----------------

/** 生成完整 runner.json 建议与 27 项字段说明；只读，不读写节点上的真实配置。 */
export function getRunnerConfig(id: number, os: 'windows' | 'linux'): Promise<RunnerConfigView> {
  return api.get<RunnerConfigView>(`/agent-nodes/${id}/runner-config?os=${os}`)
}

// ---------------- CAP-65 节点文件浏览（全端点仅 ADMIN；节点离线/协议 <v18/未配白名单 后端 409） ----------------

const fileQs = (root: string, path: string) =>
  `root=${encodeURIComponent(root)}&path=${encodeURIComponent(path)}`

/** 目录一层列表（目录优先按名称排序；超 1000 条截断置 truncated） */
export function listNodeFiles(id: number, root: string, path: string): Promise<NodeFileList> {
  return api.get<NodeFileList>(`/agent-nodes/${id}/files/list?${fileQs(root, path)}`)
}

/** 文本读取（≤512KB 且非二进制；二进制/超限 409 引导下载） */
export function readNodeFile(id: number, root: string, path: string): Promise<NodeFileContent> {
  return api.get<NodeFileContent>(`/agent-nodes/${id}/files/read?${fileQs(root, path)}`)
}

/** UTF-8 文本保存（≤512KB，runner 侧原子写） */
export function writeNodeFile(id: number, root: string, path: string, content: string): Promise<void> {
  return api.put(`/agent-nodes/${id}/files/content`, { root, path, content })
}

/** 同目录改名（newName 不得含 / \ :，目标已存在拒绝） */
export function renameNodeFile(id: number, root: string, path: string, newName: string): Promise<void> {
  return api.post(`/agent-nodes/${id}/files/rename`, { root, path, newName })
}

/** 删除文件/空目录；非空目录须 recursive=true */
export function deleteNodeFile(id: number, root: string, path: string, recursive: boolean): Promise<void> {
  return api.post(`/agent-nodes/${id}/files/delete`, { root, path, recursive })
}

/** 上传（≤100MB，经服务端中转 + runner 拉取落位；带进度） */
export function uploadNodeFile(
  id: number,
  root: string,
  path: string,
  file: File,
  onProgress?: (percent: number) => void,
): Promise<void> {
  const form = new FormData()
  form.append('file', file)
  return api.uploadWithProgress(`/agent-nodes/${id}/files/upload?${fileQs(root, path)}`, form, onProgress)
}

/** 拉取文件二进制（≤100MB；api client 只解 JSON，二进制走原生 fetch） */
export async function fetchNodeFileBlob(id: number, root: string, path: string): Promise<Blob> {
  const res = await fetch(`/api/agent-nodes/${id}/files/download?${fileQs(root, path)}`, {
    headers: { Authorization: `Bearer ${getAccessToken() ?? ''}` },
  })
  if (!res.ok) {
    const text = await res.text().catch(() => '')
    const { parseApiError } = await import('../../shared/api/error')
    throw parseApiError(res.status, text)
  }
  return res.blob()
}

/** 下载（照 downloadRunnerPackage 先例：blob → a[download]） */
export async function downloadNodeFile(id: number, root: string, path: string, name: string): Promise<void> {
  const blob = await fetchNodeFileBlob(id, root, path)
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = name
  a.click()
  URL.revokeObjectURL(a.href)
}

// ---------------- CAP-70 出口规则（全端点仅 ADMIN；未命中规则 = 直连零变化） ----------------

export function listEgressRules(): Promise<EgressRule[]> {
  return api.get<EgressRule[]>('/egress-rules')
}

/** 各节点隧道在线徽标数据（协议版本/隧道状态，规则表行内徽标与保存警告共用） */
export function listEgressTunnelStatus(): Promise<EgressTunnelStatus[]> {
  return api.get<EgressTunnelStatus[]>('/egress-rules/status')
}

export function createEgressRule(body: EgressRuleBody): Promise<EgressRule> {
  return api.post<EgressRule>('/egress-rules', body)
}

export function updateEgressRule(id: number, body: EgressRuleBody): Promise<EgressRule> {
  return api.put<EgressRule>(`/egress-rules/${id}`, body)
}

export function deleteEgressRule(id: number): Promise<void> {
  return api.del(`/egress-rules/${id}`)
}
