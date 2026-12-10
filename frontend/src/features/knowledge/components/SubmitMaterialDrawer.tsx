// CAP-119 FR-01 手工提交抽屉：文件上传或粘贴文本，经统一接收网关登记原件/资料修订并解析。
// 表单字段与协议对齐；幂等键在打开抽屉时生成，同一次表单会话内重试复用同键。
import { useEffect, useMemo, useState } from 'react'
import {
  Button,
  Collapse,
  Drawer,
  Form,
  Input,
  Radio,
  Select,
  Space,
  Typography,
  Upload,
  message,
} from 'antd'
import { InboxOutlined } from '@ant-design/icons'
import type { UploadFile } from 'antd'
import { getClassifications, listAnalysisRecommendations, submitMaterialFile, submitMaterialJson } from '../api'
import {
  ACCESS_MODE_OPTIONS,
  SENSITIVITY_OPTIONS,
  newSubmissionKey,
  type AnalysisRecommendationView,
  type Classifications,
} from '../types'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'
import { listProjects } from '../../projects/api'
import type { Project } from '../../projects/types'

interface FormValues {
  mode: 'file' | 'text'
  title: string
  sourceRecordId?: string
  sourceRevision?: string
  sourceUrl?: string
  sourceLocation?: string
  format?: string
  content?: string
  accessMode?: string
  sensitivity?: string
  projectId?: string
  businessDomains?: string[]
  contentTypes?: string[]
  tags?: string[]
  maintainer?: string
  analysisTemplateVersionId?: string
}

interface Props {
  open: boolean
  onClose: () => void
  onSubmitted?: (materialId: string | null) => void
}

const ACCEPT = '.pdf,.docx,.pptx,.xlsx,.md,.txt'
const SENSITIVITY_DEFAULT = 'RESTRICTED'

