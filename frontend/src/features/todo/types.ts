// CAP-124 个人待办
export type TodoStatus = 'TODO' | 'DOING' | 'DONE' | 'DROPPED'
export type TodoPriority = 'HIGH' | 'MEDIUM' | 'LOW'

export interface TodoItem {
  id: number
  title: string
  contentMd?: string | null
  status: TodoStatus
  priority: TodoPriority
  tags: string[]
  dueDate?: string | null
  progress?: number | null
  createdAt: string
  updatedAt: string
}

export interface TodoChecklistItem {
  id: number
  todoId: number
  content: string
  done: boolean
  sortNo: number
  createdAt: string
}

export interface TodoProgressNote {
  id: number
  todoId: number
  contentMd: string
  createdAt: string
}

export interface TodoDetail {
  item: TodoItem
  checklist: TodoChecklistItem[]
  notes: TodoProgressNote[]
}

export interface TodoPage {
  items: TodoItem[]
  total: number
  page: number
  size: number
}

export interface TodoPayload {
  title: string
  contentMd?: string
  status?: TodoStatus
  priority?: TodoPriority
  tags?: string[]
  dueDate?: string
  progress?: number
}

export const TODO_STATUSES: Record<TodoStatus, { label: string; color: string }> = {
  TODO: { label: '未开始', color: 'default' },
  DOING: { label: '进行中', color: 'processing' },
  DONE: { label: '已完成', color: 'success' },
  DROPPED: { label: '已放弃', color: 'default' },
}

export const TODO_PRIORITIES: Record<TodoPriority, { label: string; color: string }> = {
  HIGH: { label: '高', color: 'red' },
  MEDIUM: { label: '中', color: 'blue' },
  LOW: { label: '低', color: 'default' },
}
