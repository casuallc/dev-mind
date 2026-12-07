// CAP-119 M0 检索与阅读视图：按关键字检索可读资料与已发布知识结论。
// 命中区分 MATERIAL / ITEM：资料打开详情（目录/正文/原件），知识打开条目详情（证据/适用性）。
import { useState } from 'react'
import {
  Alert,
  Button,
  Empty,
  Input,
  Space,
  Tag,
  Typography,
} from 'antd'
import type { ColumnsType } from 'antd/es/table'
import FitTable from '../../../shared/components/FitTable'
import { showError } from '../../../shared/utils/showError'
import { searchKnowledge } from '../api'
import type { ItemRevisionView, SearchHit, SearchResult } from '../types'
import { ClassificationTags, ParseStatusTag } from './labels'
import MaterialDetailDrawer from './MaterialDetailDrawer'
import ItemDetailDrawer from './ItemDetailDrawer'
import ItemEditorDrawer from './ItemEditorDrawer'

export default function SearchView() {
  const [keyword, setKeyword] = useState('')
  const [result, setResult] = useState<SearchResult | null>(null)
  const [loading, setLoading] = useState(false)

  const [materialId, setMaterialId] = useState<string | null>(null)
  const [materialOpen, setMaterialOpen] = useState(false)
  const [itemId, setItemId] = useState<string | null>(null)
  const [itemOpen, setItemOpen] = useState(false)
  const [editorOpen, setEditorOpen] = useState(false)
  const [editing, setEditing] = useState<ItemRevisionView | null>(null)

  const search = (kw: string) => {
    const text = kw.trim()
    if (!text) {
      setResult(null)
      return
    }
    setLoading(true)
    searchKnowledge(text, 50)
      .then(setResult)
      .catch((e) => showError(e, '检索失败'))
      .finally(() => setLoading(false))
  }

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
      <div style={{ marginBottom: 12 }}>
        <Input.Search
          allowClear
          size="large"
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
          placeholder="输入关键字检索可读资料与已发布知识结论（按标题、正文、章节、引文匹配）"
          enterButton="检索"
          loading={loading}
          onSearch={search}
          style={{ maxWidth: 720 }}
        />
      </div>
      {result && (
        <Typography.Paragraph type="secondary" style={{ marginBottom: 8 }}>
          「{result.keyword}」共 {result.total} 条命中
          {result.limited ? '（已达返回上限，请缩小关键字范围）' : ''}；
          资料命中只覆盖当前账号可读范围，知识结论命中只含已发布条目。
        </Typography.Paragraph>
      )}
      {result?.limited && (
        <Alert
          type="info"
          showIcon
          style={{ marginBottom: 12 }}
          message="结果已截断：返回条数达到上限，建议使用更具体的关键字。"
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
              description={result ? '无命中：换关键字，或确认资料已解析/结论已发布' : '输入关键字开始检索'}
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
        onChanged={() => {
          if (result) search(result.keyword)
        }}
      />
      <ItemEditorDrawer
        open={editorOpen}
        revision={editing}
        onClose={() => setEditorOpen(false)}
        onSaved={() => {
          if (result) search(result.keyword)
        }}
      />
    </div>
  )
}
