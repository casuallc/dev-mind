// 对话式事件流渲染（由 ChatPanel 承载；CAP-30 由 sessions 上移共享）：把 ChatEvent 流转成问答气泡 + 工具调用卡片 + 回合分隔。
// system/log 等底层事件收进底部折叠「过程日志」。
import { memo, useDeferredValue, useEffect, useRef, useState } from 'react'
import { Button, Collapse, Image, Tag, Typography } from 'antd'
import {
  CheckCircleFilled,
  CloseCircleFilled,
  DownOutlined,
  Loading3QuartersOutlined,
  LockOutlined,
  RobotOutlined,
  ToolOutlined,
} from '@ant-design/icons'
import ReactMarkdown from 'react-markdown'
import type { Components } from 'react-markdown'
import remarkGfm from 'remark-gfm'
import type { ChatEvent, ChatImageAttachment } from './types'
import { isImageAttachment } from '../attachments/api'
import { attachmentRawUrl } from '../attachments/url'
import { fmtTime } from '../utils/format'
import { showError } from '../utils/showError'

// ---------------- 事件 → 渲染项 ----------------

type ChatItem =
  | { kind: 'user'; key: string; text: string; isTask?: boolean; attachments?: ChatImageAttachment[]; ts?: number }
  // streaming=true：模型执行体正在逐段吐正文（CAP-49），气泡带光标、不定稿
  | {
      kind: 'assistant'
      key: string
      text: string
      model?: string
      ts: number
      streaming?: boolean
      /** CAP-84：本轮用户事件 seq */
      turnSeq?: number
    }
  | ToolItem
  | { kind: 'result'; key: string; isError: boolean; cost?: string; durationMs?: number }
  | { kind: 'divider'; key: string; text: string }
  | { kind: 'notice'; key: string; text: string; ts: number }
  | { kind: 'error'; key: string; text: string; ts: number }

interface ToolItem {
  kind: 'tool'
  key: string
  name: string
  input?: string
  output?: string
  isError?: boolean
  done: boolean
  ts: number
  /** tool_use 事件 seq（inputTrunc 时按它补全文） */
  seq?: number
  /** 配对 tool_result 事件 seq（outputTrunc 时按它补全文；独立结果块用 seq） */
  resultSeq?: number
  /** 历史页 payloadMax 预览截断标记：展开卡片时按 seq 补拉全文 */
  inputTrunc?: boolean
  outputTrunc?: boolean
}

// 旧格式 assistant 文本里拍平的工具标记（如 "[Bash] "），渲染前剔除
const LEGACY_TOOL_RE =
  /\[(Bash|Read|Write|Edit|MultiEdit|Glob|Grep|LS|Task|TodoWrite|WebFetch|WebSearch|NotebookEdit|BashOutput|KillBash|Agent)\]\s*/g

function cleanAssistantText(text: string): string {
  return (text || '').replace(LEGACY_TOOL_RE, '').trim()
}

// CAP-84：用户事件里可能带检索注入块（首轮库概览 + 每轮证据），原文给模型看，气泡只显示真实提问
const INJECTED_BLOCK_RE = /^\s*<knowledge-(?:base|context)>[\s\S]*?<\/knowledge-(?:base|context)>\s*/

function cleanUserText(text: string): string {
  let s = text || ''
  while (INJECTED_BLOCK_RE.test(s)) s = s.replace(INJECTED_BLOCK_RE, '')
  return s.trim()
}

function toolSummary(inputRaw?: string): string {
  if (!inputRaw) return ''
  let obj: Record<string, unknown>
  try {
    const parsed: unknown = JSON.parse(inputRaw)
    if (typeof parsed !== 'object' || parsed === null) return trunc(String(parsed))
    obj = parsed as Record<string, unknown>
  } catch {
    return trunc(inputRaw)
  }
  const pick =
    obj.command ?? obj.file_path ?? obj.pattern ?? obj.url ?? obj.query ?? obj.description ?? obj.path ?? ''
  if (typeof pick === 'string' && pick) return trunc(pick)
  return trunc(JSON.stringify(obj))
}

function trunc(s: string, max = 80): string {
  const oneLine = s.replace(/\s+/g, ' ').trim()
  return oneLine.length > max ? oneLine.slice(0, max) + '…' : oneLine
}