export default function SubmitMaterialDrawer({ open, onClose, onSubmitted }: Props) {
  const [form] = Form.useForm<FormValues>()
  const [classifications, setClassifications] = useState<Classifications>({
    businessDomains: [],
    contentTypes: [],
  })
  const [projects, setProjects] = useState<Project[]>([])
  const [fileList, setFileList] = useState<UploadFile[]>([])
  const [submissionKey, setSubmissionKey] = useState('')
  const [submitting, setSubmitting] = useState(false)
  const [recommendations, setRecommendations] = useState<AnalysisRecommendationView[]>([])
  const [recommendLoading, setRecommendLoading] = useState(false)

  const mode = Form.useWatch('mode', form) ?? 'file'
  const accessMode = Form.useWatch('accessMode', form) ?? 'PRIVATE'
  const businessDomains = Form.useWatch('businessDomains', form) as string[] | undefined
  const contentTypes = Form.useWatch('contentTypes', form) as string[] | undefined
  const domainsKey = (businessDomains ?? []).join(',')
  const typesKey = (contentTypes ?? []).join(',')
  const selectedTemplateVersionId = Form.useWatch('analysisTemplateVersionId', form)
  const selectedRecommendation = recommendations.find(
    (r) => r.templateVersionId === selectedTemplateVersionId,
  )

  useEffect(() => {
    if (!open) return
    form.resetFields()
    setFileList([])
    setSubmissionKey(newSubmissionKey())
    getClassifications()
      .then(setClassifications)
      .catch((e) => showError(e, '加载分类字典失败'))
    listProjects()
      .then((list) => setProjects(list.filter((p) => p.status !== 'ARCHIVED')))
      .catch(() => undefined)
  }, [open, form])

  // 选链推荐随分类变化刷新：内容类型优先、业务领域其次，未声明类型的模板作通用兜底。
  useEffect(() => {
    if (!open) return
    let alive = true
    setRecommendLoading(true)
    listAnalysisRecommendations(domainsKey ? domainsKey.split(',') : [], typesKey ? typesKey.split(',') : [])
      .then((list) => {
        if (alive) setRecommendations(list)
      })
      .catch(() => {
        if (alive) setRecommendations([])
      })
      .finally(() => {
        if (alive) setRecommendLoading(false)
      })
    return () => {
      alive = false
    }
  }, [open, domainsKey, typesKey])

  const projectOptions = useMemo(
    () => projects.map((p) => ({ value: p.id, label: `${p.name}（${p.id}）` })),
    [projects],
  )

  const close = () => {
    if (submitting) return
    form.resetFields()
    setFileList([])
    onClose()
  }

  const submit = async () => {
    let v: FormValues
    try {
      v = await form.validateFields()
    } catch {
      return
    }
    if (v.mode === 'file' && fileList.length === 0) {
      message.warning('请选择要上传的文件')
      return
    }
    setSubmitting(true)
    try {
      const common = {
        protocolVersion: '1.0',
        sourceType: 'MANUAL',
        submissionKey,
        title: v.title.trim(),
        sourceRecordId: v.sourceRecordId?.trim() || undefined,
        sourceRevision: v.sourceRevision?.trim() || undefined,
        sourceUrl: v.sourceUrl?.trim() || undefined,
        sourceLocation: v.sourceLocation?.trim() || undefined,
        accessMode: v.accessMode ?? 'PRIVATE',
        sensitivity: v.sensitivity ?? SENSITIVITY_DEFAULT,
        projectId: v.accessMode === 'PROJECT' ? v.projectId : undefined,
        maintainer: v.maintainer?.trim() || undefined,
        analysisTemplateVersionId: v.analysisTemplateVersionId || undefined,
      }
      let receipt
      if (v.mode === 'file') {
        const raw = fileList[0].originFileObj
        if (!raw) {
          message.warning('请重新选择文件')
          return
        }
        const fd = new FormData()
        fd.append('file', raw)
        fd.append('protocolVersion', common.protocolVersion)
        fd.append('sourceType', common.sourceType)
        fd.append('submissionKey', common.submissionKey)
        fd.append('title', common.title)
        fd.append('accessMode', common.accessMode)
        fd.append('sensitivity', common.sensitivity)
        const optional: [string, string | undefined][] = [
          ['sourceRecordId', common.sourceRecordId],
          ['sourceRevision', common.sourceRevision],
          ['sourceUrl', common.sourceUrl],
          ['sourceLocation', common.sourceLocation],
          ['projectId', common.projectId],
          ['maintainer', common.maintainer],
          ['businessDomains', v.businessDomains?.join(',')],
          ['contentTypes', v.contentTypes?.join(',')],
          ['tags', v.tags?.join(',')],
          ['analysisTemplateVersionId', common.analysisTemplateVersionId],
        ]
        optional.forEach(([k, val]) => {
          if (val) fd.append(k, val)
        })
        receipt = await submitMaterialFile(fd)
      } else {
        receipt = await submitMaterialJson({
          ...common,
          format: v.format ?? 'TXT',
          content: v.content ?? '',
          businessDomains: v.businessDomains,
          contentTypes: v.contentTypes,
          tags: v.tags,
        })
      }
      message.success(
        receipt.replay
          ? `同键重放：返回既有修订（${receipt.revisionNo} 版）`
          : `提交成功：${receipt.revisionNo} 版已登记，解析${receipt.parseStatus === 'PARSED' ? '完成' : '状态 ' + (receipt.parseStatus ?? '待解析')}`,
      )
      onSubmitted?.(receipt.materialId)
      form.resetFields()
      setFileList([])
      onClose()
    } catch (e) {
      showError(e, '提交资料失败')
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <Drawer
      title="提交资料"
      width={DRAWER_DEFAULT}
      open={open}
      destroyOnHidden
      onClose={close}
      footer={
        <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
          <Button onClick={close} disabled={submitting}>
            取消
          </Button>
          <Button type="primary" loading={submitting} onClick={submit}>
            提交
          </Button>
        </Space>
      }
    >
      <Typography.Paragraph type="secondary">
        填标题、选文件（或粘贴文本）即可提交，其余都有默认值；分类留空会标记待确认，可稍后补充。
        提交后自动解析，下一步在资料详情页发起 AI 分析。
      </Typography.Paragraph>
      <Form
        form={form}
        layout="vertical"
        initialValues={{
          mode: 'file',
          accessMode: 'PRIVATE',
          sensitivity: SENSITIVITY_DEFAULT,
          format: 'TXT',
        }}
      >
        <Form.Item name="mode" label="提交方式">
          <Radio.Group
            options={[
              { value: 'file', label: '上传文件' },
              { value: 'text', label: '粘贴文本' },
            ]}
          />
        </Form.Item>
        <Form.Item
          name="title"
          label="资料标题"
          rules={[{ required: true, message: '请填写资料标题' }, { max: 500 }]}
        >
          <Input placeholder="如：Runner 部署指南 v2.3" />
        </Form.Item>

        {mode === 'file' ? (
          <Form.Item label="原件文件" required extra="支持 .pdf/.docx/.pptx/.xlsx/.md/.txt；旧格式 .doc/.ppt/.xls 请另存后提交。">
            <Upload.Dragger
              accept={ACCEPT}
              maxCount={1}
              fileList={fileList}
              beforeUpload={() => false}
              onChange={({ fileList: next }) => setFileList(next)}
            >
              <p className="ant-upload-drag-icon">
                <InboxOutlined />
              </p>
              <p className="ant-upload-text">点击或拖拽文件到此区域</p>
              <p className="ant-upload-hint">文件会作为受管原件保存，通用附件接口不可直接读取</p>
            </Upload.Dragger>
          </Form.Item>
        ) : (
          <>
            <Form.Item name="format" label="文本格式">
              <Select
                options={[
                  { value: 'TXT', label: 'TXT' },
                  { value: 'MD', label: 'Markdown' },
                ]}
              />
            </Form.Item>
            <Form.Item
              name="content"
              label="正文内容"
              rules={[{ required: true, message: '请粘贴正文内容' }]}
            >
              <Input.TextArea rows={8} placeholder="粘贴资料正文（Markdown 可用 #/## 标题定章节）" />
            </Form.Item>
          </>
        )}

        <Form.Item name="businessDomains" label="业务领域（可多选，可留空）">
          <Select
            mode="multiple"
            allowClear
            placeholder="留空标记待确认"
            options={classifications.businessDomains.map((c) => ({ value: c.code, label: `${c.name}（${c.code}）` }))}
          />
        </Form.Item>
        <Form.Item name="contentTypes" label="知识内容类型（可多选，可留空）">
          <Select
            mode="multiple"
            allowClear
            placeholder="留空标记待确认"
            options={classifications.contentTypes.map((c) => ({ value: c.code, label: `${c.name}（${c.code}）` }))}
          />
        </Form.Item>

        {/* CAP-120 FR-04 高级选项默认折叠：来源信息 / 分析链 / 权限类字段按需展开；
            用带边框面板（非 ghost）让它在表单里读作一个独立小节 */}
        <Collapse
          style={{ marginBottom: 24 }}
          items={[
            {
              key: 'advanced',
              label: '高级选项（来源信息、分析链、访问范围）',
              children: (
                <>
                  <Form.Item name="sourceRecordId" label="来源记录 ID" extra="留空由网关分配；同来源同记录 ID 后续提交视为同一资料的修订。">
                    <Input placeholder="留空自动分配" />
                  </Form.Item>
                  <Form.Item name="sourceRevision" label="来源修订号" extra="同一资料下源修订号唯一；内容与源修订冲突会登记接收异常。">
                    <Input placeholder="如 v2.3 / 2026-11-30" />
                  </Form.Item>
                  <Form.Item name="sourceUrl" label="原始链接">
                    <Input placeholder="https://…" />
                  </Form.Item>
                  <Form.Item name="sourceLocation" label="来源位置">
                    <Input placeholder="如 /docs/runner-guide.md#L12" />
                  </Form.Item>
                  <Form.Item
                    name="analysisTemplateVersionId"
                    label="分析链"
                    extra="不选 = 基础解析（仅结构解析）；推荐按内容类型优先、业务领域其次排序，混合内容按模板发布的步骤顺序执行。"
                  >
                    <Select
                      allowClear
                      loading={recommendLoading}
                      placeholder="基础解析（仅解析结构与章节）"
                      options={recommendations.map((r) => ({
                        value: r.templateVersionId,
                        label: `${r.templateName} v${r.templateVersion}（内容类型命中 ${r.contentTypeMatches} 项）`,
                      }))}
                    />
                  </Form.Item>
                  {selectedRecommendation && (
                    <Typography.Paragraph type="secondary" style={{ marginTop: -12 }}>
                      流程：{selectedRecommendation.description || '按模板步骤顺序执行'}
                      {selectedRecommendation.matchedContentTypes.length > 0
                        ? `；命中内容类型 ${selectedRecommendation.matchedContentTypes.join('、')}`
                        : ''}
                      {selectedRecommendation.matchedBusinessDomains.length > 0
                        ? `；命中业务领域 ${selectedRecommendation.matchedBusinessDomains.join('、')}`
                        : ''}
                    </Typography.Paragraph>
                  )}
                  <Form.Item name="tags" label="标签">
                    <Select mode="tags" tokenSeparators={[',']} placeholder="回车添加标签" />
                  </Form.Item>

                  <Form.Item name="accessMode" label="访问范围">
                    <Radio.Group options={ACCESS_MODE_OPTIONS} />
                  </Form.Item>
                  {accessMode === 'PROJECT' && (
                    <Form.Item
                      name="projectId"
                      label="所属项目"
                      rules={[{ required: true, message: '项目范围资料必须选择项目' }]}
                    >
                      <Select showSearch optionFilterProp="label" options={projectOptions} placeholder="选择项目" />
                    </Form.Item>
                  )}
                  <Form.Item name="sensitivity" label="敏感级" extra="采纳接收来源的最高敏感级；未声明默认严格受限。">
                    <Select options={SENSITIVITY_OPTIONS} />
                  </Form.Item>
                  <Form.Item name="maintainer" label="维护人" extra="留空默认当前登录人；维护人恒可读可管理。">
                    <Input placeholder="留空默认当前用户" />
                  </Form.Item>
                </>
              ),
            },
          ]}
        />
      </Form>
    </Drawer>
  )
}
