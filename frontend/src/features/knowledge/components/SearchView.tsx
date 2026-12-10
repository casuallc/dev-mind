// CAP-119 M0/M4 检索与阅读视图：关键字 + 组合筛选（FR-21）检索可读资料与知识条目。
// 命中区分 MATERIAL / ITEM：资料打开详情（目录/正文/原件），知识打开条目详情（证据/适用性）。
import { useEffect, useRef, useState } from 'react'
import {
  Alert,
  Button,
  Empty,
  Input,
  Select,
  Space,
  Tag,
  Typography,
  message,
} from 'antd'
import type { ColumnsType } from 'antd/es/table'
import FitTable from '../../../shared/components/FitTable'
import { showError } from '../../../shared/utils/showError'
import { getClassifications, listSources, searchKnowledge } from '../api'
import type {
  Classifications,
  ItemRevisionView,
  SearchFilters,
  SearchHit,
  SearchResult,
  SourceInstanceView,
} from '../types'
import { ClassificationTags, ParseStatusTag } from './labels'
import MaterialDetailDrawer from './MaterialDetailDrawer'
import ItemDetailDrawer from './ItemDetailDrawer'
import ItemEditorDrawer from './ItemEditorDrawer'

// CAP-120 FR-05 状态选项中文 label，不出现裸枚举
const STATUS_OPTIONS = [
  { value: 'ACTIVE', label: '资料有效' },
  { value: 'ARCHIVED', label: '已归档' },
  { value: 'DRAFT', label: '草稿' },
  { value: 'PENDING_REVIEW', label: '待审核' },
  { value: 'PUBLISHED', label: '已发布' },
]

interface FilterState {
  kind?: 'MATERIAL' | 'ITEM'
  domain?: string
  contentType?: string
  product?: string
  version?: string
  env?: string
  sourceId?: string
  status?: string
}

