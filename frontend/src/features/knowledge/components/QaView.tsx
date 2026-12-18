// CAP-122 知识问答：会话列表 + 多轮消息流（Markdown 渲染 + 引用标签跳知识库）
// + 异步回答轮询 + 总结成文档回流收集。
import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import {
  Button,
  Drawer,
  Empty,
  Flex,
  Input,
  List,
  Modal,
  Select,
  Space,
  Spin,
  Switch,
  Tag,
  Tooltip,
  Typography,
  message,
} from 'antd'
import {
  DeleteOutlined,
  FileAddOutlined,
  PlusOutlined,
  RedoOutlined,
  ReloadOutlined,
  SendOutlined,
  UndoOutlined,
} from '@ant-design/icons'
import { useNavigate } from 'react-router-dom'
import Markdown from '../../../shared/components/Markdown'
import { fmtTime } from '../../../shared/utils/format'
import { usePermissions } from '../../auth/usePermissions'
import {
  archiveQaSession,
  collectQaSummary,
  createQaSession,
  getClassifications,
  getQaSession,
  listQaMessages,
  listQaSessions,
  postQaMessage,
  requestQaSummary,
  retryQaMessage,
} from '../api'
import type {
  Classifications,
  QaCitations,
  QaMessageView,
  QaSessionView,
  QaSummaryDraft,
} from '../types'

const POLL_MS = 3000

function CitationTags({ citations }: { citations: QaCitations }) {
  const navigate = useNavigate()
  const cited = new Set(citations.cited ?? [])
  const items = citations.items ?? []
  if (items.length === 0) return null
  return (
    <div style={{ marginTop: 8, borderTop: '1px dashed #f0f0f0', paddingTop: 6 }}>
      <Typography.Text type="secondary" style={{ fontSize: 12, marginRight: 8 }}>
        引用知识
      </Typography.Text>
      {items.map((c) => (
        <Tooltip
          key={c.n}
          title={cited.has(c.n) ? c.title : `${c.title}（检索命中，回答未直接引用）`}
        >
          <Tag
            color={cited.has(c.n) ? 'blue' : 'default'}
            style={{ cursor: 'pointer', marginBottom: 4 }}
            onClick={() => navigate(`/admin/knowledge/items/${encodeURIComponent(c.itemId)}`)}
          >
            [{c.n}] {c.title.length > 18 ? `${c.title.slice(0, 18)}…` : c.title}
          </Tag>
        </Tooltip>
      ))}
    </div>
  )
}

function MessageBubble({ msg, onRetry }: { msg: QaMessageView; onRetry: (id: string) => void }) {
  const isUser = msg.role === 'USER'
  return (
    <Flex justify={isUser ? 'flex-end' : 'flex-start'} style={{ marginBottom: 12 }}>
      <div
        style={{
          maxWidth: '78%',
          padding: '8px 12px',
          borderRadius: 8,
          background: isUser ? '#e6f4ff' : '#f5f5f5',
        }}
      >
        {isUser ? (
          <Typography.Text style={{ whiteSpace: 'pre-wrap' }}>{msg.content}</Typography.Text>
        ) : msg.status === 'RUNNING' ? (
          <Space>
            <Spin size="small" />
            <Typography.Text type="secondary">正在检索知识库并生成回答…</Typography.Text>
          </Space>
        ) : msg.status === 'FAILED' ? (
          <Space direction="vertical" size={4}>
            <Typography.Text type="danger">
              回答生成失败{msg.error ? `：${msg.error}` : ''}
            </Typography.Text>
            <Button size="small" icon={<RedoOutlined />} onClick={() => onRetry(msg.id)}>
              重试
            </Button>
          </Space>
        ) : (
          <>
            <Markdown content={msg.content ?? ''} />
            {msg.citations && <CitationTags citations={msg.citations} />}
            <div style={{ marginTop: 4 }}>
              <Typography.Text type="secondary" style={{ fontSize: 11 }}>
                {fmtTime(msg.finishedAt ?? msg.createdAt)}
                {msg.aiRoute ? ` · ${msg.aiRoute}` : ''}
                {msg.aiModel ? ` · ${msg.aiModel}` : ''}
              </Typography.Text>
            </div>
          </>
        )}
      </div>
    </Flex>
  )
}

