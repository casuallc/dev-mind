// CAP-119 知识收集与分析（/admin/knowledge）：单 Card + Segmented 六视图。
// CAP-120 FR-01 页签按任务链重排改名：资料 → AI 分析 → 知识库 → 检索 → 来源 → 授权
// （key 与权限节点不变）；FR-02 主操作收口为不随页签漂移的「+ 收集知识」下拉。
import { useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { Button, Card, Dropdown, Segmented, Space } from 'antd'
import {
  AppstoreOutlined,
  DownOutlined,
  MessageOutlined,
  PlusOutlined,
  ReloadOutlined,
  SettingOutlined,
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
import SourcesView, { type SourcesViewHandle } from '../components/SourcesView'
import AnalysisView, { type AnalysisViewHandle } from '../components/AnalysisView'
import QaView from '../components/QaView'
import ChatDraftDrawer from '../components/ChatDraftDrawer'

const TABS = [
  { key: 'materials', label: '资料' },
  { key: 'analysis', label: 'AI 分析' },
  { key: 'review', label: '知识库' },
  { key: 'search', label: '检索' },
  { key: 'qa', label: '问答' },
  { key: 'sources', label: '来源' },
  { key: 'grants', label: '授权' },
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
  qa: 'admin.knowledge.tab.qa',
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
  const sourcesRef = useRef<SourcesViewHandle>(null)
  const [submitOpen, setSubmitOpen] = useState(false)
  const [chatDraftOpen, setChatDraftOpen] = useState(false)

  const reload = () => {
    if (view === 'materials') materialsRef.current?.reload()
    else if (view === 'analysis') analysisRef.current?.reload()
    else if (view === 'review') itemsRef.current?.reload()
    else if (view === 'sources') sourcesRef.current?.reload()
    else if (view === 'grants') grantsRef.current?.reload()
  }

  // FR-02 全局收集入口：不随页签漂移
  const collectMenu = {
    items: [
      { key: 'submit', icon: <UploadOutlined />, label: '上传文件 / 粘贴文本' },
      { key: 'chat', icon: <MessageOutlined />, label: '从对话生成草稿' },
      ...(permittedTabs.includes('sources')
        ? [{ type: 'divider' as const }, { key: 'source', icon: <SettingOutlined />, label: '配置自动来源' }]
        : []),
    ],
    onClick: ({ key }: { key: string }) => {
      if (key === 'submit') setSubmitOpen(true)
      else if (key === 'chat') setChatDraftOpen(true)
      else if (key === 'source') {
        setView('sources')
        sourcesRef.current?.create()
      }
    },
  }

  let viewOps: ReactNode = null
  if (view === 'analysis') {
    viewOps = (
      <>
        {canContribute && (
          <Button icon={<AppstoreOutlined />} onClick={() => analysisRef.current?.batch()}>
            批量分析
          </Button>
        )}
        {canManageAnalysis && (
          <Button icon={<PlusOutlined />} onClick={() => analysisRef.current?.create()}>
            新建模板
          </Button>
        )}
      </>
    )
  } else if (view === 'review') {
    viewOps = canReview ? (
      <Button icon={<PlusOutlined />} onClick={() => itemsRef.current?.create()}>
        新建知识草稿
      </Button>
    ) : null
  } else if (view === 'sources') {
    viewOps = canAction('admin.knowledge.action.manage-source') ? (
      <Button icon={<PlusOutlined />} onClick={() => sourcesRef.current?.create()}>
        新建来源
      </Button>
    ) : null
  }

  const extra = (
    <Space>
      {(view === 'materials' || view === 'analysis' || view === 'review' || view === 'sources' || view === 'grants') && (
        <Button icon={<ReloadOutlined />} onClick={reload}>
          刷新
        </Button>
      )}
      {viewOps}
      {canContribute && (
        <Dropdown menu={collectMenu} trigger={['click']}>
          <Button type="primary" icon={<PlusOutlined />}>
            收集知识 <DownOutlined style={{ fontSize: 10 }} />
          </Button>
        </Dropdown>
      )}
    </Space>
  )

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
      {view === 'sources' && <SourcesView ref={sourcesRef} />}
      {view === 'materials' && <MaterialsView ref={materialsRef} />}
      {view === 'analysis' && <AnalysisView ref={analysisRef} />}
      {view === 'review' && <ItemsView ref={itemsRef} />}
      {view === 'search' && <SearchView />}
      {view === 'qa' && <QaView />}
      {view === 'grants' && <GrantsView ref={grantsRef} />}

      <SubmitMaterialDrawer
        open={submitOpen}
        onClose={() => setSubmitOpen(false)}
        onSubmitted={(materialId) => {
          setView('materials')
          materialsRef.current?.reload()
          if (materialId) materialsRef.current?.openMaterial(materialId)
        }}
      />
      <ChatDraftDrawer
        open={chatDraftOpen}
        onClose={() => setChatDraftOpen(false)}
        onSaved={(rev) => {
          setView('review')
          itemsRef.current?.reload()
          if (rev) itemsRef.current?.openItem(rev.itemId)
        }}
      />
    </Card>
  )
}
