// CAP-117 文档详情抽屉：元信息 + 适用性 + 当前修订正文 + 修订历史 + 关联关系 + 生命周期操作。
import { useCallback, useEffect, useState } from 'react'
import {
  Button,
  Descriptions,
  Drawer,
  Form,
  Input,
  message,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from 'antd'
import {
  CheckOutlined,
  CloseOutlined,
  DownloadOutlined,
  EditOutlined,
  FileAddOutlined,
  LinkOutlined,
  SendOutlined,
} from '@ant-design/icons'
import { usePermissions } from '../../auth/usePermissions'
import {
  changeDocumentStatus,
  confirmRelation,
  documentDetail,
  getApplicability,
  listRelations,
  listRevisions,
  rejectRelation,
  reparseRevision,
  reviewDocument,
  revisionContent,
  revisionSourceBlob,
  submitForReview,
  updateDocument,
} from '../api'
import type {
  ApplicabilityView,
  DocumentView,
  DomainView,
  RelationView,
  RevisionView,
} from '../types'
import {
  APP_MODE_LABEL,
  DOC_TYPE_LABEL,
  QUALITY_COLOR,
  QUALITY_LABEL,
  RELATION_STATUS_COLOR,
  RELATION_STATUS_LABEL,
  RELATION_TYPE_LABEL,
  STATUS_COLOR,
  STATUS_LABEL,
} from '../types'
import { fmtTime } from '../../../shared/utils/format'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_SCREEN } from '../../../shared/utils/overlay'
import Markdown from '../../../shared/components/Markdown'
import RevisionCreateDrawer from './RevisionCreateDrawer'
import ApplicabilityEditor from './ApplicabilityEditor'

const PARSE_STATUS_LABEL: Record<string, string> = {
  PENDING: '解析中',
  SUCCESS: '已解析',
  FAILED: '解析失败',
}
const PARSE_STATUS_COLOR: Record<string, string> = {
  PENDING: 'gold',
  SUCCESS: 'green',
  FAILED: 'red',
}

/** 可修订状态（与后端 REVISABLE_STATUSES 对齐）。 */
const REVISABLE = new Set(['DRAFT', 'ACTIVE', 'DISABLED'])

interface Props {
  documentId: number | null
  domains: DomainView[]
  onClose: () => void
  /** 列表刷新回调（生命周期操作后调用） */
  onChanged: () => void
}

