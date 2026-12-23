// CAP-123 知识查询（/admin/query）：知识问答与检索从知识收集抽出的独立菜单，问答在前。
// QaView/SearchView 原样复用；资料/条目详情页仍挂在 /admin/knowledge/*（跳转目标不变）。
// 2026-12-23：菜单名由「查询」改为「知识查询」。
import { Card, Segmented } from 'antd'
import { useSearchParams } from 'react-router-dom'
import ScrollRow from '../../../shared/components/ScrollRow'
import { pageCardBodyFlexStyle, pageCardStyle } from '../../../shared/utils/pageLayout'
import { usePermittedView } from '../../auth/usePermissions'
import QaView from '../components/QaView'
import SearchView from '../components/SearchView'

const TABS = [
  { key: 'qa', label: '问答' },
  { key: 'search', label: '检索' },
]
const TAB_KEYS = TABS.map((t) => t.key)
const DEFAULT_VIEW = 'qa'

/** 与后端 MenuCatalog 的 admin.query 页签节点一致 */
const TAB_PERMISSIONS: Record<string, string> = {
  qa: 'admin.query.tab.qa',
  search: 'admin.query.tab.search',
}

export default function QueryPage() {
  const [searchParams, setSearchParams] = useSearchParams()
  const rawView = searchParams.get('view') ?? DEFAULT_VIEW
  const view = TAB_KEYS.includes(rawView) ? rawView : DEFAULT_VIEW
  const setView = (v: string) => {
    setSearchParams(v === DEFAULT_VIEW ? {} : { view: v }, { replace: true })
  }

  const permittedTabs = usePermittedView(TAB_KEYS, (key) => TAB_PERMISSIONS[key], view, setView)

  return (
    <Card
      style={pageCardStyle}
      styles={{ body: pageCardBodyFlexStyle }}
      title={
        // 根节点为确定宽度的 flex 容器：ScrollRow 依赖它计算可滚区间
        <div style={{ display: 'flex', alignItems: 'center', gap: 12, width: '100%', minWidth: 0 }}>
          <span style={{ flex: 'none' }}>知识查询</span>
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
    >
      {view === 'qa' && <QaView />}
      {view === 'search' && <SearchView />}
    </Card>
  )
}