function fmtDur(ms?: number): string {
  if (ms == null) return ''
  if (ms < 1000) return `${ms}ms`
  const s = Math.floor(ms / 1000)
  if (s < 60) return `${s}s`
  return `${Math.floor(s / 60)}m ${s % 60}s`
}

/**
 * 增量「事件 → 渲染项」构建器。长会话几千条事件，旧实现每次流式增量都全量重扫全数组、
 * 且渲染项对象全部重建（下游无从 memo，每条回答的 Markdown 每个增量帧都重解析）——
 * 首屏与流式卡顿的主因。这里尾部追加时只处理新增事件；被修改的渲染项 copy-on-write，
 * 未动的项保持对象身份，下游 memo(ChatItemView) 才能跳过重渲染。
 * 前缀变化（加载更早）或长度回退（WS 重连快照替换）时全量重建。
 * 输入约定：events 已按 seq 升序（ChatPanel 合并排序保证）。
 */
class ChatBuilder {
  private items: ChatItem[] = []
  private logs: ChatEvent[] = []
  private toolsById = new Map<string, number>() // toolUseId → items 下标
  private pendingTools: number[] = [] // 未配对的工具调用下标，旧数据无 toolUseId 时按序兜底
  // CAP-49 流式正文气泡下标：本轮 text_delta 原地累积的那一条（非流式执行体恒为 null）
  private streamIdx: number | null = null
  private seenLen = 0
  private seenLastSeq = -1
  private snapshot: { items: ChatItem[]; logs: ChatEvent[] } | null = null

  constructor(
    readonly taskSpec?: string,
    readonly taskAttachments?: ChatImageAttachment[],
  ) {
    if (taskSpec && taskSpec.trim()) {
      this.items.push(this.taskItem())
    }
  }

  /** 开场任务气泡（含 CAP-68 创建附件，与会话中消息的用户气泡同构展示） */
  private taskItem(): ChatItem {
    return {
      kind: 'user', key: 'task', text: this.taskSpec ?? '', isTask: true,
      attachments: this.taskAttachments?.length ? this.taskAttachments : undefined,
    }
  }

  apply(events: ChatEvent[]): { items: ChatItem[]; logs: ChatEvent[] } {
    const appendOnly =
      this.seenLen === 0 ||
      (events.length >= this.seenLen && events[this.seenLen - 1]?.seq === this.seenLastSeq)
    if (!appendOnly) {
      this.items =
        this.taskSpec && this.taskSpec.trim()
          ? [this.taskItem()]
          : []
      this.logs = []
      this.toolsById.clear()
      this.pendingTools = []
      this.streamIdx = null
      this.seenLen = 0
      this.seenLastSeq = -1
      this.snapshot = null
    }
    if (events.length === this.seenLen && this.snapshot) return this.snapshot
    if (events.length > this.seenLen) {
      // 本批次有改动先拷壳：push/replace 都落在新数组上，不污染已下发的 snapshot 引用
      this.items = [...this.items]
      this.logs = [...this.logs]
      for (let i = this.seenLen; i < events.length; i++) this.process(events[i])
      this.seenLen = events.length
      this.seenLastSeq = events[events.length - 1].seq
    }
    this.snapshot = { items: this.items, logs: this.logs }
    return this.snapshot
  }

  /** 流式气泡定稿（新提问/回合收口/报错/非 RUNNING 状态转移都会触发，气泡不能一直转） */
  private endStream() {
    if (this.streamIdx === null) return
    const cur = this.items[this.streamIdx]
    if (cur?.kind === 'assistant' && cur.streaming) {
      this.items[this.streamIdx] = { ...cur, streaming: false }
    }
    this.streamIdx = null
  }