/** 总结回流抽屉：草稿可编辑（标题/正文/分类），收集走统一入库网关。 */
function SummaryDrawer({
  session,
  canContribute,
  onClose,
  onCollected,
  onRefreshSession,
}: {
  session: QaSessionView
  canContribute: boolean
  onClose: () => void
  onCollected: (materialId: string | null) => void
  onRefreshSession: () => void
}) {
  const [classifications, setClassifications] = useState<Classifications | null>(null)
  const [draft, setDraft] = useState<QaSummaryDraft | null>(session.summaryDraft)
  const [collecting, setCollecting] = useState(false)

  useEffect(() => {
    setDraft(session.summaryDraft)
  }, [session.summaryDraft])
  useEffect(() => {
    getClassifications().then(setClassifications).catch(() => undefined)
  }, [])

  const running = session.summaryStatus === 'RUNNING'

  const collect = async () => {
    if (!draft?.title?.trim() || !draft?.contentMd?.trim()) {
      message.warning('标题与正文不能为空')
      return
    }
    setCollecting(true)
    try {
      const receipt = await collectQaSummary(session.id, {
        title: draft.title.trim(),
        contentMd: draft.contentMd,
        businessDomains: draft.businessDomains ?? [],
        contentTypes: draft.contentTypes ?? [],
      })
      message.success('已回流收集，进入资料处理流程')
      onCollected(receipt.materialId)
    } catch (e) {
      message.error(e instanceof Error ? e.message : '回流收集失败')
    } finally {
      setCollecting(false)
    }
  }

  return (
    <Drawer
      title="总结成文档并回流收集"
      open
      width={720}
      onClose={onClose}
      extra={
        session.summaryDraft && canContribute && !session.collectedMaterialId ? (
          <Button type="primary" loading={collecting} onClick={collect}>
            收集到知识库
          </Button>
        ) : null
      }
    >
      {running ? (
        <Flex align="center" gap={8} style={{ padding: '48px 0' }} justify="center">
          <Spin />
          <Typography.Text type="secondary">AI 正在总结会话，请稍候…</Typography.Text>
        </Flex>
      ) : session.summaryStatus === 'FAILED' ? (
        <Space direction="vertical">
          <Typography.Text type="danger">
            总结失败{session.summaryError ? `：${session.summaryError}` : ''}
          </Typography.Text>
          <Button icon={<RedoOutlined />} onClick={onRefreshSession}>
            重新发起总结
          </Button>
        </Space>
      ) : draft ? (
        <Space direction="vertical" size={12} style={{ width: '100%' }}>
          {session.collectedMaterialId && (
            <Typography.Text type="success">
              已回流为资料（{session.collectedMaterialId}），可在「资料」页签查看并进入分析/发布流程。
            </Typography.Text>
          )}
          <div>
            <Typography.Text type="secondary">标题</Typography.Text>
            <Input
              value={draft.title}
              onChange={(e) => setDraft({ ...draft, title: e.target.value })}
            />
          </div>
          <div>
            <Typography.Text type="secondary">分类建议（可按需调整）</Typography.Text>
            <Flex gap={8}>
              <Select
                mode="multiple"
                allowClear
                placeholder="业务领域"
                style={{ flex: 1 }}
                value={draft.businessDomains ?? []}
                options={(classifications?.businessDomains ?? []).map((o) => ({
                  value: o.code,
                  label: o.name,
                }))}
                onChange={(v) => setDraft({ ...draft, businessDomains: v })}
              />
              <Select
                mode="multiple"
                allowClear
                placeholder="内容类型"
                style={{ flex: 1 }}
                value={draft.contentTypes ?? []}
                options={(classifications?.contentTypes ?? []).map((o) => ({
                  value: o.code,
                  label: o.name,
                }))}
                onChange={(v) => setDraft({ ...draft, contentTypes: v })}
              />
            </Flex>
          </div>
          <div>
            <Typography.Text type="secondary">正文（Markdown）</Typography.Text>
            <Input.TextArea
              value={draft.contentMd}
              rows={16}
              onChange={(e) => setDraft({ ...draft, contentMd: e.target.value })}
            />
          </div>
          {!canContribute && (
            <Typography.Text type="secondary">
              当前账号无知识贡献授权（contribute），仅可查看草稿，无法回流收集。
            </Typography.Text>
          )}
        </Space>
      ) : (
        <Empty description="暂无总结草稿" />
      )}
    </Drawer>
  )
}

