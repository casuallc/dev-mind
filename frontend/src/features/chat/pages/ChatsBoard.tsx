// AI 问答工作台（CAP-30）：默认对话视图（左侧问答列表 + 右侧对话交互，shared ChatPanel, apiBase=/chats），可切换表格列表视图。
// 与项目会话完全分开：无项目/仓库/Diff/详情页，问答在干净沙箱运行，按创建人隔离。
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { Badge, Button, Card, Empty, Input, Modal, Segmented, Select, Space, Table, Tag, Typography, message } from 'antd'
import type { ColumnsType } from 'antd/es/table'
import {
  CaretRightOutlined,
  DeleteOutlined,
  PauseOutlined,
  ReloadOutlined,
  StopOutlined,
} from '@ant-design/icons'
import { deleteChat, finishChat, getChat, killChat, listChats, resumeChat, suspendChat } from '../api'
import type { ChatSummary } from '../types'
import { stateColor, ACTIVE_STATES, STATE_OPTIONS } from '../../../shared/chat/stateMeta'
import ChatPanel from '../../../shared/chat/ChatPanel'
import type { StreamMeta, WorkspaceSnapshot } from '../../../shared/chat/types'
import WorkspacePanel from '../../../shared/chat/workspace/WorkspacePanel'
import ChatListPane from '../components/ChatListPane'
import NewChatDraft from '../components/NewChatDraft'
import { listAgentNodes } from '../../agent/api'
import type { AgentNode } from '../../agent/types'
import { usePermissions, usePermittedView } from '../../auth/usePermissions'
import { fmtTime } from '../../../shared/utils/format'
import { pageCardStyle, pageCardBodyFlexStyle } from '../../../shared/utils/pageLayout'
import { showError } from '../../../shared/utils/showError'
import { LIST_PAGINATION } from '../../../shared/utils/table'

// 活跃在前 + 创建时间倒序（与 ChatListPane 一致，用于自动选中第一个）
function sortForBoard(list: ChatSummary[]): ChatSummary[] {
  return [...list].sort((a, b) => {
    const aa = ACTIVE_STATES.includes(a.state) ? 0 : 1
    const bb = ACTIVE_STATES.includes(b.state) ? 0 : 1
    return aa - bb || +new Date(b.createdAt) - +new Date(a.createdAt)
  })
}

const CHAT_VIEWS = ['chat', 'list'] as const
// REQ-23：列表分页页大小（默认最近 10 条，「加载更多」按 offset 翻页）
const PAGE_SIZE = 10
type ChatView = (typeof CHAT_VIEWS)[number]
const CHAT_VIEW_PERMISSIONS: Record<ChatView, string> = {
  chat: 'top.chats.tab.chat',
  list: 'top.chats.tab.list',
}
const CHAT_VIEW_LABELS: Record<ChatView, string> = { chat: '对话', list: '列表' }

