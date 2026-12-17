// CAP-119 FR-05 知识审核与发布视图：条目列表（状态/领域/类型过滤）+ 新建/编辑草稿。
// 详情为二级页面（点标题或操作列「详情」进入，对齐资料详情交互）；操作列收纳高频动作：
// 编辑草稿 / 提交审核 / 新建修订；低频动作（发布/退回/归档、关系、结论授权）在详情页。
import {
  useCallback,
  useEffect,
  useImperativeHandle,
  useState,
  type Ref,
} from 'react'
import {
  Button,
  Empty,
  Modal,
  Select,
  Space,
  Tag,
  Typography,
  message,
} from 'antd'
import type { ColumnsType } from 'antd/es/table'
import { useNavigate } from 'react-router-dom'
import FitTable from '../../../shared/components/FitTable'
import { fmtTime } from '../../../shared/utils/format'
import { showError } from '../../../shared/utils/showError'
import { usePermissions } from '../../auth/usePermissions'
import { getClassifications, deleteItem, getItem, listItems, newItemDraft, submitItem } from '../api'
import type {
  Classifications,
  ItemDetail,
  ItemRevisionView,
  ItemView,
} from '../types'
import { ITEM_STATUS_OPTIONS } from '../types'
import { ItemStatusTag, SensitivityTag } from './labels'
import ItemEditorDrawer from './ItemEditorDrawer'

export interface ItemsViewHandle {
  reload: () => void
  /** 打开新建知识草稿编辑器（页面 extra「新建知识草稿」调用） */
  create: () => void
  /** 跳转指定条目详情页（对话转草稿保存成功后自动打开） */
  openItem: (id: string) => void
}

