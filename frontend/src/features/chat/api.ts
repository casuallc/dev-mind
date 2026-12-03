// 通用问答（CAP-30）REST 封装，对应后端 /api/chats
import { api } from '../../shared/api/client'
import type { ChatEvent, ChatImageAttachment } from '../../shared/chat/types'
import type { ChatExecutor, ChatPage, ChatSummary } from './types'

export interface CreateChatPayload {
  /** 首条提问（即开场消息，发送即创建问答） */
  message: string
  model?: string
  permissionMode?: string
  /** 显式执行节点 id；留空 = 场景预设 / 平台默认节点，皆无命中创建失败（CAP-34 起无本机回落） */
  agentNodeId?: string
  /** CAP-33 FR-05：场景 code；骨架渲染为开场 prompt，绑定资产注入沙箱 */
  scenarioCode?: string
  /** CAP-49：执行体；缺省 = AGENT（runner 上的 claude CLI） */
  executor?: ChatExecutor
  /** CAP-49：MODEL 时钉住的对话端点 id；缺省走平台默认 CHAT 端点，都没有则创建失败 */
  modelEndpointId?: number
  /** CAP-32 FR-10：首条消息携带的图片附件（仅 AGENT 执行体；MODEL 传入后端 400） */
  images?: ChatImageAttachment[]
}

export const createChat = (p: CreateChatPayload) => api.post<ChatSummary>('/chats', p)

// REQ-23：服务端分页（limit 默认 10 / offset）+ 状态/关键词过滤服务端化（窗口化后客户端再滤会漏数据）；
// 响应 {items, hasMore}：items = 当前用户全部活跃问答 + 最近一页终态（id 不重复），hasMore = 终态还有更早数据
export const listChats = (status?: string, keyword?: string, limit?: number, offset?: number) => {
  const params = new URLSearchParams()
  if (status && status !== 'ALL') params.set('status', status)
  if (keyword) params.set('keyword', keyword)
  if (limit != null) params.set('limit', String(limit))
  if (offset != null && offset > 0) params.set('offset', String(offset))
  const q = params.toString()
  return api.get<ChatPage>(`/chats${q ? `?${q}` : ''}`)
}

export const getChat = (id: string) => api.get<ChatSummary>(`/chats/${id}`)

/** 单条事件全文：payloadMax 预览截断后的补取通道（展开工具卡片时按 seq 拉） */
export const chatEvent = (id: string, seq: number) =>
  api.get<ChatEvent>(`/chats/${id}/events/${seq}`)

export const suspendChat = (id: string) => api.post<ChatSummary>(`/chats/${id}/suspend`)

export const resumeChat = (id: string) => api.post<ChatSummary>(`/chats/${id}/resume`)

export const killChat = (id: string) => api.post<ChatSummary>(`/chats/${id}/kill`)

export const finishChat = (id: string) => api.post<void>(`/chats/${id}/finish`)

export const deleteChat = (id: string) => api.del<void>(`/chats/${id}`)
