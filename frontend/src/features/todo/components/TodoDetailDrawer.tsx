// CAP-124 待办详情抽屉：Markdown 正文、子任务勾选（驱动进度）、进展记录时间线。
import { Button, Checkbox, Drawer, Empty, Input, List, Popconfirm, Progress, Space, Spin, Tag, Timeline, Typography, message } from 'antd'
import { DeleteOutlined, EditOutlined, PlusOutlined } from '@ant-design/icons'
import { useCallback, useEffect, useState } from 'react'
import {
  addChecklistItem,
  addNote,
  deleteChecklistItem,
  deleteNote,
  todoDetail,
  updateChecklistItem,
} from '../api'
import type { TodoDetail } from '../types'
import { TODO_PRIORITIES, TODO_STATUSES } from '../types'
import Markdown from '../../../shared/components/Markdown'
import { fmtTime } from '../../../shared/utils/format'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'

interface Props {
  open: boolean
  todoId: number | null
  canManage: boolean
  onClose: () => void
  /** 任何变更（勾选/增删子任务/记进展）后回调，供列表刷新进度等列 */
  onChanged: () => void
  onEdit: (detail: TodoDetail) => void
}

export default function TodoDetailDrawer({ open, todoId, canManage, onClose, onChanged, onEdit }: Props) {
  const [detail, setDetail] = useState<TodoDetail | null>(null)
  const [loading, setLoading] = useState(false)
  const [newItem, setNewItem] = useState('')
  const [newNote, setNewNote] = useState('')
  const [busy, setBusy] = useState(false)

  const load = useCallback(() => {
    if (todoId == null) return
    setLoading(true)
    todoDetail(todoId)
      .then(setDetail)
      .catch((e) => message.error(e.message || '加载失败'))
      .finally(() => setLoading(false))
  }, [todoId])

  useEffect(() => {
    if (open) load()
    else setDetail(null)
  }, [open, load])

  const mutate = (fn: () => Promise<unknown>) => {
    setBusy(true)
    fn()
      .then(() => {
        load()
        onChanged()
      })
      .catch((e) => message.error(e.message || '操作失败'))
      .finally(() => setBusy(false))
  }

  const item = detail?.item

  return (
    <Drawer
      title={item?.title ?? '待办详情'}
      open={open}
      onClose={onClose}
      width={DRAWER_DEFAULT}
      destroyOnHidden
      extra={
        canManage && detail && (
          <Button icon={<EditOutlined />} onClick={() => onEdit(detail)}>
            编辑
          </Button>
        )
      }
    >
      {loading && !detail ? (
        <Spin />
      ) : !item ? (
        <Empty description="待办不存在或已被删除" />
      ) : (
        <>
          <Space size={8} wrap style={{ marginBottom: 12 }}>
            <Tag color={TODO_STATUSES[item.status]?.color}>{TODO_STATUSES[item.status]?.label ?? item.status}</Tag>
            <Tag color={TODO_PRIORITIES[item.priority]?.color}>
              优先级：{TODO_PRIORITIES[item.priority]?.label ?? item.priority}
            </Tag>
            {item.tags.map((t) => (
              <Tag key={t}>{t}</Tag>
            ))}
            {item.dueDate && <Tag>截止 {item.dueDate}</Tag>}
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              更新于 {fmtTime(item.updatedAt)}
            </Typography.Text>
          </Space>
          <Progress percent={item.progress ?? 0} size="small" style={{ marginBottom: 16 }} />

          <Typography.Title level={5}>详情</Typography.Title>
          <Markdown content={item.contentMd || ''} emptyText="（无正文）" />

          <Typography.Title level={5} style={{ marginTop: 24 }}>
            子任务（{detail!.checklist.filter((c) => c.done).length}/{detail!.checklist.length}）
          </Typography.Title>
          <List
            size="small"
            dataSource={detail!.checklist}
            locale={{ emptyText: '无子任务：添加后进度按勾选比例自动推导' }}
            renderItem={(c) => (
              <List.Item
                actions={
                  canManage
                    ? [
                        <Popconfirm key="del" title="删除该子任务？" onConfirm={() => mutate(() => deleteChecklistItem(item.id, c.id))}>
                          <Button type="text" size="small" danger icon={<DeleteOutlined />} disabled={busy} />
                        </Popconfirm>,
                      ]
                    : undefined
                }
              >
                <Checkbox
                  checked={c.done}
                  disabled={!canManage || busy}
                  onChange={(e) => mutate(() => updateChecklistItem(item.id, c.id, { done: e.target.checked }))}
                >
                  <Typography.Text delete={c.done}>{c.content}</Typography.Text>
                </Checkbox>
              </List.Item>
            )}
          />
          {canManage && (
            <Space.Compact style={{ width: '100%', marginTop: 8 }}>
              <Input
                placeholder="添加子任务，回车确认"
                value={newItem}
                maxLength={512}
                onChange={(e) => setNewItem(e.target.value)}
                onPressEnter={() => {
                  const v = newItem.trim()
                  if (!v) return
                  setNewItem('')
                  mutate(() => addChecklistItem(item.id, v))
                }}
              />
              <Button
                icon={<PlusOutlined />}
                disabled={busy || !newItem.trim()}
                onClick={() => {
                  const v = newItem.trim()
                  setNewItem('')
                  mutate(() => addChecklistItem(item.id, v))
                }}
              />
            </Space.Compact>
          )}

          <Typography.Title level={5} style={{ marginTop: 24 }}>
            当前进展
          </Typography.Title>
          {detail!.notes.length === 0 ? (
            <Typography.Paragraph type="secondary">还没有进展记录</Typography.Paragraph>
          ) : (
            <Timeline
              style={{ marginTop: 12 }}
              items={detail!.notes.map((n) => ({
                key: n.id,
                children: (
                  <div>
                    <Space size={8} style={{ marginBottom: 4 }}>
                      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                        {fmtTime(n.createdAt)}
                      </Typography.Text>
                      {canManage && (
                        <Popconfirm title="删除该进展记录？" onConfirm={() => mutate(() => deleteNote(item.id, n.id))}>
                          <Button type="text" size="small" danger icon={<DeleteOutlined />} disabled={busy} />
                        </Popconfirm>
                      )}
                    </Space>
                    <Markdown content={n.contentMd} />
                  </div>
                ),
              }))}
            />
          )}
          {canManage && (
            <Space.Compact style={{ width: '100%', marginTop: 8 }}>
              <Input.TextArea
                placeholder="记一笔当前进展（Markdown），Ctrl+Enter 提交"
                value={newNote}
                autoSize={{ minRows: 2, maxRows: 6 }}
                onChange={(e) => setNewNote(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === 'Enter' && (e.ctrlKey || e.metaKey) && newNote.trim()) {
                    const v = newNote.trim()
                    setNewNote('')
                    mutate(() => addNote(item.id, v))
                  }
                }}
              />
              <Button
                type="primary"
                disabled={busy || !newNote.trim()}
                onClick={() => {
                  const v = newNote.trim()
                  setNewNote('')
                  mutate(() => addNote(item.id, v))
                }}
              >
                记录
              </Button>
            </Space.Compact>
          )}
        </>
      )}
    </Drawer>
  )
}