export default function QaView() {
  const { canAction } = usePermissions()
  const canContribute = canAction('admin.knowledge.action.contribute')

  const [sessions, setSessions] = useState<QaSessionView[]>([])
  const [activeId, setActiveId] = useState<string | null>(null)
  const [messages, setMessages] = useState<QaMessageView[]>([])
  const [includeArchived, setIncludeArchived] = useState(false)
  const [input, setInput] = useState('')
  const [sending, setSending] = useState(false)
  const [summaryOpen, setSummaryOpen] = useState(false)
  const [activeDetail, setActiveDetail] = useState<QaSessionView | null>(null)
  const streamRef = useRef<HTMLDivElement>(null)
  const navigate = useNavigate()

  const loadSessions = useCallback(async (keepSelection?: string | null) => {
    try {
      const list = await listQaSessions(includeArchived)
      setSessions(list)
      setActiveId((cur) => {
        const wanted = keepSelection ?? cur
        if (wanted && list.some((s) => s.id === wanted)) return wanted
        return list[0]?.id ?? null
      })
    } catch (e) {
      message.error(e instanceof Error ? e.message : '加载会话列表失败')
    }
  }, [includeArchived])

  const loadMessages = useCallback(async (sessionId: string) => {
    try {
      const list = await listQaMessages(sessionId)
      setMessages(list)
      return list
    } catch {
      setMessages([])
      return [] as QaMessageView[]
    }
  }, [])

  const refreshDetail = useCallback(async (sessionId: string) => {
    try {
      const detail = await getQaSession(sessionId)
      setActiveDetail(detail)
      return detail
    } catch {
      return null
    }
  }, [])

  useEffect(() => {
    loadSessions()
  }, [loadSessions])

  useEffect(() => {
    setMessages([])
    setActiveDetail(null)
    if (activeId) {
      loadMessages(activeId)
      refreshDetail(activeId)
    }
  }, [activeId, loadMessages, refreshDetail])

  // 轮询：有 RUNNING 回答或总结时按 3s 刷新
  const needsPoll =
    messages.some((m) => m.status === 'RUNNING') || activeDetail?.summaryStatus === 'RUNNING'
  useEffect(() => {
    if (!needsPoll || !activeId) return undefined
    const timer = setInterval(() => {
      loadMessages(activeId)
      refreshDetail(activeId)
    }, POLL_MS)
    return () => clearInterval(timer)
  }, [needsPoll, activeId, loadMessages, refreshDetail])

  useEffect(() => {
    streamRef.current?.scrollTo({ top: streamRef.current.scrollHeight })
  }, [messages])

  const active = useMemo(
    () => sessions.find((s) => s.id === activeId) ?? null,
    [sessions, activeId],
  )

  const newSession = async () => {
    try {
      const s = await createQaSession()
      await loadSessions(s.id)
    } catch (e) {
      message.error(e instanceof Error ? e.message : '创建会话失败')
    }
  }

  const send = async () => {
    const content = input.trim()
    if (!content || !activeId) return
    setSending(true)
    try {
      const pair = await postQaMessage(activeId, content)
      setInput('')
      setMessages((cur) => [...cur, pair.user, pair.assistant])
    } catch (e) {
      message.error(e instanceof Error ? e.message : '发送失败')
    } finally {
      setSending(false)
    }
  }

  const toggleArchive = async (session: QaSessionView) => {
    try {
      await archiveQaSession(session.id, session.status !== 'ARCHIVED')
      await loadSessions()
    } catch (e) {
      message.error(e instanceof Error ? e.message : '操作失败')
    }
  }

  const openSummary = async () => {
    if (!activeId) return
    setSummaryOpen(true)
    const detail = await refreshDetail(activeId)
    if (detail && detail.summaryStatus !== 'RUNNING' && !detail.summaryDraft) {
      try {
        await requestQaSummary(activeId)
        refreshDetail(activeId)
      } catch (e) {
        message.error(e instanceof Error ? e.message : '发起总结失败')
      }
    }
  }

  const retry = async (messageId: string) => {
    if (!activeId) return
    try {
      await retryQaMessage(activeId, messageId)
      loadMessages(activeId)
    } catch (e) {
      message.error(e instanceof Error ? e.message : '重试失败')
    }
  }

  return (
    <Flex gap={12} style={{ height: '100%', minHeight: 0 }}>
      {/* 会话列表 */}
      <Flex
        vertical
        style={{ width: 260, flex: 'none', border: '1px solid #f0f0f0', borderRadius: 8 }}
      >
        <Flex
          align="center"
          justify="space-between"
          style={{ padding: '8px 12px', borderBottom: '1px solid #f0f0f0' }}
        >
          <Typography.Text strong>会话</Typography.Text>
          <Space size={4}>
            <Tooltip title="显示已归档">
              <Switch size="small" checked={includeArchived} onChange={setIncludeArchived} />
            </Tooltip>
            <Tooltip title="刷新">
              <Button size="small" type="text" icon={<ReloadOutlined />} onClick={() => loadSessions()} />
            </Tooltip>
            <Button size="small" type="primary" icon={<PlusOutlined />} onClick={newSession}>
              新建
            </Button>
          </Space>
        </Flex>
        <div style={{ flex: 1, overflowY: 'auto', minHeight: 0 }}>
          <List
            size="small"
            dataSource={sessions}
            locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无会话" /> }}
            renderItem={(s) => (
              <List.Item
                onClick={() => setActiveId(s.id)}
                style={{
                  cursor: 'pointer',
                  padding: '8px 12px',
                  background: s.id === activeId ? '#e6f4ff' : undefined,
                }}
                actions={[
                  <Tooltip
                    key="a"
                    title={s.status === 'ARCHIVED' ? '恢复会话' : '归档会话'}
                  >
                    <Button
                      size="small"
                      type="text"
                      icon={s.status === 'ARCHIVED' ? <UndoOutlined /> : <DeleteOutlined />}
                      onClick={(e) => {
                        e.stopPropagation()
                        Modal.confirm({
                          title: s.status === 'ARCHIVED' ? '恢复该会话？' : '归档该会话？',
                          content: s.status === 'ARCHIVED' ? undefined : '归档后不可继续提问，可随时恢复。',
                          onOk: () => toggleArchive(s),
                        })
                      }}
                    />
                  </Tooltip>,
                ]}
              >
                <List.Item.Meta
                  title={
                    <Typography.Text ellipsis style={{ fontSize: 13 }}>
                      {s.title ?? '未命名会话'}
                      {s.status === 'ARCHIVED' && <Tag style={{ marginLeft: 4 }}>已归档</Tag>}
                    </Typography.Text>
                  }
                  description={
                    <Typography.Text type="secondary" style={{ fontSize: 11 }}>
                      {fmtTime(s.lastMessageAt ?? s.createdAt)}
                    </Typography.Text>
                  }
                />
              </List.Item>
            )}
          />
        </div>
      </Flex>

      {/* 消息区 */}
      <Flex vertical style={{ flex: 1, minWidth: 0, border: '1px solid #f0f0f0', borderRadius: 8 }}>
        <Flex
          align="center"
          justify="space-between"
          style={{ padding: '8px 12px', borderBottom: '1px solid #f0f0f0' }}
        >
          <Typography.Text strong ellipsis>
            {active?.title ?? '知识问答'}
          </Typography.Text>
          {active && (
            <Button size="small" icon={<FileAddOutlined />} onClick={openSummary}>
              总结成文档
            </Button>
          )}
        </Flex>
        <div ref={streamRef} style={{ flex: 1, overflowY: 'auto', padding: 16, minHeight: 0 }}>
          {!active ? (
            <Empty description="新建或选择一个会话开始提问" style={{ marginTop: 64 }} />
          ) : messages.length === 0 ? (
            <Empty
              description="向知识库提问：回答基于你有权阅读的已发布知识，并标注引用来源"
              style={{ marginTop: 64 }}
            />
          ) : (
            messages.map((m) => <MessageBubble key={m.id} msg={m} onRetry={retry} />)
          )}
        </div>
        <div style={{ padding: 12, borderTop: '1px solid #f0f0f0' }}>
          <Flex gap={8}>
            <Input.TextArea
              value={input}
              onChange={(e) => setInput(e.target.value)}
              placeholder={
                !active
                  ? '请先新建会话'
                  : active.status === 'ARCHIVED'
                    ? '会话已归档，请先在左侧恢复'
                    : '输入问题，Enter 发送，Shift+Enter 换行'
              }
              autoSize={{ minRows: 1, maxRows: 6 }}
              disabled={!active || active.status === 'ARCHIVED' || sending}
              onPressEnter={(e) => {
                if (!e.shiftKey) {
                  e.preventDefault()
                  send()
                }
              }}
            />
            <Button
              type="primary"
              icon={<SendOutlined />}
              loading={sending}
              disabled={!active || active.status === 'ARCHIVED' || !input.trim()}
              onClick={send}
            >
              发送
            </Button>
          </Flex>
        </div>
      </Flex>

      {(activeDetail || active) && summaryOpen && (
        <SummaryDrawer
          session={activeDetail ?? active!}
          canContribute={canContribute}
          onClose={() => setSummaryOpen(false)}
          onCollected={(materialId) => {
            setSummaryOpen(false)
            refreshDetail(activeId!)
            loadSessions()
            if (materialId) {
              Modal.confirm({
                title: '已回流收集',
                content: '文档已进入收集流程，是否前往「资料」页签查看？',
                onOk: () => navigate(`/admin/knowledge/materials/${encodeURIComponent(materialId)}`),
              })
            }
          }}
          onRefreshSession={() => {
            if (activeId) {
              requestQaSummary(activeId)
                .then(() => refreshDetail(activeId))
                .catch((e) => message.error(e instanceof Error ? e.message : '发起总结失败'))
            }
          }}
        />
      )}
    </Flex>
  )
}
