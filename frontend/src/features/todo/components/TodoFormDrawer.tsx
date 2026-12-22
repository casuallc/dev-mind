// CAP-124 待办新建/编辑抽屉：成套表单收进 Drawer（布局约定）。
// 有子任务的待办进度由勾选比例推导（服务端口径），Slider 禁用并提示。
import { Button, Drawer, Form, Input, Select, Slider, Space, DatePicker, Typography } from 'antd'
import dayjs, { type Dayjs } from 'dayjs'
import { useEffect } from 'react'
import type { TodoItem, TodoPayload, TodoPriority, TodoStatus } from '../types'
import { TODO_PRIORITIES, TODO_STATUSES } from '../types'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'

interface Props {
  open: boolean
  /** null = 新建 */
  target: TodoItem | null
  /** 有子任务时进度由勾选推导，禁用手填 */
  hasChecklist: boolean
  saving: boolean
  onCancel: () => void
  onSave: (payload: TodoPayload) => void
}

const STATUS_OPTIONS = (Object.keys(TODO_STATUSES) as TodoStatus[]).map((s) => ({
  value: s,
  label: TODO_STATUSES[s].label,
}))
const PRIORITY_OPTIONS = (Object.keys(TODO_PRIORITIES) as TodoPriority[]).map((p) => ({
  value: p,
  label: TODO_PRIORITIES[p].label,
}))

export default function TodoFormDrawer({ open, target, hasChecklist, saving, onCancel, onSave }: Props) {
  const [form] = Form.useForm()

  useEffect(() => {
    if (!open) return
    if (target) {
      form.setFieldsValue({
        title: target.title,
        contentMd: target.contentMd || '',
        status: target.status,
        priority: target.priority,
        tags: target.tags,
        dueDate: target.dueDate ? dayjs(target.dueDate) : undefined,
        progress: target.progress ?? 0,
      })
    } else {
      form.setFieldsValue({
        title: '',
        contentMd: '',
        status: 'TODO',
        priority: 'MEDIUM',
        tags: [],
        dueDate: undefined,
        progress: 0,
      })
    }
  }, [open, target, form])

  const submit = async () => {
    const v = await form.validateFields()
    onSave({
      title: (v.title as string).trim(),
      contentMd: v.contentMd || undefined,
      status: v.status,
      priority: v.priority,
      tags: (v.tags as string[] | undefined) ?? [],
      dueDate: v.dueDate ? (v.dueDate as Dayjs).format('YYYY-MM-DD') : undefined,
      progress: hasChecklist ? undefined : (v.progress as number | undefined),
    })
  }

  return (
    <Drawer
      title={target ? '编辑待办' : '新建待办'}
      open={open}
      onClose={onCancel}
      width={DRAWER_DEFAULT}
      destroyOnHidden
      footer={
        <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
          <Button onClick={onCancel}>取消</Button>
          <Button type="primary" loading={saving} onClick={submit}>
            保存
          </Button>
        </Space>
      }
    >
      <Form form={form} layout="vertical">
        <Form.Item
          name="title"
          label="标题"
          rules={[
            { required: true, message: '请输入标题' },
            { max: 256, message: '标题最长 256 字符' },
          ]}
        >
          <Input placeholder="要做什么" maxLength={256} />
        </Form.Item>
        <Form.Item name="contentMd" label="详情（Markdown）">
          <Input.TextArea rows={8} placeholder="背景、链接、验收口径……支持 Markdown" />
        </Form.Item>
        <Space size={16} wrap style={{ display: 'flex' }}>
          <Form.Item name="status" label="状态" rules={[{ required: true }]} style={{ minWidth: 160 }}>
            <Select options={STATUS_OPTIONS} />
          </Form.Item>
          <Form.Item name="priority" label="优先级" rules={[{ required: true }]} style={{ minWidth: 160 }}>
            <Select options={PRIORITY_OPTIONS} />
          </Form.Item>
          <Form.Item name="dueDate" label="截止日期" style={{ minWidth: 180 }}>
            <DatePicker allowClear />
          </Form.Item>
        </Space>
        <Form.Item name="tags" label="标签（最多 8 个，单个 ≤32 字符）">
          <Select mode="tags" placeholder="回车添加，服务端统一小写去重" maxCount={8} open={false} />
        </Form.Item>
        <Form.Item
          name="progress"
          label="进度"
          extra={
            hasChecklist ? (
              <Typography.Text type="secondary">由子任务勾选推导</Typography.Text>
            ) : undefined
          }
        >
          <Slider min={0} max={100} step={5} disabled={hasChecklist} />
        </Form.Item>
      </Form>
    </Drawer>
  )
}
