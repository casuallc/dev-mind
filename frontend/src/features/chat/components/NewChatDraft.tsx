// 新问答草稿态：输入框直接开问——首条消息即开场提问，发送即创建问答。
// 高级选项：场景（CAP-33）/执行节点/模型/权限模式（无项目/仓库，与项目会话完全分开），收进 Popover。
// CAP-32 FR-10：输入区支持 Ctrl+V 粘贴图片（入队即上传附件库，首条消息随创建带图，
// 仅智能体执行体；模型执行体不支持图片输入）。
import { useEffect, useMemo, useState } from 'react'
import { Alert, Badge, Button, Empty, Form, Image, Input, Popover, Select, Space, message } from 'antd'
import { CloseOutlined, SendOutlined, SettingOutlined } from '@ant-design/icons'
import { createChat } from '../api'
import type { ChatSummary } from '../types'
import { listAgentNodes } from '../../agent/api'
import type { AgentNode } from '../../agent/types'
import { listScenarios } from '../../scenarios/api'
import type { Scenario } from '../../scenarios/types'
import { listModelEndpoints } from '../../model/api'
import type { ModelEndpoint } from '../../model/types'
import ModelEndpointSelect from './ModelEndpointSelect'
import { uploadAttachment, type AttachmentView } from '../../../shared/attachments/api'
import { CHAT_UPLOAD_TAG } from '../../../shared/attachments/sourceTags'
import { attachmentRawUrl } from '../../../shared/attachments/url'
import { clipboardFiles } from '../../../shared/attachments/paste'
import { showError } from '../../../shared/utils/showError'

const DEFAULTS = { permissionMode: 'acceptEdits', executor: 'AGENT' }

