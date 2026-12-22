// CAP-124 个人待办列表页：Card + Segmented + 筛选行 + FitTable 服务端分页（布局约定）。
import { Button, Card, Input, Popconfirm, Progress, Segmented, Select, Space, Tag, Tooltip, Typography, message } from 'antd'
import { PlusOutlined, ReloadOutlined } from '@ant-design/icons'
import { useCallback, useEffect, useMemo, useState } from 'react'
import dayjs from 'dayjs'
import {
  createTodo,
  deleteTodo,
  listTodos,
  listTodoTags,
  updateTodo,
} from '../api'
import type { TodoDetail, TodoItem, TodoPayload } from '../types'
import { TODO_PRIORITIES, TODO_STATUSES } from '../types'
import TodoFormDrawer from '../components/TodoFormDrawer'
import TodoDetailDrawer from '../components/TodoDetailDrawer'
import FitTable from '../../../shared/components/FitTable'
import { fmtTime } from '../../../shared/utils/format'
import { pageCardBodyFlexStyle, pageCardStyle } from '../../../shared/utils/pageLayout'
import { usePermissions } from '../../auth/usePermissions'

const STATUS_FILTER_OPTIONS = [
  { value: '', label: '全部' },
  { value: 'TODO', label: '未开始' },
  { value: 'DOING', label: '进行中' },
  { value: 'DONE', label: '已完成' },
  { value: 'DROPPED', label: '已放弃' },
]