export default function DocumentDetailDrawer({ documentId, domains, onClose, onChanged }: Props) {
  const open = documentId != null
  const { canAction } = usePermissions()
  const canEdit = canAction('admin.knowledge.action.edit')
  const canReview = canAction('admin.knowledge.action.review')
  const canManageRelation = canAction('admin.knowledge.action.manage-relation')

  const [doc, setDoc] = useState<DocumentView | null>(null)
  const [revisions, setRevisions] = useState<RevisionView[]>([])
  const [relations, setRelations] = useState<RelationView[]>([])
  const [content, setContent] = useState<string | undefined>()
  const [contentRevisionId, setContentRevisionId] = useState<number | null>(null)
  const [applicability, setApplicability] = useState<ApplicabilityView | null>(null)
  const [editOpen, setEditOpen] = useState(false)
  const [revisionOpen, setRevisionOpen] = useState(false)
  const [appEditOpen, setAppEditOpen] = useState(false)
  const [editForm] = Form.useForm<{ title: string; summary?: string; docType: string }>()

  const domainName = (id: number) => domains.find((d) => d.id === id)?.name ?? `#${id}`

  const loadContent = useCallback(async (revisionId: number) => {
    try {
      const data = await revisionContent(revisionId)
      setContent(data.contentMarkdown)
      setContentRevisionId(revisionId)
    } catch (e) {
      showError(e, '加载正文失败')
    }
  }, [])

  const load = useCallback(async (id: number) => {
    try {
      const [detail, revs, rels] = await Promise.all([
        documentDetail(id), listRevisions(id), listRelations(id),
      ])
      setDoc(detail)
      setRevisions(revs)
      setRelations(rels)
      const currentId = detail.currentRevisionId ?? revs[0]?.id
      if (currentId != null) {
        loadContent(currentId)
        getApplicability(currentId).then(setApplicability).catch(() => setApplicability(null))
      } else {
        setContent(undefined)
        setApplicability(null)
      }
    } catch (e) {
      showError(e, '加载文档详情失败')
    }
  }, [loadContent])

  useEffect(() => {
    if (documentId != null) load(documentId)
  }, [documentId, load])

  const reload = () => {
    if (documentId != null) {
      load(documentId)
      onChanged()
    }
  }

  // ---------------- 生命周期操作 ----------------

  const doSubmit = () => {
    if (!doc) return
    Modal.confirm({
      centered: true,
      title: '提交审核？',
      content: `「${doc.title}」将进入待审核状态，审核通过后全员可见。`,
      okText: '提交审核',
      cancelText: '返回',
      onOk: async () => {
        try {
          await submitForReview(doc.id)
          message.success('已提交审核')
          reload()
        } catch (e) {
          showError(e, '提交失败')
        }
      },
    })
  }

  const doReview = (approve: boolean) => {
    if (!doc) return
    Modal.confirm({
      centered: true,
      title: approve ? '审核通过并发布？' : '退回草稿？',
      content: approve
        ? `「${doc.title}」将发布为已上线（全员可见），质量状态置为已验证。`
        : `「${doc.title}」将退回草稿，作者可继续修订后再次提交。`,
      okText: approve ? '通过并发布' : '退回草稿',
      cancelText: '返回',
      onOk: async () => {
        try {
          await reviewDocument(doc.id, approve)
          message.success(approve ? '已发布' : '已退回草稿')
          reload()
        } catch (e) {
          showError(e, '审核操作失败')
        }
      },
    })
  }

  const doStatus = (target: string, hint: string) => {
    if (!doc) return
    Modal.confirm({
      centered: true,
      title: `${hint}？`,
      content: `「${doc.title}」：${STATUS_LABEL[doc.status]} → ${STATUS_LABEL[target]}。`,
      okText: hint,
      okButtonProps: target === 'ARCHIVED' ? { danger: true } : undefined,
      cancelText: '返回',
      onOk: async () => {
        try {
          await changeDocumentStatus(doc.id, target)
          message.success(`已${hint}`)
          reload()
        } catch (e) {
          showError(e, '状态变更失败')
        }
      },
    })
  }

  const openEdit = () => {
    if (!doc) return
    editForm.setFieldsValue({ title: doc.title, summary: doc.summary, docType: doc.docType })
    setEditOpen(true)
  }

  const onSaveEdit = async () => {
    if (!doc) return
    const v = await editForm.validateFields()
    try {
      await updateDocument(doc.id, { title: v.title, summary: v.summary, docType: v.docType })
      message.success('基本信息已保存')
      setEditOpen(false)
      reload()
    } catch (e) {
      showError(e, '保存失败')
    }
  }

  // ---------------- 修订操作 ----------------

  const downloadSource = async (r: RevisionView) => {
    try {
      const blob = await revisionSourceBlob(r.id)
      const url = URL.createObjectURL(blob)
      const a = document.createElement('a')
      a.href = url
      a.download = r.sourceFileName ?? 'source'
      a.click()
      URL.revokeObjectURL(url)
    } catch (e) {
      showError(e, '下载源文件失败')
    }
  }

  const doReparse = async (r: RevisionView) => {
    try {
      await reparseRevision(r.id)
      message.success('已重新提交解析')
      reload()
    } catch (e) {
      showError(e, '重解析失败')
    }
  }

  // ---------------- 关系操作 ----------------

  const doRelation = async (id: number, action: 'confirm' | 'reject') => {
    try {
      await (action === 'confirm' ? confirmRelation(id) : rejectRelation(id))
      message.success(action === 'confirm' ? '关系已确认' : '关系已驳回')
      reload()
    } catch (e) {
      showError(e, '操作失败')
    }
  }

  // ---------------- 渲染 ----------------

  const actionButtons: React.ReactNode[] = []
  if (doc) {
    const revisable = REVISABLE.has(doc.status)
    if (canEdit && revisable) {
      actionButtons.push(
        <Button key="edit" icon={<EditOutlined />} onClick={openEdit}>编辑基本信息</Button>,
        <Button key="rev" icon={<FileAddOutlined />} onClick={() => setRevisionOpen(true)}>新建修订</Button>,
      )
    }
    if (canEdit && doc.status === 'DRAFT') {
      actionButtons.push(
        <Button key="submit" type="primary" icon={<SendOutlined />} onClick={doSubmit}>提交审核</Button>,
      )
    }
    if (canReview && doc.status === 'PENDING_REVIEW') {
      actionButtons.push(
        <Button key="approve" type="primary" icon={<CheckOutlined />} onClick={() => doReview(true)}>通过并发布</Button>,
        <Button key="reject" icon={<CloseOutlined />} onClick={() => doReview(false)}>退回草稿</Button>,
      )
    }
    if (canEdit && doc.status === 'ACTIVE') {
      actionButtons.push(
        <Button key="disable" onClick={() => doStatus('DISABLED', '停用')}>停用</Button>,
      )
    }
    if (canEdit && doc.status === 'DISABLED') {
      actionButtons.push(
        <Button key="enable" onClick={() => doStatus('ACTIVE', '启用')}>启用</Button>,
      )
    }
    if (canEdit && doc.status !== 'ARCHIVED') {
      actionButtons.push(
        <Button key="archive" danger onClick={() => doStatus('ARCHIVED', '归档')}>归档</Button>,
      )
    }
  }

  const revisionColumns = [
    { title: '版本', dataIndex: 'revisionLabel', width: 80 },
    {
      title: '解析', dataIndex: 'parseStatus', width: 96,
      render: (v: string, r: RevisionView) => (
        <Tag color={PARSE_STATUS_COLOR[v]} title={r.parseError ?? undefined}>
          {PARSE_STATUS_LABEL[v] ?? v}
        </Tag>
      ),
    },
    { title: '适用性', dataIndex: 'applicabilityMode', width: 96, render: (v: string) => APP_MODE_LABEL[v] ?? v },
    { title: '变更说明', dataIndex: 'changeNote' },
    { title: '字数', dataIndex: 'contentChars', width: 80 },
    { title: '创建', dataIndex: 'createdAt', width: 165, render: (v: string) => fmtTime(v) },
    {
      title: '操作', width: 200,
      render: (_: unknown, r: RevisionView) => (
        <Space>
          <Button onClick={() => loadContent(r.id)}>正文</Button>
          {r.sourceFileName && (
            <Button icon={<DownloadOutlined />} onClick={() => downloadSource(r)}>源文件</Button>
          )}
          {canEdit && r.parseStatus === 'FAILED' && (
            <Button onClick={() => doReparse(r)}>重解析</Button>
          )}
        </Space>
      ),
    },
  ]

  const relationColumns = [
    {
      title: '源文档', dataIndex: 'sourceDocumentTitle',
      render: (t: string, r: RelationView) =>
        doc && r.sourceDocumentId === doc.id ? <b>{t}</b> : t,
    },
    { title: '关系', dataIndex: 'relationType', width: 80, render: (v: string) => RELATION_TYPE_LABEL[v] ?? v },
    {
      title: '目标文档', dataIndex: 'targetDocumentTitle',
      render: (t: string, r: RelationView) =>
        doc && r.targetDocumentId === doc.id ? <b>{t}</b> : t,
    },
    {
      title: '状态', dataIndex: 'status', width: 90,
      render: (v: string) => <Tag color={RELATION_STATUS_COLOR[v]}>{RELATION_STATUS_LABEL[v] ?? v}</Tag>,
    },
    { title: '提案人', dataIndex: 'proposedBy', width: 90 },
    { title: '备注', dataIndex: 'note' },
    {
      title: '操作', width: 150,
      render: (_: unknown, r: RelationView) =>
        canManageRelation && r.status === 'PROPOSED' ? (
          <Space>
            <Button onClick={() => doRelation(r.id, 'confirm')}>确认</Button>
            <Button onClick={() => doRelation(r.id, 'reject')}>驳回</Button>
          </Space>
        ) : null,
    },
  ]

  return (
    <Drawer
      title={doc ? doc.title : '文档详情'}
      open={open}
      onClose={onClose}
      width={DRAWER_SCREEN}
      destroyOnHidden
      extra={<Space wrap>{actionButtons}</Space>}
    >
      {doc && (
        <>
          <Descriptions size="small" column={2} style={{ marginBottom: 16 }}>
            <Descriptions.Item label="领域">{domainName(doc.domainId)}</Descriptions.Item>
            <Descriptions.Item label="类型">{DOC_TYPE_LABEL[doc.docType] ?? doc.docType}</Descriptions.Item>
            <Descriptions.Item label="状态">
              <Tag color={STATUS_COLOR[doc.status]}>{STATUS_LABEL[doc.status] ?? doc.status}</Tag>
            </Descriptions.Item>
            <Descriptions.Item label="质量">
              <Tag color={QUALITY_COLOR[doc.qualityStatus]}>{QUALITY_LABEL[doc.qualityStatus] ?? doc.qualityStatus}</Tag>
            </Descriptions.Item>
            <Descriptions.Item label="作者">{doc.author ?? '-'}</Descriptions.Item>
            <Descriptions.Item label="发布时间">{fmtTime(doc.publishedAt)}</Descriptions.Item>
            <Descriptions.Item label="摘要" span={2}>
              {doc.summary || <Typography.Text type="secondary">-</Typography.Text>}
            </Descriptions.Item>
          </Descriptions>

          <Space style={{ marginBottom: 8 }}>
            <Typography.Title level={5} style={{ margin: 0 }}>适用性</Typography.Title>
            {canEdit && REVISABLE.has(doc.status) && doc.currentRevisionId != null && (
              <Button size="small" icon={<LinkOutlined />} onClick={() => setAppEditOpen(true)}>编辑</Button>
            )}
          </Space>
          <div style={{ marginBottom: 16 }}>
            <Tag>{APP_MODE_LABEL[applicability?.mode ?? ''] ?? applicability?.mode ?? '-'}</Tag>
            {(applicability?.items ?? []).map((it) => (
              <Tag key={`${it.entityId}-${it.versionId ?? 'all'}`} color="blue">
                {it.entityName ?? `#${it.entityId}`}{it.versionLabel ? ` ${it.versionLabel}` : '（全版本）'}
              </Tag>
            ))}
          </div>

          <Typography.Title level={5}>
            正文{contentRevisionId != null && doc.currentRevisionId !== contentRevisionId
              ? `（${revisions.find((r) => r.id === contentRevisionId)?.revisionLabel ?? '历史修订'}）`
              : ''}
          </Typography.Title>
          <div style={{ marginBottom: 24 }}>
            <Markdown content={content} />
          </div>

          <Typography.Title level={5}>修订历史</Typography.Title>
          <Table
            rowKey="id"
            size="small"
            columns={revisionColumns}
            dataSource={revisions}
            pagination={false}
            style={{ marginBottom: 24 }}
          />

          <Typography.Title level={5}>关联关系</Typography.Title>
          <Table
            rowKey="id"
            size="small"
            columns={relationColumns}
            dataSource={relations}
            pagination={false}
            locale={{ emptyText: '暂无关联关系（可在「关联关系」页签提案）' }}
          />
        </>
      )}

      <Modal
        title="编辑基本信息"
        open={editOpen}
        onCancel={() => setEditOpen(false)}
        onOk={onSaveEdit}
        okText="保存"
        cancelText="取消"
        destroyOnHidden
        centered
      >
        <Form form={editForm} layout="vertical">
          <Form.Item name="title" label="标题" rules={[{ required: true, message: '请填写标题' }]}>
            <Input maxLength={200} />
          </Form.Item>
          <Form.Item name="summary" label="摘要">
            <Input.TextArea rows={2} maxLength={1024} />
          </Form.Item>
          <Form.Item name="docType" label="类型">
            <Select options={Object.entries(DOC_TYPE_LABEL).map(([value, label]) => ({ value, label }))} />
          </Form.Item>
        </Form>
      </Modal>

      <RevisionCreateDrawer
        documentId={revisionOpen ? documentId : null}
        onClose={() => setRevisionOpen(false)}
        onCreated={reload}
      />
      <ApplicabilityEditor
        revisionId={appEditOpen ? doc?.currentRevisionId ?? null : null}
        applicability={applicability}
        onClose={() => setAppEditOpen(false)}
        onSaved={reload}
      />
    </Drawer>
  )
}
