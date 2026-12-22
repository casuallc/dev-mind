// CAP-124 个人待办 API
import { api } from '../../shared/api/client'
import type {
  TodoChecklistItem,
  TodoDetail,
  TodoItem,
  TodoPage,
  TodoPayload,
  TodoProgressNote,
} from './types'

export interface TodoListQuery {
  status?: string
  priority?: string
  tag?: string
  keyword?: string
  page?: number
  size?: number
}

/** 分页列表（服务端分页，size ≤200；默认排序：未完成优先 → 到期日 → 优先级 → 更新时间） */
export const listTodos = (q: TodoListQuery = {}) => {
  const params = new URLSearchParams()
  if (q.status) params.set('status', q.status)
  if (q.priority) params.set('priority', q.priority)
  if (q.tag) params.set('tag', q.tag)
  if (q.keyword) params.set('keyword', q.keyword)
  params.set('page', String(q.page ?? 0))
  params.set('size', String(q.size ?? 20))
  return api.get<TodoPage>(`/todos?${params.toString()}`)
}

export const todoDetail = (id: number) => api.get<TodoDetail>(`/todos/${id}`)
export const createTodo = (body: TodoPayload) => api.post<TodoItem>('/todos', body)
export const updateTodo = (id: number, body: TodoPayload) => api.put<TodoItem>(`/todos/${id}`, body)
export const deleteTodo = (id: number) => api.del(`/todos/${id}`)
/** 本人去重标签集合（筛选下拉数据源） */
export const listTodoTags = () => api.get<string[]>('/todos/tags')

// ---- 子任务（勾选驱动进度推导） ----
export const addChecklistItem = (id: number, content: string) =>
  api.post<TodoChecklistItem>(`/todos/${id}/items`, { content })
export const updateChecklistItem = (id: number, itemId: number, body: { content?: string; done?: boolean }) =>
  api.put<TodoChecklistItem>(`/todos/${id}/items/${itemId}`, body)
export const deleteChecklistItem = (id: number, itemId: number) =>
  api.del(`/todos/${id}/items/${itemId}`)

// ---- 进展记录（追加式，可删） ----
export const addNote = (id: number, contentMd: string) =>
  api.post<TodoProgressNote>(`/todos/${id}/notes`, { contentMd })
export const deleteNote = (id: number, noteId: number) => api.del(`/todos/${id}/notes/${noteId}`)