export default function ChatsBoard() {
  const [chats, setChats] = useState<ChatSummary[]>([])
  const [agentNodes, setAgentNodes] = useState<AgentNode[]>([])
  const [loading, setLoading] = useState(false)
  const [view, setView] = useState<string>('chat') // chat | list
  const views = usePermittedView(
    CHAT_VIEWS,
    (v) => CHAT_VIEW_PERMISSIONS[v],
    (CHAT_VIEWS as readonly string[]).includes(view) ? (view as ChatView) : 'chat',
    setView,
  )
  const [status, setStatus] = useState('ALL')
  const [keyword, setKeyword] = useState('')
  // REQ-23：防抖后的搜索词，实际下发服务端（窗口化后客户端过滤会漏数据）
  const [kw, setKw] = useState('')
  const [selectedId, setSelectedId] = useState<string | undefined>(undefined)
  const [draft, setDraft] = useState(false)
  const [streamMeta, setStreamMeta] = useState<StreamMeta>({ connected: false, fatal: false })
  // CAP-54：WS 旁路工作区快照（ChatPanel 上抛），右侧窄条入口的徽标/抽屉数据源
  const [workspace, setWorkspace] = useState<WorkspaceSnapshot | undefined>(undefined)
  const autoPickedRef = useRef(false)
  const [searchParams, setSearchParams] = useSearchParams()
  // REQ-23 分页：hasMore/loadingMore 驱动「加载更多」；offsetRef 记录下一页的 offset（每次翻页 +PAGE_SIZE）；
  // filterKeyRef 识别过滤条件变化——变化后第一页整列替换，否则轮询只合并首页、保留已加载的历史页（R4）
  const [hasMore, setHasMore] = useState(false)
  const [loadingMore, setLoadingMore] = useState(false)
  const offsetRef = useRef(0)
  const filterKeyRef = useRef('')
  const { canAction } = usePermissions()
  const canCreate = canAction('top.chats.action.create')
  const canManage = canAction('top.chats.action.manage')

  // 输入停 300ms 才发服务端搜索，逐键打请求会把轮询通道挤满
  useEffect(() => {
    const t = window.setTimeout(() => setKw(keyword.trim()), 300)
    return () => window.clearTimeout(t)
  }, [keyword])

  // 状态/搜索词变了，旧分页游标对应另一份数据，必须作废重新拉第一页
  useEffect(() => {
    offsetRef.current = 0
    setHasMore(false)
  }, [status, kw])

  const load = useCallback(async () => {
    const filterKey = `${status}|${kw}`
    try {
      const fresh = await listChats(status, kw || undefined, PAGE_SIZE, 0)
      if (filterKeyRef.current !== filterKey) {
        // 过滤条件变化后的第一页：整列替换并重置分页游标
        filterKeyRef.current = filterKey
        offsetRef.current = PAGE_SIZE
        setChats(fresh.items)
        setHasMore(fresh.hasMore)
      } else {
        // 轮询只刷新第一页（R4）：替换首页行、保留已「加载更多」的历史行；已从首页消失的旧活跃行按终态移除
        setChats((prev) => {
          const freshIds = new Set(fresh.items.map((c) => c.id))
          return [...fresh.items, ...prev.filter((c) => !freshIds.has(c.id) && !ACTIVE_STATES.includes(c.state))]
        })
        if (offsetRef.current <= PAGE_SIZE) setHasMore(fresh.hasMore)
      }
    } catch (e) {
      showError(e, '加载问答失败')
    } finally {
      setLoading(false)
    }
  }, [status, kw])

  // 「加载更多」：取下一页（offset 累加），按 id 去重追加（翻页间有新问答插入时可能重复一行）
  const loadMore = useCallback(async () => {
    setLoadingMore(true)
    try {
      const page = await listChats(status, kw || undefined, PAGE_SIZE, offsetRef.current)
      offsetRef.current += PAGE_SIZE
      setChats((prev) => {
        const seen = new Set(prev.map((c) => c.id))
        return [...prev, ...page.items.filter((c) => !seen.has(c.id))]
      })
      setHasMore(page.hasMore)
    } catch (e) {
      showError(e, '加载更多失败')
    } finally {
      setLoadingMore(false)
    }
  }, [status, kw])

  // 轮询刷新状态；对话内容由 ChatPanel 的 WS 实时流负责，这里只刷状态标签/摘要
  useEffect(() => {
    setLoading(true)
    load()
    const timer = window.setInterval(() => load(), 3000)
    return () => window.clearInterval(timer)
  }, [load])

  useEffect(() => {
    listAgentNodes()
      .then(setAgentNodes)
      .catch(() => undefined)
  }, [])

  // 深链 ?cid=<id>（用量请求日志等入口，对齐 /sessions?sid= 先例）：
  // 列表加载后选中目标问答并清参数（防粘性选中；目标不在列表时由消失兜底清选中态）
  useEffect(() => {
    const cid = searchParams.get('cid')
    if (!cid || loading) return
    setDraft(false)
    setSelectedId(cid)
    searchParams.delete('cid')
    setSearchParams(searchParams, { replace: true })
  }, [searchParams, loading, setSearchParams])

  // 首次加载后自动选中：有问答选排序第一个，否则直接进入新问答草稿态
  // （?cid= 深链由上方专用 effect 选中，这里须让路，否则会回退覆盖成第一个问答）
  useEffect(() => {
    if (autoPickedRef.current || loading || searchParams.get('cid')) return
    autoPickedRef.current = true
    if (chats.length > 0) setSelectedId(sortForBoard(chats)[0].id)
    else if (canCreate) setDraft(true)
  }, [chats, loading, searchParams, canCreate])

  // 草稿创建成功后：先等列表刷新拿到新问答行，再选中——否则「消失兜底」effect 会误清新 id
  const onDraftCreated = useCallback(
    async (c: ChatSummary) => {
      await load()
      setDraft(false)
      setSelectedId(c.id)
    },
    [load],
  )

  // REQ-23：选中项不在已加载窗口时先按 id 单取注入（分页后老问答/?cid= 深链目标可能不在第一页），
  // 取不到（已删除）才清选中态——原先「消失即清选中」会让指向窗口外问答的深链打开一片空白
  const current = useMemo(() => chats.find((c) => c.id === selectedId), [chats, selectedId])
  useEffect(() => {
    if (!selectedId || loading || current) return
    let cancelled = false
    getChat(selectedId)
      .then((c) => {
        if (cancelled) return
        setChats((prev) => (prev.some((x) => x.id === c.id) ? prev : [c, ...prev]))
      })
      .catch(() => {
        if (!cancelled) setSelectedId(undefined)
      })
    return () => {
      cancelled = true
    }
  }, [selectedId, current, loading])

  // 切换问答：清工作区快照，避免旧问答变更数徽标带到新问答
  useEffect(() => {
    setWorkspace(undefined)
  }, [selectedId])

  // ---- 生命周期操作（动作后靠轮询刷新状态标签）----
  const act = useCallback(
    async (fn: (id: string) => Promise<unknown>, okText: string) => {
      if (!selectedId) return
      try {
        await fn(selectedId)
        message.success(okText)
        load()
      } catch (e) {
        showError(e, '操作失败')
      }
    },
    [selectedId, load],
  )
  const onFinish = () => act(finishChat, '已请求结束（agent 收尾后自动完成）')
  const onSuspend = () => act(suspendChat, '已挂起')
  const onResume = () => act(resumeChat, '已恢复')
  const onKill = () =>
    Modal.confirm({
      centered: true,
      title: '终止该问答？',
      content: isModelChat
        ? '将中断正在进行的生成（保留问答记录与历史）。'
        : '将强杀 agent 进程并清理沙箱（保留问答记录与历史）。',
      okText: '终止',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: () => act(killChat, '已终止'),
    })

  const confirmDelete = (c: ChatSummary) => {
    Modal.confirm({
      centered: true,
      title: '删除该问答？',
      content: '将杀掉进程（如运行中）并清理沙箱，不可恢复。',
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteChat(c.id)
          message.success('已删除')
          if (c.id === selectedId) setSelectedId(undefined)
          load()
        } catch (e) {
          showError(e, '删除失败')
        }
      },
    })
  }

  const onSelect = (id: string) => {
    setDraft(false)
    setSelectedId(id)
  }

  // CAP-49：模型执行体没有进程可挂（后端 409），「挂起」只给 Agent 执行体
  const isModelChat = current?.executor === 'MODEL'
  const canSuspend = !!current && !isModelChat && ACTIVE_STATES.includes(current.state)
  // SUSPENDED=恢复（同进程语义）；DONE/FAILED/TERMINATED=继续对话（claude --resume 带历史重拉起，
  // 模型执行体重建运行时即可——历史在事件表里）
  const canResume = !!current && ['SUSPENDED', 'DONE', 'FAILED', 'TERMINATED'].includes(current.state)

  const columns: ColumnsType<ChatSummary> = [
    {
      title: 'ID',
      dataIndex: 'id',
      width: 140,
      render: (id: string) => <Typography.Text code>{id}</Typography.Text>,
    },
    {
      title: '标题',
      dataIndex: 'title',
      ellipsis: true,
      render: (t: string) => t || '-',
    },
    {
      title: '状态',
      dataIndex: 'state',
      width: 130,
      render: (s: string) => <Tag color={stateColor[s] ?? 'default'}>{s}</Tag>,
    },
    {
      title: '执行体',
      dataIndex: 'executor',
      width: 160,
      // CAP-49：模型执行体不需要节点，agent_node_id 恒空——不能照旧渲染成「本机（历史）」
      render: (_: unknown, r: ChatSummary) =>
        r.executor === 'MODEL' ? (
          <Tag color="cyan">{r.modelEndpointName ?? `模型端点#${r.modelEndpointId ?? '?'}`}</Tag>
        ) : r.agentNodeId ? (
          <Tag color="purple">
            Agent · {agentNodes.find((n) => String(n.id) === r.agentNodeId)?.name ?? `节点${r.agentNodeId}`}
          </Tag>
        ) : (
          'Agent · 本机（历史）'
        ),
    },
    {
      title: '摘要',
      dataIndex: 'summary',
      ellipsis: true,
      render: (s?: string) => s?.slice(0, 80) || '-',
    },
    {
      title: '创建时间',
      dataIndex: 'createdAt',
      width: 170,
      render: (t: string) => fmtTime(t),
    },
    {
      title: '操作',
      key: 'action',
      width: 150,
      render: (_, r) => (
        <Space size={4}>
          <Button
            size="small"
            onClick={() => {
              onSelect(r.id)
              setView('chat')
            }}
          >
            对话
          </Button>
          {canManage && (
            <Button size="small" danger onClick={() => confirmDelete(r)}>
              删除
            </Button>
          )}
        </Space>
      ),
    },
  ]

  // REQ-23：关键词/状态过滤都已服务端化（窗口化后客户端再滤会漏数据），表格直接用已加载数据
  const listFiltered = chats

  return (
    <Card
      title={
        <Space size={12}>
          <span>AI 问答</span>
          <Segmented
            value={view}
            onChange={setView}
            options={views.map((v) => ({ value: v, label: CHAT_VIEW_LABELS[v] }))}
          />
        </Space>
      }
      extra={
        <Button icon={<ReloadOutlined />} onClick={() => load()}>
          刷新
        </Button>
      }
      style={pageCardStyle}
      styles={{ body: pageCardBodyFlexStyle }}
    >
      <Typography.Paragraph type="secondary" style={{ marginBottom: 12, flexShrink: 0 }}>
        纯问答不关联项目/仓库；执行体默认是 runner 节点上的 claude（Agent），也可在「新问答 → 高级选项」里
        改选已接入的对话模型（模型，免节点、流式输出）。左侧选问答、右侧直接对话；「新问答」输入问题即创建。
        列表视图可按状态筛选、搜索全部问答。
      </Typography.Paragraph>

      {view === 'chat' ? (
      <div style={{ display: 'flex', alignItems: 'stretch', flex: 1, minHeight: 0 }}>
        <ChatListPane
          chats={chats}
          loading={loading}
          selectedId={draft ? undefined : selectedId}
          onSelect={onSelect}
          onNew={() => setDraft(true)}
          status={status}
          onStatusChange={setStatus}
          keyword={keyword}
          onKeywordChange={setKeyword}
          hasMore={hasMore}
          loadingMore={loadingMore}
          onLoadMore={loadMore}
        />
        <div style={{ flex: 1, minWidth: 0, minHeight: 0, display: 'flex', flexDirection: 'column' }}>
          {draft ? (
            <NewChatDraft
              onCreated={onDraftCreated}
              onCancel={
                selectedId || chats.length > 0
                  ? () => {
                      setDraft(false)
                      if (!selectedId && chats.length > 0) setSelectedId(sortForBoard(chats)[0].id)
                    }
                  : undefined
              }
            />
          ) : current ? (
            <>
              {/* 精简操作条 */}
              <div
                style={{
                  display: 'flex',
                  justifyContent: 'space-between',
                  alignItems: 'center',
                  gap: 8,
                  flexWrap: 'wrap',
                  marginBottom: 8,
                }}
              >
                <Space size={8}>
                  <Typography.Text strong ellipsis style={{ maxWidth: 320 }}>
                    {current.title}
                  </Typography.Text>
                  <Typography.Text code>{current.id}</Typography.Text>
                  <Tag color={stateColor[current.state] ?? 'default'}>{current.state}</Tag>
                  {isModelChat ? (
                    <Tag color="cyan">
                      模型：{current.modelEndpointName ?? `端点#${current.modelEndpointId ?? '?'}`}
                      {current.modelEndpointModel ? ` · ${current.modelEndpointModel}` : ''}
                    </Tag>
                  ) : (
                    <Tag color="purple">
                      Agent ·{' '}
                      {current.agentNodeId
                        ? (agentNodes.find((n) => String(n.id) === current.agentNodeId)?.name ??
                          `节点${current.agentNodeId}`)
                        : '本机（历史）'}
                    </Tag>
                  )}
                  <Badge
                    status={streamMeta.connected ? 'success' : streamMeta.fatal ? 'default' : 'processing'}
                    text={streamMeta.connected ? '实时' : streamMeta.fatal ? '历史(终态)' : '连接中…'}
                  />
                </Space>
                <Space size={4} wrap>
                  {canManage && canSuspend && (
                    <Button size="small" icon={<StopOutlined />} onClick={onFinish}>
                      结束
                    </Button>
                  )}
                  {canManage && canSuspend && (
                    <Button size="small" icon={<PauseOutlined />} onClick={onSuspend}>
                      挂起
                    </Button>
                  )}
                  {canManage && canResume && (
                    <Button size="small" icon={<CaretRightOutlined />} onClick={onResume}>
                      {current.state === 'SUSPENDED' ? '恢复' : '继续对话'}
                    </Button>
                  )}
                  {canManage && canSuspend && (
                    <Button size="small" danger icon={<StopOutlined />} onClick={onKill}>
                      终止
                    </Button>
                  )}
                  {canManage && (
                    <Button size="small" danger icon={<DeleteOutlined />} onClick={() => confirmDelete(current)}>
                      删除
                    </Button>
                  )}
                </Space>
              </div>
              <ChatPanel
                key={current.id}
                summary={current}
                apiBase="/chats"
                maxHeight={null}
                allowImages
                onChanged={load}
                onStreamMeta={setStreamMeta}
                onWorkspaceSnapshot={setWorkspace}
                workspaceSlot={
                  // 模型执行体无 runner 工作区，整条隐藏；其余保留右侧窄条入口
                  isModelChat ? undefined : (
                    <WorkspacePanel apiBase="/chats" sessionId={current.id} snapshot={workspace} canDiff={false} />
                  )
                }
              />
            </>
          ) : canCreate ? (
            <NewChatDraft onCreated={onDraftCreated} />
          ) : (
            <Empty description="当前账号无新建问答权限" style={{ marginTop: 80 }} />
          )}
        </div>
      </div>
      ) : (
        <div style={{ flex: 1, minHeight: 0, overflow: 'auto' }}>
          <Space style={{ marginBottom: 12 }} wrap>
            <Select
              value={status}
              onChange={setStatus}
              options={STATE_OPTIONS.map((s) => ({ value: s, label: s }))}
              style={{ width: 140 }}
            />
            <Input.Search
              placeholder="搜索标题 / 摘要"
              allowClear
              value={keyword}
              onChange={(e) => setKeyword(e.target.value)}
              style={{ width: 220 }}
            />
          </Space>
          <Table
            rowKey="id"
            loading={loading}
            columns={columns}
            dataSource={listFiltered}
            pagination={LIST_PAGINATION}
            locale={{ emptyText: '暂无问答。切到「对话」视图点「新问答」发起第一个。' }}
          />
        </div>
      )}
    </Card>
  )
}
