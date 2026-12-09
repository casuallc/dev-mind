// CAP-119 知识收集与分析（/admin/knowledge）：单 Card + Segmented 六视图
// 来源实例 / 资料与提交 / 分析任务 / 审核发布 / 检索与阅读 / 授权管理。
// 页签按 admin.knowledge.tab.* 授权过滤；extra 主操作随视图切换（提交资料 / 新建知识草稿）。
import { useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { Button, Card, Segmented, Space } from 'antd'
import {
  AppstoreOutlined,
  MessageOutlined,
  PlusOutlined,
  ReloadOutlined,
  UploadOutlined,
} from '@ant-design/icons'
import { useSearchParams } from 'react-router-dom'
import ScrollRow from '../../../shared/components/ScrollRow'
import { pageCardBodyFlexStyle, pageCardStyle } from '../../../shared/utils/pageLayout'
import { usePermissions, usePermittedView } from '../../auth/usePermissions'
import SubmitMaterialDrawer from '../components/SubmitMaterialDrawer'
import MaterialsView, { type MaterialsViewHandle } from '../components/MaterialsView'
import ItemsView, { type ItemsViewHandle } from '../components/ItemsView'
import SearchView from '../components/SearchView'
import GrantsView, { type GrantsViewHandle } from '../components/GrantsView'
import SourcesView from '../components/SourcesView'
import AnalysisView, { type AnalysisViewHandle } from '../components/AnalysisView'
import ChatDraftDrawer from '../components/ChatDraftDrawer'

const TABS = [
  { key: 'sources', label: '来源实例' },
  { key: 'materials', label: '资料与提交' },
  { key: 'analysis', label: '分析任务' },
  { key: 'review', label: '审核发布' },
  { key: 'search', label: '检索与阅读' },
  { key: 'grants', label: '授权管理' },
]
const TAB_KEYS = TABS.map((t) => t.key)
const DEFAULT_VIEW = 'materials'

/** 与后端 MenuCatalog 的 admin.knowledge 页签节点一致 */
const TAB_PERMISSIONS: Record<string, string> = {
  sources: 'admin.knowledge.tab.sources',
  materials: 'admin.knowledge.tab.materials',
  analysis: 'admin.knowledge.tab.analysis',
  review: 'admin.knowledge.tab.review',
  search: 'admin.knowledge.tab.search',
  grants: 'admin.knowledge.tab.grants',
}

export default function KnowledgePage() {
  const [searchParams, setSearchParams] = useSearchParams()
  const rawView = searchParams.get('view') ?? DEFAULT_VIEW
  const view = TAB_KEYS.includes(rawView) ? rawView : DEFAULT_VIEW
  const setView = (v: string) => {
    setSearchParams(v === DEFAULT_VIEW ? {} : { view: v }, { replace: true })
  }

  const permittedTabs = usePermittedView(TAB_KEYS, (key) => TAB_PERMISSIONS[key], view, setView)
  const { canAction } = usePermissions()
  const canContribute = canAction('admin.knowledge.action.contribute')
  const canReview = canAction('admin.knowledge.action.review')
  const canManageAnalysis = canAction('admin.knowledge.action.manage-analysis')

  const materialsRef = useRef<MaterialsViewHandle>(null)
  const itemsRef = useRef<ItemsViewHandle>(null)
  const grantsRef = useRef<GrantsViewHandle>(null)
  const analysisRef = useRef<AnalysisViewHandle>(null)
  const [submitOpen, setSubmitOpen] = useState(false)
  const [chatDraftOpen, setChatDraftOpen] = useState(false)

  const reload = () => {
    if (view === 'materials') materialsRef.current?.reload()
    else if (view === 'analysis') analysisRef.current?.reload()
    else if (view === 'review') itemsRef.current?.reload()
    else if (view === 'grants') grantsRef.current?.reload()
  }

  let extra: ReactNode = null
  if (view === 'materials') {
    extra = (
      <Space>
        <Button icon={<ReloadOutlined />} onClick={reload}>
          刷新
        </Button>
        {canContribute && (
          <Button type="primary" icon={<UploadOutlined />} onClick={() => setSubmitOpen(true)}>
            提交资料
          </Button>
        )}
      </Space>
    )
  } else if (view === 'analysis') {
    extra = (
      <Space>
        <Button icon={<ReloadOutlined />} onClick={reload}>
          刷新
        </Button>
        {canContribute && (
          <Button icon={<AppstoreOutlined />} onClick={() => analysisRef.current?.batch()}>
            批量分析
          </Button>
        )}
        {canManageAnalysis && (
          <Button type="primary" icon={<PlusOutlined />} onClick={() => analysisRef.current?.create()}>
            新建模板
          </Button>
        )}
      </Space>
    )
  } else if (view === 'review') {
    extra = (
      <Space>
        <Button icon={<ReloadOutlined />} onClick={reload}>
          刷新
        </Button>
        {canContribute && (
          <Button icon={<MessageOutlined />} onClick={() => setChatDraftOpen(true)}>
            对话转草稿
          </Button>
        )}
        {canReview && (
          <Button type="primary" icon={<PlusOutlined />} onClick={() => itemsRef.current?.create()}>
            新建知识草稿
          </Button>
        )}
      </Space>
    )
  } else if (view === 'grants') {
    extra = (
      <Button icon={<ReloadOutlined />} onClick={reload}>
        刷新
      </Button>
    )
  }

  return (
    <Card
      style={pageCardStyle}
      styles={{ body: pageCardBodyFlexStyle }}
      title={
        // 根节点为确定宽度的 flex 容器：ScrollRow 依赖它计算可滚区间（Space 是 inline-flex，撑不满）
        <div style={{ display: 'flex', alignItems: 'center', gap: 12, width: '100%', minWidth: 0 }}>
          <span style={{ flex: 'none' }}>知识收集</span>
          <ScrollRow activeSelector=".ant-segmented-item-selected">
            <Segmented
              value={view}
              onChange={(v) => setView(v as string)}
              options={TABS.filter((t) => permittedTabs.includes(t.key)).map((t) => ({
                value: t.key,
                label: t.label,
              }))}
            />
          </ScrollRow>
        </div>
      }
      extra={extra}
    >
      {view === 'sources' && <SourcesView />}
      {view === 'materials' && <MaterialsView ref={materialsRef} />}
      {view === 'analysis' && <AnalysisView ref={analysisRef} />}
      {view === 'review' && <ItemsView ref={itemsRef} />}
      {view === 'search' && <SearchView />}
      {view === 'grants' && <GrantsView ref={grantsRef} />}

      <SubmitMaterialDrawer
        open={submitOpen}
        onClose={() => setSubmitOpen(false)}
        onSubmitted={(materialId) => {
          materialsRef.current?.reload()
          if (materialId) materialsRef.current?.openMaterial(materialId)
        }}
      />
      <ChatDraftDrawer
        open={chatDraftOpen}
        onClose={() => setChatDraftOpen(false)}
        onSaved={(rev) => {
          itemsRef.current?.reload()
          if (rev) itemsRef.current?.openItem(rev.itemId)
        }}
      />
    </Card>
  )
}