export default function TodoPage() {
  const { canAction } = usePermissions()
  const canManage = canAction('top.todo.action.manage')

  const [status, setStatus] = useState('')
  const [priority, setPriority] = useState<string | undefined>()
  const [tag, setTag] = useState<string | undefined>()
  const [keyword, setKeyword] = useState('')
  const [page, setPage] = useState(1)
  const [pageSize, setPageSize] = useState(20)
  const [total, setTotal] = useState(0)
  const [items, setItems] = useState<TodoItem[]>([])
  const [tagOptions, setTagOptions] = useState<string[]>([])
  const [loading, setLoading] = useState(false)

  const [formOpen, setFormOpen] = useState(false)
  const [editTarget, setEditTarget] = useState<TodoItem | null>(null)
  const [editHasChecklist, setEditHasChecklist] = useState(false)
  const [saving, setSaving] = useState(false)
  const [detailId, setDetailId] = useState<number | null>(null)

  const load = useCallback(() => {
    setLoading(true)
    listTodos({
      status: status || undefined,
      priority,
      tag,
      keyword: keyword.trim() || undefined,
      page: page - 1,
      size: pageSize,
    })
      .then((p) => {
        setItems(p.items)
        setTotal(p.total)
      })
      .catch((e) => message.error(e.message || '加载失败'))
      .finally(() => setLoading(false))
  }, [status, priority, tag, keyword, page, pageSize])

  useEffect(load, [load])

  const loadTags = useCallback(() => {
    listTodoTags()
      .then(setTagOptions)
      .catch(() => {})
  }, [])
  useEffect(loadTags, [loadTags])

  const refreshAll = () => {
    load()
    loadTags()
  }

  // PUT 为整体替换语义（contentMd/dueDate 缺省即清空），状态快操必须带上完整字段
  const patchStatus = (t: TodoItem, s: 'DONE' | 'DROPPED') => {
    updateTodo(t.id, {
      title: t.title,
      contentMd: t.contentMd ?? undefined,
      status: s,
      priority: t.priority,
      tags: t.tags,
      dueDate: t.dueDate ?? undefined,
      progress: t.progress ?? undefined,
    })
      .then(() => {
        message.success(s === 'DONE' ? '已完成' : '已放弃')
        refreshAll()
      })
      .catch((e) => message.error(e.message || '操作失败'))
  }

  const onSave = (payload: TodoPayload) => {
    setSaving(true)
    const req = editTarget ? updateTodo(editTarget.id, payload) : createTodo(payload)
    req
      .then(() => {
        message.success(editTarget ? '已保存' : '已创建')
        setFormOpen(false)
        setEditTarget(null)
        refreshAll()
      })
      .catch((e) => message.error(e.message || '保存失败'))
      .finally(() => setSaving(false))
  }

  const unfinished = (t: TodoItem) => t.status === 'TODO' || t.status === 'DOING'

  const columns = useMemo(
    () => [
      {
        title: '标题',
        dataIndex: 'title',
        ellipsis: true,
        render: (v: string, t: TodoItem) => (
          <Typography.Link onClick={() => setDetailId(t.id)}>{v}</Typography.Link>
        ),
      },
      {
        title: '状态',
        dataIndex: 'status',
        width: 90,
        render: (s: TodoItem['status']) => (
          <Tag color={TODO_STATUSES[s]?.color}>{TODO_STATUSES[s]?.label ?? s}</Tag>
        ),
      },
      {
        title: '优先级',
        dataIndex: 'priority',
        width: 80,
        render: (p: TodoItem['priority']) => (
          <Tag color={TODO_PRIORITIES[p]?.color}>{TODO_PRIORITIES[p]?.label ?? p}</Tag>
        ),
      },
      {
        title: '标签',
        dataIndex: 'tags',
        width: 180,
        render: (tags: string[]) =>
          tags.length === 0 ? (
            <Typography.Text type="secondary">—</Typography.Text>
          ) : (
            <Tooltip title={tags.join('、')}>
              <Space size={4} wrap={false}>
                {tags.slice(0, 3).map((t) => (
                  <Tag key={t} style={{ marginInlineEnd: 0 }}>
                    {t}
                  </Tag>
                ))}
                {tags.length > 3 && <Tag style={{ marginInlineEnd: 0 }}>+{tags.length - 3}</Tag>}
              </Space>
            </Tooltip>
          ),
      },
      {
        title: '进度',
        dataIndex: 'progress',
        width: 140,
        render: (v: number | null | undefined) => <Progress percent={v ?? 0} size="small" />,
      },
      {
        title: '截止日期',
        dataIndex: 'dueDate',
        width: 110,
        render: (v: string | null | undefined, t: TodoItem) => {
          if (!v) return <Typography.Text type="secondary">—</Typography.Text>
          const overdue = unfinished(t) && dayjs(v).isBefore(dayjs(), 'day')
          return <Typography.Text type={overdue ? 'danger' : undefined}>{v}</Typography.Text>
        },
      },
      {
        title: '更新时间',
        dataIndex: 'updatedAt',
        width: 160,
        render: (v: string) => fmtTime(v),
      },
      {
        title: '操作',
        key: 'actions',
        width: 150,
        render: (_: unknown, t: TodoItem) =>
          canManage ? (
            <Space size={8}>
              {unfinished(t) && (
                <Typography.Link onClick={() => patchStatus(t, 'DONE')}>完成</Typography.Link>
              )}
              {unfinished(t) && (
                <Typography.Link onClick={() => patchStatus(t, 'DROPPED')}>放弃</Typography.Link>
              )}
              <Popconfirm
                title="删除该待办？"
                description="子任务与进展记录一并删除"
                onConfirm={() =>
                  deleteTodo(t.id)
                    .then(() => {
                      message.success('已删除')
                      refreshAll()
                    })
                    .catch((e) => message.error(e.message || '删除失败'))
                }
              >
                <Typography.Link type="danger">删除</Typography.Link>
              </Popconfirm>
            </Space>
          ) : null,
      },
    ],
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [canManage],
  )

  return (
    <Card
      style={pageCardStyle}
      styles={{ body: pageCardBodyFlexStyle }}
      title={
        <Space size={16}>
          <span>待办</span>
          <Segmented
            size="small"
            options={STATUS_FILTER_OPTIONS}
            value={status}
            onChange={(v) => {
              setStatus(v as string)
              setPage(1)
            }}
          />
        </Space>
      }
      extra={
        <Space>
          <Button icon={<ReloadOutlined />} onClick={refreshAll}>
            刷新
          </Button>
          {canManage && (
            <Button
              type="primary"
              icon={<PlusOutlined />}
              onClick={() => {
                setEditTarget(null)
                setEditHasChecklist(false)
                setFormOpen(true)
              }}
            >
              新建待办
            </Button>
          )}
        </Space>
      }
    >
      <Typography.Paragraph type="secondary">
        个人待办清单：仅自己可见；有子任务的待办进度按勾选比例自动推导，随时记一笔当前进展。
      </Typography.Paragraph>
      <Space size={12} wrap style={{ marginBottom: 12 }}>
        <Select
          allowClear
          showSearch
          placeholder="标签"
          style={{ minWidth: 160 }}
          value={tag}
          options={tagOptions.map((t) => ({ value: t, label: t }))}
          onChange={(v) => {
            setTag(v)
            setPage(1)
          }}
        />
        <Select
          allowClear
          placeholder="优先级"
          style={{ minWidth: 120 }}
          value={priority}
          options={Object.entries(TODO_PRIORITIES).map(([v, m]) => ({ value: v, label: m.label }))}
          onChange={(v) => {
            setPriority(v)
            setPage(1)
          }}
        />
        <Input.Search
          allowClear
          placeholder="搜索标题 / 正文"
          style={{ width: 260 }}
          onSearch={(v) => {
            setKeyword(v)
            setPage(1)
          }}
        />
      </Space>
      <FitTable
        rowKey="id"
        loading={loading}
        dataSource={items}
        pagination={{
          current: page,
          pageSize,
          total,
          showSizeChanger: true,
          pageSizeOptions: [10, 20, 50, 100],
          showTotal: (t) => `共 ${t} 条`,
          onChange: (p, ps) => {
            setPage(ps === pageSize ? p : 1)
            setPageSize(ps)
          },
        }}
        locale={{
          emptyText: canManage
            ? '暂无待办：点右上角「新建待办」记下第一件要做的事'
            : '暂无待办',
        }}
        columns={columns}
      />
      <TodoFormDrawer
        open={formOpen}
        target={editTarget}
        hasChecklist={editHasChecklist}
        saving={saving}
        onCancel={() => {
          setFormOpen(false)
          setEditTarget(null)
        }}
        onSave={onSave}
      />
      <TodoDetailDrawer
        open={detailId != null}
        todoId={detailId}
        canManage={canManage}
        onClose={() => setDetailId(null)}
        onChanged={refreshAll}
        onEdit={(d: TodoDetail) => {
          setEditTarget(d.item)
          setEditHasChecklist(d.checklist.length > 0)
          setDetailId(null)
          setFormOpen(true)
        }}
      />
    </Card>
  )
}
