// CAP-117 知识库后台页：单 Card + Segmented 三视图（文档/实体与版本/关联关系），视图随 ?view= 走。
import { useEffect, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { Card, Segmented } from 'antd'
import { pageCardStyle, pageCardBodyFlexStyle } from '../../../shared/utils/pageLayout'
import { usePermittedView } from '../../auth/usePermissions'
import { listDomains } from '../api'
import type { DomainView } from '../types'
import { showError } from '../../../shared/utils/showError'
import { useDocumentsView } from '../components/documentsView'
import { useEntitiesView } from '../components/entitiesView'
import { useRelationsView } from '../components/relationsView'

const VIEWS = ['documents', 'entities', 'relations'] as const
type KnowledgeView = (typeof VIEWS)[number]

const VIEW_LABELS: Record<KnowledgeView, string> = {
  documents: '文档',
  entities: '实体与版本',
  relations: '关联关系',
}

const VIEW_PERMISSIONS: Record<KnowledgeView, string> = {
  documents: 'admin.knowledge.tab.documents',
  entities: 'admin.knowledge.tab.entities',
  relations: 'admin.knowledge.tab.relations',
}

export default function KnowledgePage() {
  const [searchParams, setSearchParams] = useSearchParams()
  const rawView = searchParams.get('view') as KnowledgeView | null
  const view: KnowledgeView = rawView && VIEWS.includes(rawView) ? rawView : 'documents'
  const switchView = (v: string | number) =>
    setSearchParams(v === 'documents' ? {} : { view: String(v) }, { replace: true })
  const permittedViews = usePermittedView(VIEWS, (v) => VIEW_PERMISSIONS[v], view, switchView)

  const [domains, setDomains] = useState<DomainView[]>([])
  useEffect(() => {
    listDomains().then(setDomains).catch((e) => showError(e, '加载知识领域失败'))
  }, [])

  const documentsView = useDocumentsView(domains, view === 'documents')
  const entitiesView = useEntitiesView(view === 'entities')
  const relationsView = useRelationsView(view === 'relations')

  const current = view === 'documents' ? documentsView : view === 'entities' ? entitiesView : relationsView

  return (
    <Card
      style={pageCardStyle}
      styles={{ body: pageCardBodyFlexStyle }}
      title={
        <Segmented
          value={view}
          onChange={switchView}
          options={permittedViews.map((v) => ({ value: v, label: VIEW_LABELS[v] }))}
        />
      }
      extra={current.extra}
    >
      {current.body}
    </Card>
  )
}