export default function ItemsView({ ref }: { ref?: Ref<ItemsViewHandle> }) {
  const { canAction } = usePermissions()
  const canReview = canAction('admin.knowledge.action.review')

  const [rows, setRows] = useState<ItemView[]>([])
  const [loading, setLoading] = useState(false)
  const [status, setStatus] = useState<string | undefined>()
  const [domain, setDomain] = useState<string | undefined>()
  const [contentType, setContentType] = useState<string | undefined>()
  const [classifications, setClassifications] = useState<Classifications>({
    businessDomains: [],
    contentTypes: [],
  })

  const [editorOpen, setEditorOpen] = useState(false)
  const [editing, setEditing] = useState<ItemRevisionView | null>(null)
  const [rowBusyId, setRowBusyId] = useState<string | null>(null)

  const load = useCallback(() => {
    setLoading(true)
    listItems({ status, domain, contentType, size: 200 })
      .then(setRows)
      .catch((e) => showError(e, '加载知识条目失败'))
      .finally(() => setLoading(false))
  }, [status, domain, contentType])

  useEffect(load, [load])

  useEffect(() => {
    getClassifications()
      .then(setClassifications)
      .catch(() => undefined)
  }, [])

  const navigate = useNavigate()
  const openItem = useCallback(
    (id: string) => navigate(`/admin/knowledge/items/${encodeURIComponent(id)}`),
    [navigate],
  )

  useImperativeHandle(ref, () => ({
    reload: load,
    create: () => { setEditing(null); setEditorOpen(true) },
    openItem,
  }), [load, openItem])

  /** 行内动作需条目详情（列表行不含修订），先取详情再执行。 */
  const withItemDetail = async (row: ItemView, act: (detail: ItemDetail) => Promise<void> | void) => {
    setRowBusyId(row.id)
    try {
      const d = await getItem(row.id)
      await act(d)
    } catch (e) {
      showError(e, '操作失败')
    } finally {
      setRowBusyId(null)
    }
  }

  const findDraft = (d: ItemDetail) => d.revisions.find((r) => r.status === 'DRAFT') ?? null

  const onEditRow = (row: ItemView) =>
    void withItemDetail(row, (d) => {
      const draft = findDraft(d)
      if (!draft) {
        message.warning('该条目暂无草稿修订')
        return
      }
      setEditing(draft)
      setEditorOpen(true)
    })

  const onSubmitRow = (row: ItemView) =>
    void withItemDetail(row, async (d) => {
      const draft = findDraft(d)
      if (!draft) {
        message.warning('该条目暂无草稿修订')
        return
      }
      await submitItem(draft.id)
      message.success('已提交审核')
      load()
    })

  const onNewDraftRow = (row: ItemView) =>
    void withItemDetail(row, async (d) => {
      const latest = d.revisions[0]
      if (!latest) {
        message.warning('该条目暂无修订')
        return
      }
      const r = await newItemDraft(latest.id)
      message.success(`已创建第 ${r.revisionNo} 版草稿`)
      load()
    })

  const onSaved = (rev: ItemRevisionView | null) => {
    load()
    if (rev) openItem(rev.itemId)
  }

  /** FR-22 条目删除：仅草稿条目可删（无已发布/待审核修订），级联修订挂接与关系，后端 409 原样透出。 */
  const onDeleteRow = (row: ItemView) => {
    Modal.confirm({
      centered: true,
      title: '删除知识条目？',
      content: `将删除条目「${row.title}」及其全部草稿修订的分类、适用性、证据、结论授权与关系，不可恢复。`,
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteItem(row.id)
          message.success('已删除')
          load()
        } catch (e) {
          showError(e, '删除失败')
        }
      },
    })
  }

  const columns: ColumnsType<ItemView> = [
    {
      title: '标题',
      dataIndex: 'title',
      render: (v: string, r) => (
        <Typography.Link onClick={() => openItem(r.id)}>
          <Typography.Text ellipsis={{ tooltip: v }} style={{ maxWidth: 360 }}>
            {v}
          </Typography.Text>
        </Typography.Link>
      ),
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 100,
      render: (v: string) => <ItemStatusTag value={v} />,
    },
    {
      title: '主领域 / 主类型',
      key: 'class',
      width: 200,
      render: (_, r) => (
        <Space size={[4, 4]} wrap>
          {r.primaryBusinessDomain ? <Tag color="blue">{r.primaryBusinessDomain}</Tag> : <Tag>待确认</Tag>}
          {r.primaryContentType ? <Tag>{r.primaryContentType}</Tag> : <Tag>待确认</Tag>}
        </Space>
      ),
    },
    {
      title: '敏感级',
      dataIndex: 'sensitivity',
      width: 100,
      render: (v: string) => <SensitivityTag value={v} />,
    },
    { title: '版本', dataIndex: 'latestRevisionNo', width: 80, render: (n: number) => `第 ${n} 版` },
    {
      title: '标记',
      key: 'marks',
      width: 150,
      render: (_, r) => (
        <Space size={[4, 4]} wrap>
          {r.needsVerification && <Tag color="orange">待核实</Tag>}
          {r.evidenceStale && <Tag color="red">证据失效</Tag>}
          {!r.needsVerification && !r.evidenceStale && <Typography.Text type="secondary">—</Typography.Text>}
        </Space>
      ),
    },
    { title: '创建人', dataIndex: 'createdBy', width: 120 },
    { title: '更新时间', dataIndex: 'updatedAt', width: 170, render: (v: string) => fmtTime(v) },
    {
      title: '操作',
      key: 'op',
      width: 240,
      render: (_, r) => (
        <Space size={8}>
          <Button type="link" style={{ padding: 0 }} onClick={() => openItem(r.id)}>
            详情
          </Button>
          {r.status === 'DRAFT' && (
            <Button
              type="link"
              style={{ padding: 0 }}
              loading={rowBusyId === r.id}
              onClick={() => onEditRow(r)}
            >
              编辑
            </Button>
          )}
          {r.status === 'DRAFT' && canReview && (
            <Button
              type="link"
              style={{ padding: 0 }}
              loading={rowBusyId === r.id}
              onClick={() => onSubmitRow(r)}
            >
              提交审核
            </Button>
          )}
          {r.status !== 'DRAFT' && (
            <Button
              type="link"
              style={{ padding: 0 }}
              loading={rowBusyId === r.id}
              onClick={() => onNewDraftRow(r)}
            >
              新建修订
            </Button>
          )}
          {r.status === 'DRAFT' && canReview && (
            <Button
              type="link"
              danger
              style={{ padding: 0 }}
              onClick={() => onDeleteRow(r)}
            >
              删除
            </Button>
          )}
        </Space>
      ),
    },
  ]

  return (
    <div style={{ display: 'flex', flexDirection: 'column', flex: 1, minHeight: 0 }}>
      <Typography.Paragraph type="secondary" style={{ marginBottom: 8 }}>
        知识草稿 → 提交审核 → 发布：发布前必须绑定原文证据、确认主领域与主类型；操作指南/参数/故障类须声明适用版本。
        发布后证据与原文位置仍按来源资料权限实时鉴权，结论可按需授权。
      </Typography.Paragraph>
      <div style={{ display: 'flex', gap: 8, marginBottom: 12, flexWrap: 'wrap' }}>
        <Select
          allowClear
          placeholder="全部状态"
          style={{ width: 140 }}
          value={status}
          onChange={setStatus}
          options={ITEM_STATUS_OPTIONS}
        />
        <Select
          allowClear
          showSearch
          optionFilterProp="label"
          placeholder="全部业务领域"
          style={{ width: 180 }}
          value={domain}
          onChange={setDomain}
          options={classifications.businessDomains.map((c) => ({ value: c.code, label: c.name }))}
        />
        <Select
          allowClear
          showSearch
          optionFilterProp="label"
          placeholder="全部内容类型"
          style={{ width: 180 }}
          value={contentType}
          onChange={setContentType}
          options={classifications.contentTypes.map((c) => ({ value: c.code, label: c.name }))}
        />
      </div>
      <FitTable<ItemView>
        rowKey="id"
        loading={loading}
        columns={columns}
        dataSource={rows}
        pagination={{ defaultPageSize: 10, showSizeChanger: true, showTotal: (t) => `共 ${t} 条` }}
        locale={{
          emptyText: (
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description="尚无知识条目；点右上角「新建知识草稿」从已读资料提炼结论"
            />
          ),
        }}
      />

      <ItemEditorDrawer
        open={editorOpen}
        revision={editing}
        onClose={() => setEditorOpen(false)}
        onSaved={onSaved}
      />
    </div>
  )
}
