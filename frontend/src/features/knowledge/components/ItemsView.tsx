// CAP-119 FR-05 知识审核与发布视图：条目列表（状态/领域/类型过滤）+ 详情（证据/适用性/关系/授权）
// + 新建/编辑草稿。新建草稿入口由页面 extra 通过 ref 触发，保存成功后自动打开条目详情。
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
  Select,
  Space,
  Tag,
  Typography,
} from 'antd'
import type { ColumnsType } from 'antd/es/table'
import FitTable from '../../../shared/components/FitTable'
import { fmtTime } from '../../../shared/utils/format'
import { showError } from '../../../shared/utils/showError'
import { getClassifications, listItems } from '../api'
import type {
  Classifications,
  ItemRevisionView,
  ItemView,
} from '../types'
import { ITEM_STATUS_OPTIONS } from '../types'
import { ItemStatusTag, SensitivityTag } from './labels'
import ItemDetailDrawer from './ItemDetailDrawer'
import ItemEditorDrawer from './ItemEditorDrawer'

export interface ItemsViewHandle {
  reload: () => void
  /** 打开新建知识草稿编辑器（页面 extra「新建知识草稿」调用） */
  create: () => void
  /** 打开指定条目详情（对话转草稿保存成功后自动打开） */
  openItem: (id: string) => void
}

export default function ItemsView({ ref }: { ref?: Ref<ItemsViewHandle> }) {
  const [rows, setRows] = useState<ItemView[]>([])
  const [loading, setLoading] = useState(false)
  const [status, setStatus] = useState<string | undefined>()
  const [domain, setDomain] = useState<string | undefined>()
  const [contentType, setContentType] = useState<string | undefined>()
  const [classifications, setClassifications] = useState<Classifications>({
    businessDomains: [],
    contentTypes: [],
  })

  const [detailOpen, setDetailOpen] = useState(false)
  const [detailItemId, setDetailItemId] = useState<string | null>(null)
  const [detailKey, setDetailKey] = useState(0)

  const [editorOpen, setEditorOpen] = useState(false)
  const [editing, setEditing] = useState<ItemRevisionView | null>(null)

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

  const openDetail = useCallback((id: string) => {
    setDetailItemId(id)
    setDetailOpen(true)
  }, [])

  useImperativeHandle(ref, () => ({
    reload: load,
    create: () => { setEditing(null); setEditorOpen(true) },
    openItem: (id) => { setDetailItemId(id); setDetailKey((k) => k + 1); setDetailOpen(true) },
  }), [load])

  const onSaved = (rev: ItemRevisionView | null) => {
    load()
    if (rev) {
      setDetailItemId(rev.itemId)
      setDetailKey((k) => k + 1)
      setDetailOpen(true)
    }
  }

  const columns: ColumnsType<ItemView> = [
    {
      title: '标题',
      dataIndex: 'title',
      render: (v: string) => (
        <Typography.Text ellipsis={{ tooltip: v }} style={{ maxWidth: 360 }}>
          {v}
        </Typography.Text>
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
      width: 90,
      render: (_, r) => (
        <Button type="link" style={{ padding: 0 }} onClick={() => openDetail(r.id)}>
          详情
        </Button>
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

      <ItemDetailDrawer
        key={detailKey}
        itemId={detailItemId}
        open={detailOpen}
        onClose={() => setDetailOpen(false)}
        onEditDraft={(rev) => {
          setEditing(rev)
          setEditorOpen(true)
        }}
        onChanged={load}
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