export default function SearchView() {
  const [keyword, setKeyword] = useState('')
  const [filters, setFilters] = useState<FilterState>({})
  const [result, setResult] = useState<SearchResult | null>(null)
  const [loading, setLoading] = useState(false)
  const [classifications, setClassifications] = useState<Classifications | null>(null)
  const [sources, setSources] = useState<SourceInstanceView[]>([])
  const lastQuery = useRef<{ keyword: string; filters: SearchFilters } | null>(null)

  const [materialId, setMaterialId] = useState<string | null>(null)
  const [materialOpen, setMaterialOpen] = useState(false)
  const [itemId, setItemId] = useState<string | null>(null)
  const [itemOpen, setItemOpen] = useState(false)
  const [editorOpen, setEditorOpen] = useState(false)
  const [editing, setEditing] = useState<ItemRevisionView | null>(null)

  useEffect(() => {
    getClassifications().then(setClassifications).catch(() => setClassifications(null))
    listSources().then(setSources).catch(() => setSources([]))
  }, [])

  const hasAnyCondition = (kw: string, f: FilterState) =>
    Boolean(kw.trim()) || Object.values(f).some((v) => v != null && String(v).trim() !== '')

  const search = (kw: string, f: FilterState) => {
    if (!hasAnyCondition(kw, f)) {
      message.warning('请输入关键字或选择至少一个筛选条件')
      return
    }
    setLoading(true)
    searchKnowledge(kw.trim(), 50, f)
      .then((res) => {
        setResult(res)
        lastQuery.current = { keyword: kw.trim(), filters: { ...f } }
      })
      .catch((e) => showError(e, '检索失败'))
      .finally(() => setLoading(false))
  }

  const refresh = () => {
    const q = lastQuery.current
    if (q) search(q.keyword, q.filters)
  }

  const patch = (p: Partial<FilterState>) => setFilters((prev) => ({ ...prev, ...p }))

  const openHit = (hit: SearchHit) => {
    if (hit.kind === 'MATERIAL' && hit.materialId) {
      setMaterialId(hit.materialId)
      setMaterialOpen(true)
    } else if (hit.kind === 'ITEM' && hit.itemId) {
      setItemId(hit.itemId)
      setItemOpen(true)
    }
  }

  const columns: ColumnsType<SearchHit> = [
    {
      title: '类型',
      dataIndex: 'kind',
      width: 100,
      render: (v: string) =>
        v === 'ITEM' ? <Tag color="green">知识结论</Tag> : <Tag color="blue">来源资料</Tag>,
    },
    {
      title: '标题',
      dataIndex: 'title',
      render: (v: string, r) => (
        <Space direction="vertical" size={0} style={{ maxWidth: 420 }}>
          <Typography.Text ellipsis={{ tooltip: v }}>{v}</Typography.Text>
          {r.materialTitle && r.kind === 'ITEM' && (
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              来源资料：{r.materialTitle}
            </Typography.Text>
          )}
          {r.applicabilitySummary && r.kind === 'ITEM' && (
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              适用性：{r.applicabilitySummary}
            </Typography.Text>
          )}
        </Space>
      ),
    },
    {
      title: '摘要',
      dataIndex: 'snippet',
      render: (v: string | null) =>
        v ? (
          <Typography.Paragraph ellipsis={{ rows: 2, tooltip: v }} style={{ marginBottom: 0 }}>
            {v}
          </Typography.Paragraph>
        ) : (
          <Typography.Text type="secondary">—</Typography.Text>
        ),
    },
    {
      title: '原文位置',
      dataIndex: 'sourceLocation',
      width: 180,
      render: (v: string | null) =>
        v ? <Typography.Text ellipsis={{ tooltip: v }}>{v}</Typography.Text> : '—',
    },
    {
      title: '分类',
      key: 'class',
      width: 220,
      render: (_, r) => (
        <Space size={[4, 4]} wrap>
          <ClassificationTags values={r.businessDomains} />
          <ClassificationTags values={r.contentTypes} />
        </Space>
      ),
    },
    {
      title: '解析',
      dataIndex: 'parseStatus',
      width: 100,
      render: (v: string | null) =>
        v ? <ParseStatusTag value={v} /> : <Typography.Text type="secondary">—</Typography.Text>,
    },
    {
      title: '操作',
      key: 'op',
      width: 90,
      render: (_, r) => (
        <Button type="link" style={{ padding: 0 }} onClick={() => openHit(r)}>
          打开
        </Button>
      ),
    },
  ]

  return (
    <div style={{ display: 'flex', flexDirection: 'column', flex: 1, minHeight: 0 }}>
      {/* 检索区：搜索框与筛选控件统一默认尺寸，筛选统一 140 宽度，避免高低宽窄不一 */}
      <div style={{ marginBottom: 8 }}>
        <Input.Search
          allowClear
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
          placeholder="输入关键字（可与下方筛选组合；按标题、正文、章节、引文匹配）"
          enterButton="检索"
          loading={loading}
          onSearch={(kw) => search(kw, filters)}
          style={{ width: 480, maxWidth: '100%' }}
        />
      </div>
      <Space size={[8, 8]} wrap style={{ marginBottom: 12 }}>
        <Select
          allowClear
          placeholder="类型"
          style={{ width: 140 }}
          value={filters.kind}
          onChange={(v) => patch({ kind: v ?? undefined })}
          options={[
            { value: 'MATERIAL', label: '来源资料' },
            { value: 'ITEM', label: '知识结论' },
          ]}
        />
        <Select
          allowClear
          showSearch
          placeholder="业务领域"
          style={{ width: 140 }}
          value={filters.domain}
          onChange={(v) => patch({ domain: v ?? undefined })}
          options={(classifications?.businessDomains ?? []).map((c) => ({
            value: c.code,
            label: `${c.name}（${c.code}）`,
          }))}
        />
        <Select
          allowClear
          showSearch
          placeholder="内容类型"
          style={{ width: 140 }}
          value={filters.contentType}
          onChange={(v) => patch({ contentType: v ?? undefined })}
          options={(classifications?.contentTypes ?? []).map((c) => ({
            value: c.code,
            label: `${c.name}（${c.code}）`,
          }))}
        />
        <Select
          allowClear
          placeholder="状态"
          style={{ width: 140 }}
          value={filters.status}
          onChange={(v) => patch({ status: v ?? undefined })}
          options={STATUS_OPTIONS}
        />
        <Select
          allowClear
          showSearch
          placeholder="来源实例"
          style={{ width: 140 }}
          value={filters.sourceId}
          onChange={(v) => patch({ sourceId: v ?? undefined })}
          options={sources.map((s) => ({ value: s.id, label: s.name }))}
        />
        <Input
          allowClear
          placeholder="产品"
          style={{ width: 140 }}
          value={filters.product}
          onChange={(e) => patch({ product: e.target.value || undefined })}
        />
        <Input
          allowClear
          placeholder="版本"
          style={{ width: 140 }}
          value={filters.version}
          onChange={(e) => patch({ version: e.target.value || undefined })}
        />
        <Input
          allowClear
          placeholder="环境"
          style={{ width: 140 }}
          value={filters.env}
          onChange={(e) => patch({ env: e.target.value || undefined })}
        />
      </Space>
      {result && (
        <Typography.Paragraph type="secondary" style={{ marginBottom: 8 }}>
          共 {result.total} 条命中
          {result.limited ? '（已达返回上限，请缩小检索范围）' : ''}；
          资料命中只覆盖当前账号可读范围，知识结论默认只含已发布条目；
          产品/版本/环境筛选只作用于知识结论（适用性未声明的资料不参与）。
        </Typography.Paragraph>
      )}
      {result?.limited && (
        <Alert
          type="info"
          showIcon
          style={{ marginBottom: 12 }}
          message="结果已截断：返回条数达到上限，建议使用更具体的关键字或筛选条件。"
        />
      )}
      <FitTable<SearchHit>
        rowKey={(r) => `${r.kind}-${r.materialId ?? r.itemId}-${r.revisionId ?? r.itemRevisionId}`}
        loading={loading}
        columns={columns}
        dataSource={result?.hits ?? []}
        pagination={{ defaultPageSize: 10, showSizeChanger: true, showTotal: (t) => `共 ${t} 条` }}
        locale={{
          emptyText: (
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description={
                result
                  ? '无命中：换关键字或筛选条件，或确认资料已解析/结论已发布'
                  : '输入关键字或选择筛选条件开始检索'
              }
            />
          ),
        }}
      />

      <MaterialDetailDrawer
        materialId={materialId}
        open={materialOpen}
        onClose={() => setMaterialOpen(false)}
      />
      <ItemDetailDrawer
        itemId={itemId}
        open={itemOpen}
        onClose={() => setItemOpen(false)}
        onEditDraft={(rev) => {
          setEditing(rev)
          setEditorOpen(true)
        }}
        onChanged={refresh}
      />
      <ItemEditorDrawer
        open={editorOpen}
        revision={editing}
        onClose={() => setEditorOpen(false)}
        onSaved={refresh}
      />
    </div>
  )
}
