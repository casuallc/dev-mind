// CAP-117 知识库·文档视图：筛选 + 服务端分页表格 + 上传/详情抽屉。
import { useCallback, useEffect, useState } from 'react'
import {
  Button,
  Input,
  message,
  Select,
  Space,
  Tag,
  Typography,
} from 'antd'
import {
  PlusOutlined,
  ReloadOutlined,
  SearchOutlined,
} from '@ant-design/icons'
import type { ColumnsType } from 'antd/es/table'
import { usePermissions } from '../../auth/usePermissions'
import { listDocuments } from '../api'
import type { DocumentView, DomainView } from '../types'
import {
  DOC_TYPE_LABEL,
  QUALITY_COLOR,
  QUALITY_LABEL,
  STATUS_COLOR,
  STATUS_LABEL,
} from '../types'
import { fmtTime } from '../../../shared/utils/format'
import FitTable from '../../../shared/components/FitTable'
import { showError } from '../../../shared/utils/showError'
import DocumentUploadDrawer from './DocumentUploadDrawer'
import DocumentDetailDrawer from './DocumentDetailDrawer'

export interface ViewHandle {
  extra: React.ReactNode
  body: React.ReactNode
}

/** 文档视图 hook：extra（筛选+操作）与 body（表格）分离，由 KnowledgePage 装进 Card。 */
export function useDocumentsView(domains: DomainView[], active: boolean): ViewHandle {
  const { canAction } = usePermissions()
  const canCreate = canAction('admin.knowledge.action.create')
  const [rows, setRows] = useState<DocumentView[]>([])
  const [total, setTotal] = useState(0)
  const [loading, setLoading] = useState(false)
  const [domainFilter, setDomainFilter] = useState<number | undefined>()
  const [statusFilter, setStatusFilter] = useState<string>('')
  const [keyword, setKeyword] = useState('')
  const [page, setPage] = useState(0)
  const [size, setSize] = useState(20)
  const [uploadOpen, setUploadOpen] = useState(false)
  const [detailId, setDetailId] = useState<number | null>(null)

  const domainName = (id: number) => domains.find((d) => d.id === id)?.name ?? `#${id}`

  const load = useCallback(async (p = page, s = size, domain = domainFilter, status = statusFilter, kw = keyword) => {
    setLoading(true)
    try {
      const data = await listDocuments({
        domainId: domain, status: status || undefined,
        keyword: kw || undefined, page: p, size: s,
      })
      setRows(data.content)
      setTotal(data.totalElements)
    } catch (e) {
      showError(e, '加载文档失败')
    } finally {
      setLoading(false)
    }
  }, [page, size, domainFilter, statusFilter, keyword])

  useEffect(() => {
    if (active) load()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [active, page, size])

  const reload = () => load()

  const columns: ColumnsType<DocumentView> = [
    {
      title: '标题',
      dataIndex: 'title',
      render: (t: string, r) => <a onClick={() => setDetailId(r.id)}>{t}</a>,
    },
    { title: '领域', dataIndex: 'domainId', width: 110, render: (v: number) => domainName(v) },
    { title: '类型', dataIndex: 'docType', width: 90, render: (v: string) => DOC_TYPE_LABEL[v] ?? v },
    {
      title: '状态', dataIndex: 'status', width: 96,
      render: (v: string) => <Tag color={STATUS_COLOR[v]}>{STATUS_LABEL[v] ?? v}</Tag>,
    },
    {
      title: '质量', dataIndex: 'qualityStatus', width: 96,
      render: (v: string) => <Tag color={QUALITY_COLOR[v]}>{QUALITY_LABEL[v] ?? v}</Tag>,
    },
    { title: '作者', dataIndex: 'author', width: 110 },
    { title: '更新时间', dataIndex: 'updatedAt', width: 170, render: (v) => fmtTime(v) },
  ]

  return {
    extra: (
      <Space wrap>
        <Input
          allowClear
          prefix={<SearchOutlined />}
          placeholder="检索标题/摘要"
          style={{ width: 200 }}
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
          onPressEnter={() => { setPage(0); load(0, size, domainFilter, statusFilter, keyword) }}
        />
        <Select
          allowClear
          showSearch
          optionFilterProp="label"
          placeholder="领域"
          style={{ width: 140 }}
          value={domainFilter}
          onChange={(v) => { setDomainFilter(v); setPage(0) }}
          options={domains.map((d) => ({ value: d.id, label: d.name }))}
        />
        <Select
          allowClear
          placeholder="状态"
          style={{ width: 110 }}
          value={statusFilter || undefined}
          onChange={(v) => { setStatusFilter(v ?? ''); setPage(0) }}
          options={Object.entries(STATUS_LABEL).map(([value, label]) => ({ value, label }))}
        />
        <Button icon={<ReloadOutlined />} onClick={reload}>刷新</Button>
        {canCreate && (
          <Button type="primary" icon={<PlusOutlined />} onClick={() => setUploadOpen(true)}>
            上传文档
          </Button>
        )}
      </Space>
    ),
    body: (
      <>
        <Typography.Paragraph type="secondary" style={{ marginBottom: 12 }}>
          知识文档库：完整文档是知识主体（不切分向量化）。草稿仅作者可见，发布后全员可读；
          点标题进入详情（正文/修订历史/适用性/关联关系）。
        </Typography.Paragraph>
        <FitTable
          rowKey="id"
          loading={loading}
          columns={columns}
          dataSource={rows}
          pagination={{
            current: page + 1,
            pageSize: size,
            total,
            showSizeChanger: true,
            showTotal: (t) => `共 ${t} 条`,
            onChange: (p, s) => {
              setPage(s !== size ? 0 : p - 1)
              setSize(s)
            },
          }}
          locale={{
            emptyText: (
              <Space direction="vertical" size={8} style={{ padding: '24px 0' }}>
                <Typography.Text type="secondary">
                  {canCreate ? '暂无文档。点击「上传文档」开始积累第一篇知识。' : '暂无文档'}
                </Typography.Text>
                {canCreate && (
                  <div>
                    <Button type="primary" icon={<PlusOutlined />} onClick={() => setUploadOpen(true)}>
                      上传文档
                    </Button>
                  </div>
                )}
              </Space>
            ),
          }}
        />
        <DocumentUploadDrawer
          open={uploadOpen}
          domains={domains}
          onClose={() => setUploadOpen(false)}
          onUploaded={() => { setUploadOpen(false); message.success('文档已上传，解析中'); reload() }}
        />
        <DocumentDetailDrawer
          documentId={detailId}
          domains={domains}
          onClose={() => setDetailId(null)}
          onChanged={reload}
        />
      </>
    ),
  }
}