  private process(ev: ChatEvent) {
    const items = this.items
    switch (ev.type) {
      case 'text_delta': {
        // 模型执行体逐段吐正文；CLI 未开 partial messages ⇒ 恒无此事件（AGENT 零影响）
        const delta = ev.content ?? ''
        if (!delta) break // 空增量不动：CLI 的 stream_event 会产空 content，别拿它开一个空气泡
        const cur = this.streamIdx !== null ? items[this.streamIdx] : undefined
        if (cur?.kind === 'assistant') {
          items[this.streamIdx!] = { ...cur, text: cur.text + delta, ts: ev.timestamp }
        } else {
          this.streamIdx = items.length
          items.push({ kind: 'assistant', key: `e${ev.seq}`, text: delta, streaming: true, ts: ev.timestamp })
        }
        break
      }
      case 'user': {
        this.endStream()
        // CAP-32：附件引用在 payload.attachments（只放 id/name/contentType）
        const attachments = (ev.payload?.attachments as ChatImageAttachment[] | undefined) ?? []
        const text = cleanUserText(ev.content ?? '')
        if (text || attachments.length > 0) {
          items.push({
            kind: 'user', key: `e${ev.seq}`, text,
            attachments: attachments.length > 0 ? attachments : undefined, ts: ev.timestamp,
          })
        }
        break
      }
      case 'assistant': {
        const text = cleanAssistantText(ev.content ?? '')
        if (!text) break
        const model = (ev.payload?.model as string) || undefined
        const turnSeq = typeof ev.payload?.turnSeq === 'number' ? ev.payload.turnSeq : undefined
        const cur = this.streamIdx !== null ? items[this.streamIdx] : undefined
        if (cur?.kind === 'assistant') {
          // 全量为准：直接覆盖流式气泡的正文（增量与全量相等 / 前缀 / 网关重发不一致，三种情况
          // 都收敛到这一条路径——否则会留下两个气泡或重复尾巴）
          items[this.streamIdx!] = {
            ...cur, text, streaming: false,
            model: model ?? cur.model, ts: ev.timestamp, turnSeq: turnSeq ?? cur.turnSeq,
          }
          this.streamIdx = null
          break
        }
        const lastIdx = items.length - 1
        const last = items[lastIdx]
        if (last?.kind === 'assistant') {
          items[lastIdx] = {
            ...last, text: `${last.text}\n\n${text}`,
            model: last.model ?? model, ts: ev.timestamp, turnSeq: last.turnSeq ?? turnSeq,
          }
        } else {
          items.push({ kind: 'assistant', key: `e${ev.seq}`, text, model, ts: ev.timestamp, turnSeq })
        }
        break
      }
      case 'tool_use': {
        const idx = items.length
        items.push({
          kind: 'tool',
          key: `e${ev.seq}`,
          name: (ev.payload?.name as string) || ev.content || 'tool',
          input: (ev.payload?.toolInput as string) || undefined,
          done: false,
          ts: ev.timestamp,
          seq: ev.seq,
          inputTrunc: Boolean(ev.payload?.previewTruncated),
        })
        const id = ev.payload?.toolUseId as string | undefined
        if (id) this.toolsById.set(id, idx)
        else this.pendingTools.push(idx)
        break
      }
      case 'tool_result': {
        const id = ev.payload?.toolUseId as string | undefined
        let idx = id !== undefined ? this.toolsById.get(id) : undefined
        if (idx === undefined && this.pendingTools.length > 0) idx = this.pendingTools.shift()
        const target = idx !== undefined ? items[idx] : undefined
        if (target?.kind === 'tool' && !target.done) {
          items[idx!] = {
            ...target, output: ev.content ?? '', isError: Boolean(ev.payload?.isError), done: true,
            resultSeq: ev.seq, outputTrunc: Boolean(ev.payload?.previewTruncated),
          }
        } else {
          // 找不到配对的调用（历史截断等），退化为独立结果块
          items.push({
            kind: 'tool', key: `e${ev.seq}`, name: '结果', output: ev.content ?? '',
            isError: Boolean(ev.payload?.isError), done: true, ts: ev.timestamp,
            seq: ev.seq, outputTrunc: Boolean(ev.payload?.previewTruncated),
          })
        }
        break
      }
      case 'result':
        this.endStream() // 回合收口：气泡定稿
        items.push({
          kind: 'result',
          key: `e${ev.seq}`,
          isError: Boolean(ev.payload?.isError),
          cost: (ev.payload?.cost as string) || undefined,
          durationMs: typeof ev.payload?.durationMs === 'number' ? (ev.payload.durationMs as number) : undefined,
        })
        break
      case 'state':
        // 非 RUNNING 的状态转移（终止/结束/回合完成）意味着这一轮不再产增量：
        // 被 kill 的会话只有 state、没有 result，不收口气泡会一直转圈
        if ((ev.payload?.state as string) !== 'RUNNING') this.endStream()
        if (ev.content) items.push({ kind: 'divider', key: `e${ev.seq}`, text: ev.content })
        break
      case 'permission_request':
        items.push({ kind: 'notice', key: `e${ev.seq}`, text: `请求授权：${ev.content ?? ''}`, ts: ev.timestamp })
        break
      case 'permission_result': {
        const p = ev.payload?.permission as string | undefined
        items.push({
          kind: 'notice', key: `e${ev.seq}`,
          text: p === 'allow' ? '已允许授权' : p === 'deny' ? '已拒绝授权' : (ev.content ?? ''),
          ts: ev.timestamp,
        })
        break
      }
      case 'error':
        this.endStream() // 报错即这一轮完了（随后一般有 result{isError}，但不指望它）
        items.push({ kind: 'error', key: `e${ev.seq}`, text: ev.content ?? 'unknown', ts: ev.timestamp })
        break
      case 'system':
      case 'log':
        this.logs.push(ev)
        break
      default:
        break
    }
  }
}

