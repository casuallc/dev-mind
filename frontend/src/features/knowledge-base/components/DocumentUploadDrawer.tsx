// CAP-117 文档上传抽屉：Dragger 选择文件（不自动上传）+ 领域/标题/类型/适用性字段。
import { useState } from 'react'
import {
  Button,
  Drawer,
  Form,
  Input,
  message,
  Progress,
  Select,
  Space,
  Typography,
  Upload,
} from 'antd'
import { InboxOutlined } from '@ant-design/icons'
import { uploadDocument } from '../api'
import type { DomainView } from '../types'
import { APP_MODE_LABEL, DOC_TYPE_LABEL } from '../types'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'

interface Props {
  open: boolean
  domains: DomainView[]
  onClose: () => void
  onUploaded: () => void
}

interface FormValues {
  domainId: number
  title?: string
  summary?: string
  docType?: string
  applicabilityMode?: string
}

export default function DocumentUploadDrawer({ open, domains, onClose, onUploaded }: Props) {
  const [form] = Form.useForm<FormValues>()
  const [file, setFile] = useState<File | null>(null)
  const [percent, setPercent] = useState<number | null>(null)
  const [submitting, setSubmitting] = useState(false)

  const onSubmit = async () => {
    if (!file) {
      message.warning('请先选择要上传的文件')
      return
    }
    const v = await form.validateFields()
    setSubmitting(true)
    setPercent(0)
    try {
      await uploadDocument(
        {
          file,
          domainId: v.domainId,
          title: v.title?.trim() || undefined,
          summary: v.summary?.trim() || undefined,
          docType: v.docType,
          applicabilityMode: v.applicabilityMode,
        },
        setPercent,
      )
      setFile(null)
      onUploaded()
    } catch (e) {
      showError(e, '上传失败')
    } finally {
      setSubmitting(false)
      setPercent(null)
    }
  }

  return (
    <Drawer
      title="上传文档"
      open={open}
      onClose={onClose}
      width={DRAWER_DEFAULT}
      destroyOnHidden
      footer={
        <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
          <Button onClick={onClose}>取消</Button>
          <Button type="primary" loading={submitting} onClick={onSubmit}>上传并建档</Button>
        </Space>
      }
    >
      <Typography.Paragraph type="secondary">
        支持 md/txt/docx/pdf/html 等格式（服务端解析为完整 Markdown 正文，不切分）。
        上传后进入草稿（仅自己可见），提交审核发布后全员可见。
      </Typography.Paragraph>
      <Upload.Dragger
        beforeUpload={(f) => { setFile(f); return false }}
        onRemove={() => setFile(null)}
        fileList={file ? [{ uid: 'selected', name: file.name, status: 'done' as const }] : []}
        maxCount={1}
      >
        <p className="ant-upload-drag-icon"><InboxOutlined /></p>
        <p className="ant-upload-text">点击或拖拽文件到此区域</p>
        <p className="ant-upload-hint">单个文件，上限见平台配置（默认 20MB）</p>
      </Upload.Dragger>
      {percent != null && <Progress percent={percent} style={{ marginTop: 12 }} />}
      <Form form={form} layout="vertical" style={{ marginTop: 16 }} initialValues={{ docType: 'OTHER', applicabilityMode: 'GENERAL' }}>
        <Form.Item name="domainId" label="知识领域" rules={[{ required: true, message: '请选择领域' }]}>
          <Select
            showSearch
            optionFilterProp="label"
            placeholder="选择归属领域"
            options={domains.map((d) => ({ value: d.id, label: d.name }))}
          />
        </Form.Item>
        <Form.Item name="title" label="标题" extra="留空则取文件名（去扩展名）">
          <Input maxLength={200} placeholder="文档标题" />
        </Form.Item>
        <Form.Item name="summary" label="摘要">
          <Input.TextArea rows={2} maxLength={1024} placeholder="一句话说明文档内容（可选）" />
        </Form.Item>
        <Form.Item name="docType" label="文档类型">
          <Select options={Object.entries(DOC_TYPE_LABEL).map(([value, label]) => ({ value, label }))} />
        </Form.Item>
        <Form.Item name="applicabilityMode" label="适用性" extra="「指定版本」可在建档后到详情里绑定实体与版本">
          <Select options={Object.entries(APP_MODE_LABEL).map(([value, label]) => ({ value, label }))} />
        </Form.Item>
      </Form>
    </Drawer>
  )
}