export default function NewChatDraft({
  onCreated,
  onCancel,
}: {
  onCreated: (c: ChatSummary) => void
  /** 有可选问答时提供「取消」返回选中态 */
  onCancel?: () => void
}) {
  const [form] = Form.useForm()
  const [agentNodes, setAgentNodes] = useState<AgentNode[]>([])
  const [scenarios, setScenarios] = useState<Scenario[]>([])
  const [endpoints, setEndpoints] = useState<ModelEndpoint[]>([])
  const [text, setText] = useState('')
  const [creating, setCreating] = useState(false)
  const [optionsOpen, setOptionsOpen] = useState(false)
  // CAP-32 FR-10：待发送图片（入队即上传附件库，创建时只带引用）
  const [pendingImages, setPendingImages] = useState<AttachmentView[]>([])
  const [uploading, setUploading] = useState(0)
  // preserve:true 必带：高级选项的 Form 住在 destroyOnHidden 的 Popover 里，弹层一关字段就卸载，
  // 默认口径（只取已注册字段）会看着像"什么都没选"——徽标点会灭、条件字段会闪回默认视图
  const values = Form.useWatch([], { form, preserve: true }) ?? {}
  const isModel = values.executor === 'MODEL'

  // 只有 active 的 CHAT 端点能用于问答；一个都没有就不让选模型执行体（选了指望着 409 更糟）
  const chatEndpoints = useMemo(
    () => endpoints.filter((e) => e.kind === 'CHAT' && e.status === 'active'),
    [endpoints],
  )
  const hasDefaultChat = chatEndpoints.some((e) => e.isDefault)

  useEffect(() => {
    listAgentNodes()
      .then(setAgentNodes)
      .catch(() => undefined)
    listScenarios(true)
      .then(setScenarios)
      .catch(() => undefined)
    listModelEndpoints()
      .then(setEndpoints)
      .catch(() => undefined)
  }, [])

  // 预选平台默认对话端点：创建时会把它钉住（与留空走默认等价，但用户看得见用的是哪个）
  useEffect(() => {
    if (chatEndpoints.length === 0) return
    const def = chatEndpoints.find((e) => e.isDefault)
    if (def) form.setFieldValue('modelEndpointId', def.id)
  }, [chatEndpoints, form])

  // 有任意非默认选项时给入口加徽标点
  const hasCustomOptions = useMemo(
    () =>
      Boolean(
        values.model ||
          values.scenarioCode ||
          values.agentNodeId ||
          values.executor === 'MODEL' ||
          (values.permissionMode && values.permissionMode !== DEFAULTS.permissionMode),
      ),
    [values],
  )

  // 带图后切到模型执行体：模型链路不支持图片，清掉待发送图片并提示（免得发送时被静默丢掉）
  useEffect(() => {
    if (isModel && pendingImages.length > 0) {
      setPendingImages([])
      message.warning('模型执行体不支持图片输入，已移除待发送图片')
    }
  }, [isModel, pendingImages.length])

  // CAP-32 FR-10：Ctrl+V 粘贴图片（截图占位名自动改名）。问答链路只支持图片附件——
  // 粘贴板里的非图片文件直接忽略；模型执行体不支持图片输入，提前提示不白传
  const onPaste = (e: React.ClipboardEvent) => {
    const files = clipboardFiles(e)
    if (files.length === 0) return
    e.preventDefault()
    if (isModel) {
      message.warning('模型执行体不支持图片输入：需要读图请改用智能体（Agent）执行体')
      return
    }
    for (const file of files) {
      if (!file.type.startsWith('image/')) {
        message.warning(`问答首条仅支持图片，已忽略：${file.name}`)
        continue
      }
      setUploading((n) => n + 1)
      uploadAttachment(file, file.name, 'PRIVATE', undefined, undefined, CHAT_UPLOAD_TAG)
        .then((v) => setPendingImages((prev) => [...prev, v]))
        .catch((err) => showError(err, '图片上传失败'))
        .finally(() => setUploading((n) => n - 1))
    }
  }

  const onSend = async () => {
    const t = text.trim()
    if (!t || creating || uploading > 0) return
    // 模型执行体下 Agent 专有字段一个都不发：后端对这些字段是"有值即 400"（不静默忽略），
    // 界面上也藏起来了——别让隐藏字段把创建打回
    if (isModel && chatEndpoints.length === 0) {
      message.warning('暂无可用对话端点：请先在「后台 → 模型接入」登记 kind=CHAT 的端点')
      return
    }
    setCreating(true)
    try {
      // 取值必须 getFieldsValue(true)（取整个 store，含已卸载字段）：高级选项的 Form 住在
      // destroyOnHidden 的 Popover 里，用户点一下输入框弹层就关、字段随之卸载——无参
      // getFieldsValue 只回"已注册字段"，这时会把执行体/节点等选项静默丢光，
      // 表现就是"选了模型执行体，建的还是 runner 问答"（无值即回落后端默认）。
      const v = form.getFieldsValue(true)
      const model = v.executor === 'MODEL'
      const c = await createChat({
        message: t,
        executor: model ? 'MODEL' : undefined,
        modelEndpointId: model ? v.modelEndpointId || undefined : undefined,
        model: model ? undefined : v.model || undefined,
        permissionMode: model ? undefined : v.permissionMode || undefined,
        agentNodeId: model ? undefined : v.agentNodeId || undefined,
        scenarioCode: model ? undefined : v.scenarioCode || undefined,
        // CAP-32 FR-10：首条带图（仅 AGENT；模型执行体粘贴入口已拦，这里双保险不下发）
        images:
          !model && pendingImages.length > 0
            ? pendingImages.map((v) => ({
                attachmentId: v.attachmentId,
                name: v.originalName,
                contentType: v.contentType,
              }))
            : undefined,
      })
      message.success(`问答已创建：${c.id}`)
      setText('')
      setPendingImages([])
      form.resetFields()
      onCreated(c)
    } catch (e) {
      showError(e, '创建失败')
    } finally {
      setCreating(false)
    }
  }

  const optionsForm = (
    <div style={{ width: 380, maxHeight: '70vh', overflowY: 'auto', paddingRight: 4 }}>
      <Form form={form} layout="vertical" size="small" initialValues={DEFAULTS}>
        <Form.Item
          label="执行体"
          name="executor"
          extra={
            isModel
              ? '服务端直连对话端点（本平台已接入的模型）：免 runner 节点、流式输出可中断；无工具/文件能力'
              : '在 runner 节点上跑 claude CLI：可用工具、读写文件、跑命令'
          }
          style={{ marginBottom: 12 }}
        >
          <Select
            options={[
              { value: 'AGENT', label: '智能体（Agent · claude CLI）' },
              {
                value: 'MODEL',
                label: '模型（直连对话端点）',
                disabled: chatEndpoints.length === 0,
              },
            ]}
          />
        </Form.Item>
        {isModel && (
          <>
            {chatEndpoints.length === 0 && (
              <Alert
                type="warning"
                showIcon
                style={{ marginBottom: 12 }}
                message="暂无可用对话端点"
                description="请先在「后台 → 模型接入」登记 kind=CHAT 的端点（并设为平台默认），或改用智能体执行体。"
              />
            )}
            <Form.Item
              label="对话端点"
              name="modelEndpointId"
              extra={
                hasDefaultChat
                  ? '留空 = 平台默认对话端点；创建时钉住该端点，日后改默认不影响这个问答'
                  : '平台尚未设置默认对话端点：必须显式选一个（后台 → 模型接入 里可设为默认）'
              }
              style={{ marginBottom: 12 }}
            >
              <ModelEndpointSelect endpoints={chatEndpoints} />
            </Form.Item>
          </>
        )}
        {!isModel && (
          <>
            <Form.Item
              label="场景"
              name="scenarioCode"
              extra="场景骨架包裹首条提问，并注入其绑定的 skills/文档；PROJECT 场景按该项目身份装配"
              style={{ marginBottom: 12 }}
            >
              <Select
                allowClear
                placeholder="（可选）选择场景"
                options={scenarios.map((s) => ({
                  value: s.code,
                  label: `${s.name}${s.scope === 'PROJECT' ? '（项目）' : ''}`,
                }))}
                notFoundContent="暂无可用场景（后台 → 场景 创建）"
              />
            </Form.Item>
            <Form.Item
              label="执行节点"
              name="agentNodeId"
              extra="留空 = 平台默认节点；无默认则创建失败"
              style={{ marginBottom: 12 }}
            >
              <Select
                placeholder="跟随默认（平台默认节点）"
                allowClear
                options={agentNodes
                  .filter((n) => n.status === 'ONLINE')
                  .map((n) => ({
                    value: String(n.id),
                    label: `${n.name} (${n.os ?? '远程节点'})${n.isDefault ? ' · 平台默认' : ''}`,
                  }))}
                notFoundContent="暂无在线节点（后台 → Agent 节点 注册）"
              />
            </Form.Item>
            <Form.Item
              label="CLI 模型名"
              name="model"
              extra="传给 claude 的模型名；留空使用全局默认"
              style={{ marginBottom: 12 }}
            >
              <Input placeholder="留空使用全局默认模型" />
            </Form.Item>
            <Form.Item label="权限模式" name="permissionMode" style={{ marginBottom: 0 }}>
              <Select
                options={[
                  { value: 'acceptEdits', label: 'acceptEdits（默认）' },
                  { value: 'default', label: 'default（需要授权）' },
                  { value: 'bypassPermissions', label: 'bypassPermissions（全放）' },
                  { value: 'plan', label: 'plan（只读规划）' },
                ]}
              />
            </Form.Item>
          </>
        )}
      </Form>
    </div>
  )

  return (
    <div style={{ flex: 1, display: 'flex', flexDirection: 'column', minHeight: 420 }}>
      <div style={{ flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
        <Empty
          description={
            <>
              新问答——在下方输入问题，发送即开始对话。
              <br />
              纯问答不关联项目/仓库；默认由 runner 节点上的 claude 回答，
              在「高级选项」里可改选已接入的对话模型（免节点、流式输出）。
            </>
          }
        />
      </div>
      <div style={{ border: '1px solid #d9d9d9', borderRadius: 8, padding: 12 }} onPaste={onPaste}>
        {/* CAP-32 FR-10：待发送图片缩略图横条（与对话内输入区同款） */}
        {pendingImages.length > 0 && (
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginBottom: 8 }}>
            {pendingImages.map((img) => (
              <div key={img.attachmentId} style={{ position: 'relative' }}>
                <Image
                  src={attachmentRawUrl(img.attachmentId)}
                  alt={img.originalName}
                  width={56}
                  height={56}
                  style={{ objectFit: 'cover', borderRadius: 6, border: '1px solid #f0f0f0' }}
                />
                <Button
                  size="small"
                  type="text"
                  icon={<CloseOutlined />}
                  style={{ position: 'absolute', top: -6, right: -6, background: '#fff', boxShadow: '0 0 2px rgba(0,0,0,0.2)' }}
                  onClick={() =>
                    setPendingImages((prev) => prev.filter((p) => p.attachmentId !== img.attachmentId))
                  }
                />
              </div>
            ))}
          </div>
        )}
        <Input.TextArea
          autoSize={{ minRows: 3, maxRows: 8 }}
          variant="borderless"
          value={text}
          placeholder={
            isModel
              ? '例如：解释一下 Spring 虚拟线程的调度模型。Enter 发送 / Shift+Enter 换行…'
              : '例如：解释一下 Spring 虚拟线程的调度模型。Enter 发送 / Shift+Enter 换行，可 Ctrl+V 粘贴图片…'
          }
          onChange={(e) => setText(e.target.value)}
          onPressEnter={(e) => {
            if (!e.shiftKey) {
              e.preventDefault()
              onSend()
            }
          }}
        />
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginTop: 4 }}>
          <Space>
            <Popover
              content={optionsForm}
              trigger="click"
              open={optionsOpen}
              onOpenChange={setOptionsOpen}
              placement="topLeft"
              destroyOnHidden
            >
              <Badge dot={hasCustomOptions}>
                <Button size="small" icon={<SettingOutlined />}>
                  高级选项
                </Button>
              </Badge>
            </Popover>
            {onCancel && (
              <Button size="small" type="text" onClick={onCancel}>
                取消
              </Button>
            )}
          </Space>
          <Button
            type="primary"
            icon={<SendOutlined />}
            loading={creating}
            disabled={!text.trim() || uploading > 0}
            onClick={onSend}
          >
            发送
          </Button>
        </div>
      </div>
    </div>
  )
}