// ---------------- 组件 ----------------

export default function ChatStream({
  events,
  taskSpec,
  taskAttachments,
  model,
  speaker = 'Claude',
  maxHeight = 560,
  emptyText = '等待事件…',
  hasOlder = false,
  loadingOlder = false,
  onLoadOlder,
  onLoadFullEvent,
}: {
  events: ChatEvent[]
  taskSpec?: string
  /** CAP-68：创建会话时附带的附件（渲染在开场任务气泡；项目会话专用） */
  taskAttachments?: ChatImageAttachment[]
  model?: string
  /** 回答方名称：Agent 执行体是 Claude，模型执行体是端点名（CAP-49） */
  speaker?: string
  maxHeight?: number | string | null
  emptyText?: string
  /** 顶部「加载更早消息」：还有更早历史（终态会话 REST 分页翻页） */
  hasOlder?: boolean
  loadingOlder?: boolean
  onLoadOlder?: () => void
  /** 历史页事件被 payloadMax 截断时，展开工具卡片按 seq 补拉全文 */
  onLoadFullEvent?: (seq: number) => Promise<ChatEvent>
}) {
  const ref = useRef<HTMLDivElement>(null)
  const stickRef = useRef(true)
  // 增量构建器驻留 ref：taskSpec/附件变了（换了会话）才重建；apply 幂等，重复渲染不重复消费
  const builderRef = useRef<ChatBuilder | null>(null)
  if (
    !builderRef.current ||
    builderRef.current.taskSpec !== taskSpec ||
    builderRef.current.taskAttachments !== taskAttachments
  ) {
    builderRef.current = new ChatBuilder(taskSpec, taskAttachments)
  }
  const { items, logs } = builderRef.current.apply(events)

  // 「加载更早」发出时的 scrollHeight——prepend 后按高度差守住视口，不把用户拽动
  const anchorRef = useRef<number | null>(null)
  useEffect(() => {
    if (loadingOlder && ref.current) anchorRef.current = ref.current.scrollHeight
  }, [loadingOlder])

  // 用户贴近底部时跟随滚动；上翻阅读时不强拉
  useEffect(() => {
    const el = ref.current
    if (!el) return
    if (stickRef.current) {
      el.scrollTop = el.scrollHeight
    } else if (!loadingOlder && anchorRef.current != null) {
      el.scrollTop += el.scrollHeight - anchorRef.current
    }
    if (!loadingOlder) anchorRef.current = null
  }, [items, logs.length, loadingOlder])

  return (
    <div
      ref={ref}
      onScroll={(e) => {
        const el = e.currentTarget
        stickRef.current = el.scrollHeight - el.scrollTop - el.clientHeight < 60
      }}
      // maxHeight=null 表示由外层 flex 容器撑满（flex:1），否则按给定最大高度滚动
      style={maxHeight === null ? { flex: 1, minHeight: 0, overflow: 'auto', padding: '4px 8px' } : { maxHeight, overflow: 'auto', padding: '4px 8px' }}
    >
      {items.length === 0 && logs.length === 0 && (
        <Typography.Text type="secondary">{emptyText}</Typography.Text>
      )}
      {hasOlder && onLoadOlder && (
        <div style={{ textAlign: 'center', padding: '2px 0 8px' }}>
          <Button size="small" loading={loadingOlder} onClick={onLoadOlder}>
            加载更早消息
          </Button>
        </div>
      )}
      {items.map((item) => (
        <ChatItemView key={item.key} item={item} sessionModel={model} speaker={speaker} onLoadFullEvent={onLoadFullEvent} />
      ))}
      {logs.length > 0 && (
        <Collapse
          ghost
          items={[
            {
              key: 'logs',
              label: <Typography.Text type="secondary">过程日志（{logs.length} 条）</Typography.Text>,
              children: (
                <div className="chat-logs">
                  {logs.map((ev) => (
                    <div key={ev.seq}>
                      <span className="chat-logs-time">{fmtTime(new Date(ev.timestamp).toISOString())}</span>{' '}
                      {ev.content}
                    </div>
                  ))}
                </div>
              ),
            },
          ]}
        />
      )}
    </div>
  )
}

