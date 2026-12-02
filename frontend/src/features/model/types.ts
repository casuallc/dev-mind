// CAP-48 模型接入（通用对话 / CAP-55 决策端点）类型；CAP-116 起 EMBEDDING 已随知识库去向量化下线（存量记录标「已停用」）

/** 端点类型：CHAT（通用对话）| DECISION（决策引擎，laya 边车）；EMBEDDING 已下线（仅存量记录）、RERANK 服务端预留，传值 400 */
export type ModelEndpointKind = 'EMBEDDING' | 'CHAT' | 'DECISION' | 'RERANK'

/** 提供方：openai-compatible（/chat/completions）| laya（DECISION，laya 决策边车）| mock（假应答，测试用） */
export type ModelEndpointProvider = 'openai-compatible' | 'laya' | 'mock'

/** 端点视图：永不含凭据（仅 hasApiKey） */
export interface ModelEndpoint {
  id: number
  kind: ModelEndpointKind
  name: string
  provider: ModelEndpointProvider
  baseUrl?: string | null
  /** 对话端点是模型名；DECISION 端点是 laya 的 checkpoint 别名（可空 = 由边车自动路由） */
  model?: string | null
  hasApiKey: boolean
  /** 历史向量维度（CAP-116 起停写，仅存量 EMBEDDING 记录可能带历史值） */
  dimensions?: number | null
  timeoutSeconds: number
  /** 单批条数（仅存量 EMBEDDING 记录有意义；其余类型保留默认值但不使用） */
  batchSize: number
  /** 检索条数覆盖（仅存量 EMBEDDING 记录有意义） */
  topK?: number | null
  /** 余弦阈值覆盖（仅存量 EMBEDDING 记录有意义） */
  threshold?: number | null
  status: 'active' | 'disabled'
  /** 平台默认：同类型内唯一（对话/决策两种默认互不影响） */
  isDefault: boolean
  lastTestAt?: string | null
  /** null = 从未测试 */
  lastTestOk?: boolean | null
  lastTestMessage?: string | null
  createdAt: string
  updatedAt: string
}

/** 创建/更新请求；更新时 apiKey 留空 = 保持不变 */
export interface ModelEndpointInput {
  kind?: ModelEndpointKind
  name?: string
  provider?: ModelEndpointProvider
  baseUrl?: string
  apiKey?: string
  model?: string
  timeoutSeconds?: number
  batchSize?: number
  topK?: number | null
  threshold?: number | null
  status?: 'active' | 'disabled'
}

/** 连接测试结果：对话/决策端点的往返摘要在 message（决策端点 = 常驻 checkpoint 清单 + 样例题答案 + routing.reason） */
export interface EndpointTestResult {
  ok: boolean
  latencyMs: number
  model?: string | null
  message: string
}
