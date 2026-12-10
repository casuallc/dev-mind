// 新会话草稿态：输入框直接开聊——首条消息即 taskSpec，发送即创建会话。
// CAP-31：会话固定归属「当前项目」（侧边栏顶部切换，不再可选）；
// 高级选项（仓库多选/节点/需求/工作单元/模板/模型/权限模式）收进 Popover，有非默认值时 Badge 点缀。
// CAP-68：附件区（回形针上传任意文件，chips 横条可移除）——创建即带附件，随上下文包
// inputs 物化到工作区 .devmind/input/attachments/，agent 起手即可 Read。
// CAP-68 FR-07 补充：输入区支持 Ctrl+V 直接粘贴图片/文件（截图占位名自动改名）；
// 图片附件以缩略图横条展示，非图片仍是 chips。
import { useEffect, useMemo, useRef, useState } from 'react'
import { Badge, Button, Empty, Form, Image, Input, Popover, Select, Space, Tag, message } from 'antd'
import { CloseOutlined, FileOutlined, PaperClipOutlined, SendOutlined, SettingOutlined } from '@ant-design/icons'
import { createSession } from '../api'
import type { SessionSummary } from '../types'
import { useSessionOptionData } from '../hooks/useSessionOptionData'
import { useCurrentProject } from '../../../app/useCurrentProject'
import { isImageAttachment, uploadAttachment, type AttachmentView } from '../../../shared/attachments/api'
import { SESSION_UPLOAD_TAG } from '../../../shared/attachments/sourceTags'
import { attachmentRawUrl } from '../../../shared/attachments/url'
import { clipboardFiles } from '../../../shared/attachments/paste'
import { showError } from '../../../shared/utils/showError'

const DEFAULTS = { permissionMode: 'acceptEdits' }