// memo 生效的前提：ChatBuilder 对未修改的渲染项保持对象身份（copy-on-write）——
// 流式增量帧只重渲染正文在变的那一条气泡，其余几百条（含各自的 Markdown）整批跳过
const ChatItemView = memo(function ChatItemView({ item, sessionModel, speaker, onLoadFullEvent }: {
  item: ChatItem
  sessionModel?: string
  speaker: string
  onLoadFullEvent?: (seq: number) => Promise<ChatEvent>
}) {
  switch (item.kind) {
    case 'user':
      return (
        <div className="chat-row chat-row-user">
          <div className="chat-bubble-user" title={item.ts ? fmtTime(new Date(item.ts).toISOString()) : undefined}>
            {item.isTask && <Tag color="geekblue" style={{ marginBottom: 4 }}>任务</Tag>}
            {item.text && <div style={{ whiteSpace: 'pre-wrap', wordBreak: 'break-word' }}>{item.text}</div>}
            {item.attachments && item.attachments.length > 0 && (
              <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginTop: item.text ? 8 : 0 }}>
                {item.attachments.map((a) =>
                  isImageAttachment(a.contentType) ? (
                    <Image
                      key={a.attachmentId}
                      src={attachmentRawUrl(a.attachmentId)}
                      alt={a.name ?? '图片附件'}
                      width={120}
                      style={{ objectFit: 'cover', borderRadius: 6 }}
                    />
                  ) : (
                    <a key={a.attachmentId} href={attachmentRawUrl(a.attachmentId)} download={a.name ?? true}>
                      📎 {a.name ?? a.attachmentId}
                    </a>
                  ),
                )}
              </div>
            )}
          </div>
        </div>
      )
    case 'assistant': {
      const m = item.model || sessionModel
      return (
        <div className="chat-row">
          <div className="chat-msg-head">
            <RobotOutlined style={{ color: '#1677ff' }} />
            <span style={{ fontWeight: 500 }}>{speaker}</span>
            {m && <Tag style={{ marginInlineEnd: 0 }}>{m}</Tag>}
            {item.streaming && <Loading3QuartersOutlined spin style={{ color: '#1677ff', fontSize: 12 }} />}
            <span className="chat-time">{fmtTime(new Date(item.ts).toISOString())}</span>
          </div>
          <AssistantBody text={item.text} streaming={item.streaming} />
        </div>
      )
    }
    case 'tool':
      return <ToolCard item={item} onLoadFullEvent={onLoadFullEvent} />
    case 'result':
      return (
        <div className="chat-result" style={{ color: item.isError ? '#cf1322' : '#389e0d' }}>
          {item.isError ? <CloseCircleFilled /> : <CheckCircleFilled />}
          <span>{item.isError ? '回合失败' : '回合完成'}</span>
          {item.cost && <span>· ${item.cost}</span>}
          {item.durationMs != null && <span>· {fmtDur(item.durationMs)}</span>}
        </div>
      )
    case 'divider':
      return (
        <div className="chat-divider">
          <span>{item.text}</span>
        </div>
      )
    case 'notice':
      return (
        <div className="chat-notice">
          <LockOutlined style={{ marginRight: 6 }} />
          {item.text}
          <span className="chat-time" style={{ marginLeft: 8 }}>{fmtTime(new Date(item.ts).toISOString())}</span>
        </div>
      )
    case 'error':
      return <div className="chat-error">{item.text}</div>
    default:
      return null
  }
})

/**
 * 回答正文。独立组件是为了能放 hook：ChatItemView 是个大 switch，在 case 里调 hook 会违反
 * hook 规则。流式期间正文每 ~120ms 变一次，useDeferredValue 让 React 跳过中间帧——长回答
 * 反复重解析 Markdown 才是真的卡（气泡内容本身是原地累积的，不是每次重建）。
 */
