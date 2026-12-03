// CAP-117 FR-06 新建修订抽屉：文件修订（走解析管线）或 Markdown 直接修订二选一。
import { useState } from 'react'
import {
  Button,
  Drawer,
  Form,
  Input,
  message,
  Radio,
  Select,
  Space,
  Upload,
} from 'antd'
import { InboxOutlined } from '@ant-design/icons'
import { createFileRevision, createMarkdownRevision } from '../api'
import { APP_MODE_LABEL } from '../types'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'
import MarkdownEditor from '../../../shared/components/MarkdownEditor'

interface Props {
  documentId: number | null
  onClose: () => void
  onCreated: () => void
}

export default function RevisionCreateDrawer({ documentId, onClose, onCreated }: Props) {
  const open = documentId != null
  const [kind, setKind] = useState<'file' | 'markdown'>('file')
  const [file, setFile] = useState<File | null>(null)
  const [changeNote, setChangeNote] = useState('')
  const [mode, setMode] = useState('GENERAL')
  const [content, setContent] = useState('')
  const [submitting, setSubmitting] = useState(false)

  const onSubmit = async () => {
    if (documentId == null) return
    setSubmitting(true)
    try {
      if (kind === 'file') {
        if (!file) {
          message.warning('请选择文件')
          return
        }
        await createFileRevision(documentId, file, changeNote.trim() || undefined, mode)
        message.success('修订已提交，解析中')
      } else {
        if (!content.trim()) {
          message.warning('正文不能为空')
          return
        }
        await createMarkdownRevision(documentId, content, changeNote.trim() || undefined, mode)
        message.success('修订已创建')
      }
      setFile(null)
      setChangeNote('')
      setContent('')
      onCreated()
      onClose()
    } catch (e) {
      showError(e, '创建修订失败')
    } finally {
      setSubmitting(false)
    }
  }

  return (
    <Drawer
      title="新建修订"
      open={open}
      onClose={onClose}
      width={DRAWER_DEFAULT}
      destroyOnHidden
      footer={
        <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
          <Button onClick={onClose}>取消</Button>
          <Button type="primary" loading={submitting} onClick={onSubmit}>创建修订</Button>
        </Space>
      }
    >
      <Radio.Group
        value={kind}
        onChange={(e) => setKind(e.target.value as 'file' | 'markdown')}
        optionType="button"
        options={[
          { value: 'file', label: '文件修订' },
          { value: 'markdown', label: 'Markdown 修订' },
        ]}
        style={{ marginBottom: 16 }}
      />
      {kind === 'file' ? (
        <Upload.Dragger
          beforeUpload={(f) => { setFile(f); return false }}
          onRemove={() => setFile(null)}
          fileList={file ? [{ uid: 'selected', name: file.name, status: 'done' as const }] : []}
          maxCount={1}
        >
          <p className="ant-upload-drag-icon"><InboxOutlined /></p>
          <p className="ant-upload-text">上传新版源文件（服务端重新解析）</p>
        </Upload.Dragger>
      ) : (
        <Form layout="vertical">
          <Form.Item label="Markdown 正文" required>
            <MarkdownEditor height={320} value={content} onChange={(v) => setContent(v ?? '')} />
          </Form.Item>
        </Form>
      )}
      <Form layout="vertical" style={{ marginTop: 16 }}>
        <Form.Item label="变更说明">
          <Input maxLength={512} value={changeNote} onChange={(e) => setChangeNote(e.target.value)}
            placeholder="本次修订改了什么（可选）" />
        </Form.Item>
        <Form.Item label="适用性">
          <Select
            value={mode}
            onChange={(v) => setMode(v)}
            options={Object.entries(APP_MODE_LABEL).map(([value, label]) => ({ value, label }))}
          />
        </Form.Item>
      </Form>
    </Drawer>
  )
}
