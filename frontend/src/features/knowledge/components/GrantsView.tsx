// CAP-119 M0 授权管理视图：资料授权入口（维护人/授权管理人）。
// 结论（知识条目修订）授权在条目详情「结论授权」页签内维护，仅 REVIEW/MANAGE 角色可用。
import {
  useCallback,
  useEffect,
  useImperativeHandle,
  useMemo,
  useState,
  type Ref,
} from 'react'
import { Button, Empty, Input, Select, Space, Tag, Typography } from 'antd'
import type { ColumnsType } from 'antd/es/table'
import FitTable from '../../../shared/components/FitTable'
import { fmtTime } from '../../../shared/utils/format'
import { showError } from '../../../shared/utils/showError'
import { usePermissions } from '../../auth/usePermissions'
import { listMaterials } from '../api'
import type { MaterialView } from '../types'
import { ACCESS_MODE_OPTIONS } from '../types'
import { ClassificationTags, SensitivityTag } from './labels'
import MaterialDetailDrawer from './MaterialDetailDrawer'

export interface GrantsViewHandle {
  reload: () => void
}

const ACCESS_LABEL: Record<string, string> = Object.fromEntries(
  ACCESS_MODE_OPTIONS.map((o) => [o.value, o.label.split('（')[0]]),
)

export default function GrantsView({ ref }: { ref?: Ref<GrantsViewHandle> }) {
  const { canAction } = usePermissions()
  const canManageGrant = canAction('admin.knowledge.action.manage-grant')

  const [rows, setRows] = useState<MaterialView[]>([])
  const [loading, setLoading] = useState(false)
  const [status, setStatus] = useState<string | undefined>('ACTIVE')
  const [keyword, setKeyword] = useState('')
  const [materialId, setMaterialId] = useState<string | null>(null)
  const [open, setOpen] = useState(false)

  const load = useCallback(() => {
    setLoading(true)
    listMaterials(status)
      .then(setRows)
      .catch((e) => showError(e, '加载资料失败'))
      .finally(() => setLoading(false))
  }, [status])

  useEffect(load, [load])

  useImperativeHandle(ref, () => ({ reload: load }), [load])

  const filtered = useMemo(() => {
    const kw = keyword.trim().toLowerCase()
    if (!kw) return rows
    return rows.filter(
      (r) => r.title.toLowerCase().includes(kw) || r.sourceRecordId.toLowerCase().includes(kw),
    )
  }, [rows, keyword])

  const columns: ColumnsType<MaterialView> = [
    { title: '资料标题', dataIndex: 'title' },
    { title: '维护人', dataIndex: 'maintainer', width: 130 },
    {
      title: '访问范围',
      dataIndex: 'accessMode',
      width: 120,
      render: (v: string, r) => (
        <Space size={4}>
          <span>{ACCESS_LABEL[v] ?? v}</span>
          {r.projectId && <Tag>{r.projectId}</Tag>}
        </Space>
      ),
    },
    {
      title: '敏感级',
      dataIndex: 'sensitivity',
      width: 110,
      render: (v: string) => <SensitivityTag value={v} />,
    },
    {
      title: '分类',
      key: 'class',
      width: 240,
      render: (_, r) => (
        <Space size={[4, 4]} wrap>
          <ClassificationTags values={r.businessDomains} />
          <ClassificationTags values={r.contentTypes} />
        </Space>
      ),
    },
    { title: '更新时间', dataIndex: 'updatedAt', width: 170, render: (v: string) => fmtTime(v) },
    {
      title: '操作',
      key: 'op',
      width: 120,
      render: (_, r) =>
        canManageGrant ? (
          <Button
            type="link"
            style={{ padding: 0 }}
            onClick={() => {
              setMaterialId(r.id)
              setOpen(true)
            }}
          >
            授权管理
          </Button>
        ) : (
          <Typography.Text type="secondary">无管理权限</Typography.Text>
        ),
    },
  ]

  return (
    <div style={{ display: 'flex', flexDirection: 'column', flex: 1, minHeight: 0 }}>
      <Typography.Paragraph type="secondary" style={{ marginBottom: 8 }}>
        资料授权 = 来源策略与项目可见性之外的追加权限：USER/ROLE/DEPT/PROJECT 主体 × READ/REVIEW/MANAGE。
        维护人恒可管理；结论授权在知识条目详情的「结论授权」页签内维护。
      </Typography.Paragraph>
      <div style={{ display: 'flex', gap: 8, marginBottom: 12, flexWrap: 'wrap' }}>
        <Input.Search
          allowClear
          placeholder="按标题/来源记录过滤"
          style={{ width: 280 }}
          onSearch={setKeyword}
          onChange={(e) => !e.target.value && setKeyword('')}
        />
        <Select
          allowClear
          placeholder="全部状态"
          style={{ width: 140 }}
          value={status}
          onChange={setStatus}
          options={[
            { value: 'ACTIVE', label: '有效' },
            { value: 'ARCHIVED', label: '已归档' },
          ]}
        />
      </div>
      <FitTable<MaterialView>
        rowKey="id"
        loading={loading}
        columns={columns}
        dataSource={filtered}
        pagination={{ defaultPageSize: 10, showSizeChanger: true, showTotal: (t) => `共 ${t} 条` }}
        locale={{
          emptyText: (
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description={
                canManageGrant
                  ? '暂无资料；先在「资料」页签提交资料，再回这里按资料管理授权'
                  : '无权管理资料授权'
              }
            />
          ),
        }}
      />

      <MaterialDetailDrawer
        materialId={materialId}
        open={open}
        initialTab="grants"
        onClose={() => setOpen(false)}
      />
    </div>
  )
}