// GFM 表格配横向滚动容器（样式复用 .doc-md 全局规则），窄屏不撑破气泡
const CHAT_MD_COMPONENTS: Components = {
  table: ({ node, ...props }) => {
    void node
    return (
      <div className="md-table-wrap">
        <table {...props} />
      </div>
    )
  },
}

function AssistantBody({ text, streaming }: { text: string; streaming?: boolean }) {
  const deferred = useDeferredValue(text)
  return (
    <div className="doc-md chat-md">
      {/* remark-gfm：表格/删除线等 GFM 扩展，与全站 Markdown.tsx 阅读口径一致 */}
      <ReactMarkdown remarkPlugins={[remarkGfm]} components={CHAT_MD_COMPONENTS}>{deferred}</ReactMarkdown>
      {streaming && <span className="chat-cursor" />}
    </div>
  )
}

function ToolCard({ item, onLoadFullEvent }: {
  item: ToolItem
  onLoadFullEvent?: (seq: number) => Promise<ChatEvent>
}) {
  const [open, setOpen] = useState(false)
  // 历史页 payloadMax 截断的输入/输出，首次展开时按 seq 补拉全文（本地覆盖，不回写 builder）
  const [full, setFull] = useState<{ input?: string; output?: string } | null>(null)
  const [loadingFull, setLoadingFull] = useState(false)

  const toggle = () => {
    const next = !open
    setOpen(next)
    if (!next || full || (!item.inputTrunc && !item.outputTrunc) || !onLoadFullEvent) return
    setLoadingFull(true)
    const loadInput =
      item.inputTrunc && item.seq != null ? onLoadFullEvent(item.seq) : Promise.resolve(null)
    const resultSeq = item.resultSeq ?? item.seq
    const loadOutput =
      item.outputTrunc && resultSeq != null ? onLoadFullEvent(resultSeq) : Promise.resolve(null)
    Promise.all([loadInput, loadOutput])
      .then(([useEv, resultEv]) => {
        setFull({
          input: useEv ? ((useEv.payload?.toolInput as string) || undefined) : undefined,
          output: resultEv ? (resultEv.content ?? undefined) : undefined,
        })
      })
      .catch((e) => showError(e, '加载完整内容失败'))
      .finally(() => setLoadingFull(false))
  }

  const input = full?.input ?? item.input
  const output = full?.output ?? item.output
  const summary = toolSummary(input)
  let prettyInput = input ?? ''
  try {
    prettyInput = JSON.stringify(JSON.parse(prettyInput), null, 2)
  } catch {
    /* 非 JSON 原文展示 */
  }
  return (
    <div className={`chat-tool${item.isError ? ' chat-tool-err' : ''}`}>
      <div className="chat-tool-head" onClick={toggle}>
        <ToolOutlined style={{ color: '#722ed1' }} />
        <span style={{ fontWeight: 500 }}>{item.name}</span>
        {summary && (
          <Typography.Text type="secondary" style={{ fontSize: 12 }} ellipsis>
            {summary}
          </Typography.Text>
        )}
        <span style={{ marginLeft: 'auto', display: 'inline-flex', alignItems: 'center', gap: 6 }}>
          {item.done ? (
            item.isError ? (
              <CloseCircleFilled style={{ color: '#cf1322' }} />
            ) : (
              <CheckCircleFilled style={{ color: '#52c41a' }} />
            )
          ) : (
            <Loading3QuartersOutlined spin style={{ color: '#1677ff' }} />
          )}
          <DownOutlined rotate={open ? 180 : 0} style={{ fontSize: 10, color: '#8c8c8c' }} />
        </span>
      </div>
      {open && (
        <div className="chat-tool-body">
          {loadingFull && (
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              <Loading3QuartersOutlined spin style={{ marginRight: 6 }} />
              加载完整内容…
            </Typography.Text>
          )}
          {prettyInput && (
            <>
              <div className="chat-tool-label">输入</div>
              <pre>{prettyInput}</pre>
            </>
          )}
          {output != null && output !== '' && (
            <>
              <div className="chat-tool-label">输出</div>
              <pre>{output}</pre>
            </>
          )}
        </div>
      )}
    </div>
  )
}