export default function NewSessionDraft({
  projectId: fixedProjectId,
  onCreated,
  onCancel,
}: {
  /** 锁定项目（如 /worklog/sessions 锁定 WORKLOG 空间）；不传则跟随当前项目切换器 */
  projectId?: string
  onCreated: (s: SessionSummary) => void
  /** 有可选会话时提供「取消」返回选中态 */
  onCancel?: () => void
}) {
  const [form] = Form.useForm()
  // ProjectContextGate 保证 /sessions 必有当前项目；锁定项目时以 fixedProjectId 为准
  const { projectId, project } = useCurrentProject(fixedProjectId)
  // CAP-41：WORKLOG 项目会话无仓库/需求/节点语义（亲和节点锁定、runner 持久工作区），裁剪高级选项
  const worklog = project?.kind === 'WORKLOG'
  const { scenarios, agentNodes, repos, requirements, workItems } = useSessionOptionData(form, projectId)
  const [text, setText] = useState('')
  const [creating, setCreating] = useState(false)
  const [optionsOpen, setOptionsOpen] = useState(false)
  // CAP-68：待带附件（入队即上传附件库，创建时只带 id 列表）
  const [pendingAttachments, setPendingAttachments] = useState<AttachmentView[]>([])
  const [uploading, setUploading] = useState(0)
  const fileInputRef = useRef<HTMLInputElement>(null)
  // preserve:true 必带：高级选项的 Form 住在 destroyOnHidden 的 Popover 里，弹层一关字段就卸载，
  // 默认口径（只取已注册字段）会看着像"什么都没选"——徽标点会灭
  const values = Form.useWatch([], { form, preserve: true }) ?? {}

  // 仓库默认勾主库；执行节点预填项目默认节点（可改/清除）
  const defaultRepoIds = useMemo(() => repos.filter((r) => r.primary).map((r) => r.id), [repos])
  useEffect(() => {
    if (!form.isFieldTouched('repoIds') && defaultRepoIds.length > 0) {
      form.setFieldsValue({ repoIds: defaultRepoIds })
    }
  }, [defaultRepoIds, form])
  useEffect(() => {
    if (project?.agentNodeId) {
      form.setFieldsValue({ agentNodeId: project.agentNodeId })
    }
  }, [project, form])

  // 有任意非默认选项时给入口加徽标点
  const hasCustomOptions = useMemo(
    () =>
      Boolean(
        values.model ||
          values.scenarioCode ||
          (values.agentNodeId && values.agentNodeId !== project?.agentNodeId) ||
          values.requiredLabels ||
          values.requirementId ||
          values.workItemId ||
          (values.permissionMode && values.permissionMode !== DEFAULTS.permissionMode) ||
          (values.repoIds &&
            JSON.stringify([...values.repoIds].sort()) !== JSON.stringify([...defaultRepoIds].sort())),
      ),
    [values, defaultRepoIds, project],
  )

  // CAP-68：附件入队即上传（创建时只带 id 列表，随上下文包物化到工作区）
  const addAttachments = (files: Iterable<File>) => {
    for (const file of files) {
      setUploading((n) => n + 1)
      uploadAttachment(file, file.name, 'PRIVATE', undefined, undefined, SESSION_UPLOAD_TAG)
        .then((v) => setPendingAttachments((prev) => [...prev, v]))
        .catch((e) => showError(e, '附件上传失败'))
        .finally(() => setUploading((n) => n - 1))
    }
  }

  const onSend = async () => {
    const t = text.trim()
    if (!t || creating || !projectId) return
    setCreating(true)
    try {
      // 取值必须 getFieldsValue(true)（取整个 store，含已卸载字段）：高级选项的 Form 住在
      // destroyOnHidden 的 Popover 里，用户点一下输入框弹层就关、字段随之卸载——无参
      // getFieldsValue 只回"已注册字段"，仓库/需求/工作单元/节点/场景/模型全被静默丢光
      //（大部分被后端默认值兜住，需求与工作单元这类关联是真丢）。
      const v = form.getFieldsValue(true)
      const s = await createSession({
        taskSpec: t,
        scenarioCode: v.scenarioCode || undefined,
        model: v.model || undefined,
        permissionMode: v.permissionMode || undefined,
        projectId,
        // CAP-41：WORKLOG 项目不带仓库/需求/节点字段（后端按 kind 走 worklog 工作区）
        requirementId: worklog ? undefined : v.requirementId || undefined,
        workItemId: worklog ? undefined : v.workItemId || undefined,
        agentNodeId: worklog ? undefined : v.agentNodeId || undefined,
        requiredLabels: worklog ? undefined : v.requiredLabels?.trim() || undefined,
        repoIds: worklog ? undefined : v.repoIds?.length ? v.repoIds : undefined,
        attachmentIds: pendingAttachments.length ? pendingAttachments.map((a) => a.attachmentId) : undefined,
      })
      message.success(`会话已创建：${s.id}`)
      setText('')
      setPendingAttachments([])
      form.resetFields()
      onCreated(s)
    } catch (e) {
      showError(e, '创建失败')
    } finally {
      setCreating(false)
    }
  }

  const optionsForm = (
    <div style={{ width: 380 }}>
      <Form form={form} layout="vertical" size="small" initialValues={DEFAULTS}>
        {!worklog && (
        <>
        <Form.Item
          label="关联仓库"
          name="repoIds"
          extra="会话在这些仓库的 worktree 中工作；多库时聚合到一个目录（claude 在聚合根运行，各库为子目录）"
          style={{ marginBottom: 12 }}
        >
          <Select
            mode="multiple"
            options={repos.map((r) => ({
              value: r.id,
              label: `${r.name}${r.primary ? '（主库）' : ''}`,
            }))}
            placeholder="默认主库"
            notFoundContent="当前项目未关联仓库（后台 → 项目 → 仓库）"
          />
        </Form.Item>
        <Form.Item label="执行节点" name="agentNodeId" extra="留空 = 项目默认 → 平台默认；皆无则创建失败" style={{ marginBottom: 12 }}>
          <Select
            placeholder="跟随默认（项目 → 平台）"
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
          label="标签要求"
          name="requiredLabels"
          extra="（可选）仅标签全覆盖的节点可被调度；默认节点不符时按标签在线匹配兜底，仍无命中则创建失败"
          style={{ marginBottom: 12 }}
        >
          <Input placeholder="如 mvn,linux（逗号分隔）" allowClear />
        </Form.Item>
        <Form.Item
          label="关联需求"
          name="requirementId"
          extra="（可选）关联后将自动创建工作单元（会话挂在该单元上）；仅未验收/未完结的需求可选"
          style={{ marginBottom: 12 }}
        >
          <Select
            options={requirements.map((r) => ({ value: r.id, label: `${r.code} ${r.title}` }))}
            placeholder="（可选）选择需求"
            allowClear
            showSearch
            optionFilterProp="label"
          />
        </Form.Item>
        <Form.Item label="关联工作单元" name="workItemId" style={{ marginBottom: 12 }}>
          <Select
            options={workItems.map((w) => ({ value: w.id, label: `${w.code} ${w.title}` }))}
            placeholder="（可选）选择工作单元"
            allowClear
            disabled={!values.requirementId}
            showSearch
            optionFilterProp="label"
          />
        </Form.Item>
        </>
        )}
        <Form.Item
          label="场景"
          name="scenarioCode"
          extra="场景 = prompt 骨架 + 预装配上下文包（skills/文档/知识库检索/背景），骨架包裹首条消息、资产注入沙箱"
          style={{ marginBottom: 12 }}
        >
          <Select
            allowClear
            placeholder="（可选）选择场景"
            options={scenarios.map((s) => ({
              value: s.code,
              label: `${s.name}${s.scope === 'PROJECT' ? '（本项目）' : ''}`,
            }))}
            notFoundContent="暂无可用场景（后台 → 场景 创建）"
          />
        </Form.Item>
        <Form.Item label="模型" name="model" style={{ marginBottom: 12 }}>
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
      </Form>
    </div>
  )

  return (
    <div style={{ flex: 1, display: 'flex', flexDirection: 'column', minHeight: 420 }}>
      <div style={{ flex: 1, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
        <Empty
          description={
            <>
              新对话——在下方输入任务说明，发送即基于当前项目（{project?.name ?? projectId}）创建会话。
              <br />
              需要多仓库 / 场景 / 执行节点等时，点输入框左下「高级选项」。
            </>
          }
        />
      </div>
      <div
        style={{ border: '1px solid #d9d9d9', borderRadius: 8, padding: 12 }}
        onPaste={(e) => {
          // Ctrl+V 粘贴图片/文件 = 走附件同一条上传链路（截图占位名自动改名）
          const files = clipboardFiles(e)
          if (files.length > 0) {
            e.preventDefault()
            addAttachments(files)
          }
        }}
      >
        {/* CAP-68：待带附件（创建即带，物化 .devmind/input/attachments/ 由 agent Read）。
            图片显示缩略图（与对话内一致），非图片显示 chips */}
        {pendingAttachments.length > 0 && (
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginBottom: 8 }}>
            {pendingAttachments.map((a) =>
              isImageAttachment(a.contentType) ? (
                <div key={a.attachmentId} style={{ position: 'relative' }}>
                  <Image
                    src={attachmentRawUrl(a.attachmentId)}
                    alt={a.originalName}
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
                      setPendingAttachments((prev) => prev.filter((p) => p.attachmentId !== a.attachmentId))
                    }
                  />
                </div>
              ) : (
                <Tag
                  key={a.attachmentId}
                  icon={<FileOutlined />}
                  closable
                  onClose={(e) => {
                    e.preventDefault()
                    setPendingAttachments((prev) => prev.filter((p) => p.attachmentId !== a.attachmentId))
                  }}
                  style={{ marginInlineEnd: 0, maxWidth: 260, overflow: 'hidden', textOverflow: 'ellipsis' }}
                  title={a.originalName}
                >
                  {a.originalName}
                </Tag>
              ),
            )}
          </div>
        )}
        <Input.TextArea
          autoSize={{ minRows: 3, maxRows: 8 }}
          variant="borderless"
          value={text}
          placeholder="例如：为主库添加用户登录功能，编写测试并通过。Enter 发送 / Shift+Enter 换行，可 Ctrl+V 粘贴图片/文件…"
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
            <input
              ref={fileInputRef}
              type="file"
              multiple
              hidden
              onChange={(e) => {
                addAttachments(Array.from(e.target.files ?? []))
                e.target.value = ''
              }}
            />
            <Button
              size="small"
              icon={<PaperClipOutlined />}
              loading={uploading > 0}
              title="附带文件：创建会话时物化到工作区 .devmind/input/attachments/，agent 起手即可 Read"
              onClick={() => fileInputRef.current?.click()}
            >
              附件
            </Button>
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
