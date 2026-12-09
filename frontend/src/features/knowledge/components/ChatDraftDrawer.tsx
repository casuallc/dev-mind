// CAP-119 FR-20 对话转草稿：选择自己的问答会话 → 勾选消息 → 填写确认后的结论 → 转知识草稿。
// 草稿恒为「待核实」（无原文证据），溯源（会话 ID + 所选消息序号）写入修订，详情页可回溯原消息。
import { useEffect, useState } from 'react'
import {
  Button,
  Checkbox,
  Drawer,
  Empty,
  Form,
  Input,
  Select,
  Space,
  Spin,
  Tag,
  Typography,
  message,
} from 'antd'
import {
  createChatDraft,
  getChatTranscript,
  getClassifications,
  listChatTranscripts,
} from '../api'
import type {
  ChatDraftRequest,
  ChatTranscript,
  ChatTranscriptSummary,
  Classifications,
  ItemRevisionView,
} from '../types'
import { showError } from '../../../shared/utils/showError'
import { fmtTime } from '../../../shared/utils/format'
import { DRAWER_SCREEN } from '../../../shared/utils/overlay'

interface Props {
  open: boolean
  onClose: () => void
  onSaved?: (detail: ItemRevisionView | null) => void
}

interface FormValues {
  title: string
  conclusion: string
  applicabilitySummary?: string
  businessDomains?: string[]
  primaryBusinessDomain?: string
  contentTypes?: string[]
  primaryContentType?: string
}

