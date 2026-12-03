// CAP-117 知识库·关联关系视图：全量关系列表 + 提案抽屉（全员可提案）+ 确认/驳回。
import { useCallback, useEffect, useState } from 'react'
import {
  Button,
  Drawer,
  Form,
  Input,
  message,
  Select,
  Space,
  Tag,
  Typography,
} from 'antd'
import {
  LinkOutlined,
  PlusOutlined,
  ReloadOutlined,
} from '@ant-design/icons'
import type { ColumnsType } from 'antd/es/table'
import { usePermissions } from '../../auth/usePermissions'
import {
  confirmRelation,
  listDocuments,
  listRelations,
  proposeRelation,
  rejectRelation,
} from '../api'
import type { DocumentView, RelationView } from '../types'
import {
  RELATION_STATUS_COLOR,
  RELATION_STATUS_LABEL,
  RELATION_TYPE_LABEL,
} from '../types'
import { fmtTime } from '../../../shared/utils/format'
import FitTable from '../../../shared/components/FitTable'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'
import type { ViewHandle } from './documentsView'

interface ProposeFormValues {
  sourceDocumentId: number
  targetDocumentId: number
  relationType: string
  note?: string
}

/** 提案关系抽屉：源/目标文档下拉（检索服务端列表）+ 关系类型 + 备注。 */
function RelationProposeDrawer({
  open,
  onClose,
  onProposed,
}: {
  open: boolean
  onClose: () => void
  onProposed: () => void
}) {
  const [form] = Form.useForm<ProposeFormValues>()
  const [docs, setDocs] = useState<DocumentView[]>([])
  const [submitting, setSubmitting] = useState(false)

  useEffect(() => {
    if (!open) return
    listDocuments({ page: 0, size: 200 })
      .then((p) => setDocs(p.content))
      .catch(() => setDocs([]))
  }, [open])

  const options = docs.map((d) => ({ value: d.id, label: d.title }))

  const onSubmit = async () => {
    const v = await form.validateFields()
    setSubmitting(true)
    try {
      await proposeRelation({
        sourceDocumentId: v.sourceDocumentId,
        targetDocumentId: v.targetDocumentId,
        relationType: v.relationType,
        note: v.note?.trim() || undefined,
      })
      message.success('关系提案已提交，待管理员确认')
      form.resetFields()
      onProposed()
      onClose()
    } catch (e) {
      showError(e, '提案失败')
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <Drawer
      title="提案关联关系"
      open={open}
      onClose={onClose}
      width={DRAWER_DEFAULT}
      destroyOnHidden
      footer={
        <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
          <Button onClick={onClose}>取消</Button>
          <Button type="primary" loading={submitting} onClick={onSubmit}>提交提案</Button>
        </Space>
      }
    >
      <Typography.Paragraph type="secondary">
        「取代」关系确认后，目标文档质量状态自动标记为已过时；「依赖/冲突」用于分析知识间的约束。
      </Typography.Paragraph>
      <Form form={form} layout="vertical">
        <Form.Item
          name="sourceDocumentId"
          label="源文档"
          rules={[{ required: true, message: '请选择源文档' }]}
        >
          <Select showSearch optionFilterProp="label" placeholder="选择源文档" options={options} />
        </Form.Item>
        <Form.Item
          name="relationType"
          label="关系类型"
          rules={[{ required: true, message: '请选择关系类型' }]}
        >
          <Select
            options={Object.entries(RELATION_TYPE_LABEL).map(([value, label]) => ({ value, label }))}
          />
        </Form.Item>
        <Form.Item
          name="targetDocumentId"
          label="目标文档"
          rules={[{ required: true, message: '请选择目标文档' }]}
        >
          <Select showSearch optionFilterProp="label" placeholder="选择目标文档" options={options} />
        </Form.Item>
        <Form.Item name="note" label="备注">
          <Input maxLength={512} placeholder="可选，说明提案理由" />
        </Form.Item>
      </Form>
    </Drawer>
  )
}

/** 关联关系视图 hook。 */
export function useRelationsView(active: boolean): ViewHandle {
  const { canAction } = usePermissions()
  const canManage = canAction('admin.knowledge.action.manage-relation')
  const [rows, setRows] = useState<RelationView[]>([])
  const [loading, setLoading] = useState(false)
  const [statusFilter, setStatusFilter] = useState<string>('')
  const [proposeOpen, setProposeOpen] = useState(false)

  const load = useCallback(async () => {
    setLoading(true)
    try {
      setRows(await listRelations())
    } catch (e) {
      showError(e, '加载关联关系失败')
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    if (active) load()
  }, [active, load])

  const filtered = statusFilter ? rows.filter((r) => r.status === statusFilter) : rows

  const doRelation = async (id: number, action: 'confirm' | 'reject') => {
    try {
      await (action === 'confirm' ? confirmRelation(id) : rejectRelation(id))
      message.success(action === 'confirm' ? '关系已确认' : '关系已驳回')
      load()
    } catch (e) {
      showError(e, '操作失败')
    }
  }

  const columns: ColumnsType<RelationView> = [
    { title: '源文档', dataIndex: 'sourceDocumentTitle', render: (t, r) => t ?? `#${r.sourceDocumentId}` },
    {
      title: '关系', dataIndex: 'relationType', width: 90,
      render: (v: string) => <Tag icon={<LinkOutlined />}>{RELATION_TYPE_LABEL[v] ?? v}</Tag>,
    },
    { title: '目标文档', dataIndex: 'targetDocumentTitle', render: (t, r) => t ?? `#${r.targetDocumentId}` },
    {
      title: '状态', dataIndex: 'status', width: 96,
      render: (v: string) => <Tag color={RELATION_STATUS_COLOR[v]}>{RELATION_STATUS_LABEL[v] ?? v}</Tag>,
    },
    { title: '提案人', dataIndex: 'proposedBy', width: 110 },
    { title: '提案时间', dataIndex: 'proposedAt', width: 170, render: (v) => fmtTime(v) },
    { title: '备注', dataIndex: 'note' },
    {
      title: '操作', width: 170,
      render: (_: unknown, r: RelationView) =>
        canManage && r.status === 'PROPOSED' ? (
          <Space>
            <Button type="primary" onClick={() => doRelation(r.id, 'confirm')}>确认</Button>
            <Button onClick={() => doRelation(r.id, 'reject')}>驳回</Button>
          </Space>
        ) : null,
    },
  ]

  return {
    extra: (
      <Space wrap>
        <Select
          allowClear
          placeholder="状态"
          style={{ width: 120 }}
          value={statusFilter || undefined}
          onChange={(v) => setStatusFilter(v ?? '')}
          options={Object.entries(RELATION_STATUS_LABEL).map(([value, label]) => ({ value, label }))}
        />
        <Button icon={<ReloadOutlined />} onClick={load}>刷新</Button>
        <Button type="primary" icon={<PlusOutlined />} onClick={() => setProposeOpen(true)}>
          提案关系
        </Button>
      </Space>
    ),
    body: (
      <>
        <Typography.Paragraph type="secondary" style={{ marginBottom: 12 }}>
          文档间关联关系（补充/取代/并行/依赖/冲突）：全员可提案，管理员确认后生效；
          「取代」确认时目标文档自动标记已过时。
        </Typography.Paragraph>
        <FitTable
          rowKey="id"
          loading={loading}
          columns={columns}
          dataSource={filtered}
          pagination={false}
          locale={{ emptyText: '暂无关联关系' }}
        />
        <RelationProposeDrawer
          open={proposeOpen}
          onClose={() => setProposeOpen(false)}
          onProposed={load}
        />
      </>
    ),
  }
}