export default function ChatDraftDrawer({ open, onClose, onSaved }: Props) {
  const [form] = Form.useForm<FormValues>()
  const [summaries, setSummaries] = useState<ChatTranscriptSummary[]>([])
  const [loadingList, setLoadingList] = useState(false)
  const [chatId, setChatId] = useState<string | null>(null)
  const [transcript, setTranscript] = useState<ChatTranscript | null>(null)
  const [loadingTranscript, setLoadingTranscript] = useState(false)
  const [selectedSeqs, setSelectedSeqs] = useState<number[]>([])
  const [classifications, setClassifications] = useState<Classifications>({
    businessDomains: [],
    contentTypes: [],
  })
  const [saving, setSaving] = useState(false)

  const businessDomains = Form.useWatch('businessDomains', form) ?? []
  const contentTypes = Form.useWatch('contentTypes', form) ?? []

  useEffect(() => {
    if (!open) return
    setChatId(null)
    setTranscript(null)
    setSelectedSeqs([])
    form.resetFields()
    setLoadingList(true)
    listChatTranscripts()
      .then(setSummaries)
      .catch((e) => showError(e, '加载问答会话清单失败'))
      .finally(() => setLoadingList(false))
    getClassifications()
      .then(setClassifications)
      .catch(() => undefined)
  }, [open, form])

  const selectChat = (id: string) => {
    setChatId(id)
    setSelectedSeqs([])
    setLoadingTranscript(true)
    getChatTranscript(id)
      .then((t) => {
        setTranscript(t)
        if (!form.getFieldValue('title')) {
          form.setFieldValue('title', t.title || undefined)
        }
      })
      .catch((e) => {
        setTranscript(null)
        showError(e, '加载对话流水失败')
      })
      .finally(() => setLoadingTranscript(false))
  }

  const toggleSeq = (seq: number, checked: boolean) => {
    setSelectedSeqs((prev) =>
      checked ? [...prev, seq].sort((a, b) => a - b) : prev.filter((s) => s !== seq),
    )
  }

  /** 把所选消息正文拼进结论输入框（确认后即为「已确认结论」）。 */
  const fillConclusion = () => {
    if (!transcript || selectedSeqs.length === 0) return
    const picked = transcript.messages
      .filter((m) => selectedSeqs.includes(m.seq))
      .map((m) => `${m.type === 'user' ? '问' : '答'}：${m.content}`)
      .join('\n\n')
    const current = form.getFieldValue('conclusion') ?? ''
    form.setFieldValue('conclusion', current ? `${current}\n\n${picked}` : picked)
  }

  const save = async () => {
    let v: FormValues
    try {
      v = await form.validateFields()
    } catch {
      return
    }
    if (!chatId || selectedSeqs.length === 0) {
      message.warning('请先选择会话并勾选至少一条消息')
      return
    }
    const body: ChatDraftRequest = {
      chatId,
      seqs: selectedSeqs,
      title: v.title.trim(),
      conclusion: v.conclusion,
      applicabilitySummary: v.applicabilitySummary,
      businessDomains: v.businessDomains ?? [],
      primaryBusinessDomain: v.primaryBusinessDomain,
      contentTypes: v.contentTypes ?? [],
      primaryContentType: v.primaryContentType,
    }
    setSaving(true)
    try {
      const detail = await createChatDraft(body)
      const created =
        detail.revisions.find((r) => r.revisionNo === detail.item.latestRevisionNo) ?? null
      message.success('草稿已创建：标记待核实，补充原文证据后才能发布')
      onSaved?.(created)
      onClose()
    } catch (e) {
      showError(e, '对话转草稿失败')
    } finally {
      setSaving(false)
    }
  }

  return (
    <Drawer
      title="对话转草稿"
      width={DRAWER_SCREEN}
      open={open}
      destroyOnHidden
      onClose={onClose}
      footer={
        <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
          <Button onClick={onClose} disabled={saving}>
            取消
          </Button>
          <Button type="primary" loading={saving} onClick={save}>
            转为草稿
          </Button>
        </Space>
      }
    >
      <Typography.Paragraph type="secondary">
        从自己的问答会话中勾选有沉淀价值的消息，确认结论后转为知识草稿；草稿保留来源会话与所选消息序号，
        可在详情中回溯原消息。无原文证据的草稿标记「待核实」，补证后才能发布。
      </Typography.Paragraph>
      <Form form={form} layout="vertical">
        <Form.Item label="来源会话" required>
          <Select
            showSearch
            optionFilterProp="label"
            loading={loadingList}
            value={chatId ?? undefined}
            placeholder="选择自己的问答会话"
            onChange={selectChat}
            options={summaries.map((s) => ({
              value: s.id,
              label: `${s.title || s.id}（${fmtTime(s.createdAt)}）`,
            }))}
            notFoundContent={
              <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无可用的问答会话" />
            }
            style={{ width: '100%' }}
          />
        </Form.Item>

        {chatId && (
          <Spin spinning={loadingTranscript}>
            <Typography.Title level={5}>选择消息（{selectedSeqs.length} 条已选）</Typography.Title>
            <div
              style={{
                border: '1px solid #f0f0f0',
                borderRadius: 6,
                padding: 8,
                maxHeight: 320,
                overflowY: 'auto',
                marginBottom: 16,
              }}
            >
              {transcript && transcript.messages.length === 0 && (
                <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="该会话没有可读的对话消息" />
              )}
              {transcript?.messages.map((m) => (
                <div key={m.seq} style={{ display: 'flex', gap: 8, padding: '4px 0' }}>
                  <Checkbox
                    checked={selectedSeqs.includes(m.seq)}
                    onChange={(e) => toggleSeq(m.seq, e.target.checked)}
                  />
                  <Tag color={m.type === 'user' ? 'blue' : 'green'} style={{ flex: 'none' }}>
                    {m.type === 'user' ? '问' : '答'} #{m.seq}
                  </Tag>
                  <Typography.Paragraph
                    ellipsis={{ rows: 3, expandable: true, symbol: '展开' }}
                    style={{ marginBottom: 0, whiteSpace: 'pre-wrap' }}
                  >
                    {m.content}
                  </Typography.Paragraph>
                </div>
              ))}
            </div>
          </Spin>
        )}

        <Form.Item
          name="title"
          label="条目标题"
          rules={[{ required: true, message: '请填写条目标题' }, { max: 500 }]}
        >
          <Input placeholder="如：Runner 升级后需重启服务" />
        </Form.Item>
        <Form.Item
          name="conclusion"
          label="结构化结论（已确认）"
          rules={[{ required: true, message: '请填写确认后的结论' }]}
          extra={
            <Button
              size="small"
              type="link"
              style={{ padding: 0 }}
              disabled={selectedSeqs.length === 0}
              onClick={fillConclusion}
            >
              将所选消息正文填入结论
            </Button>
          }
        >
          <Input.TextArea rows={6} placeholder="确认后的知识结论正文" />
        </Form.Item>
        <Form.Item name="applicabilitySummary" label="适用性摘要">
          <Input.TextArea rows={2} placeholder="一句话说明适用范围（可选）" />
        </Form.Item>

        <div style={{ display: 'flex', gap: 12 }}>
          <Form.Item name="businessDomains" label="业务领域" style={{ flex: 1 }}>
            <Select
              mode="multiple"
              allowClear
              options={classifications.businessDomains.map((c) => ({
                value: c.code,
                label: `${c.name}（${c.code}）`,
              }))}
            />
          </Form.Item>
          <Form.Item name="primaryBusinessDomain" label="主业务领域" style={{ flex: 1 }}>
            <Select
              allowClear
              placeholder="发布必填"
              options={businessDomains.map((c) => ({ value: c, label: c }))}
            />
          </Form.Item>
        </div>
        <div style={{ display: 'flex', gap: 12 }}>
          <Form.Item name="contentTypes" label="知识内容类型" style={{ flex: 1 }}>
            <Select
              mode="multiple"
              allowClear
              options={classifications.contentTypes.map((c) => ({
                value: c.code,
                label: `${c.name}（${c.code}）`,
              }))}
            />
          </Form.Item>
          <Form.Item name="primaryContentType" label="主内容类型" style={{ flex: 1 }}>
            <Select
              allowClear
              placeholder="发布必填"
              options={contentTypes.map((c) => ({ value: c, label: c }))}
            />
          </Form.Item>
        </div>
      </Form>
    </Drawer>
  )
}
