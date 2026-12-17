// CAP-119 知识条目详情页（/admin/knowledge/items/:itemId）：二级页面，不再是抽屉（对齐资料详情页交互）。
// 内容：基本信息（平铺）+ 修订切换与状态动作（编辑草稿/提交审核/发布/退回/归档/新建修订草稿）
// + 结论与证据 / 条目关系 / 结论授权三个页签；编辑经本页持有的 ItemEditorDrawer。
import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  Alert,
  Button,
  Card,
  Descriptions,
  Empty,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Spin,
  Table,
  Tabs,
  Tag,
  Typography,
  message,
} from 'antd'
import type { ColumnsType } from 'antd/es/table'
import { ArrowLeftOutlined, ReloadOutlined } from '@ant-design/icons'
import { useNavigate, useParams } from 'react-router-dom'
import {
  addItemGrant,
  deleteItem,
  deleteItemRevision,
  getItem,
  listItemGrants,
  listItemRelations,
  newItemDraft,
  proposeRelation,
  reviewItem,
  reviewRelation,
  revokeItemGrant,
  submitItem,
} from '../api'
import type {
  ApplicabilityView,
  EvidenceView,
  ItemDetail,
  ItemGrantView,
  ItemRevisionView,
  RelationView,
} from '../types'
import {
  ITEM_SUBJECT_TYPE_OPTIONS,
  RELATION_STATUS_LABEL,
  RELATION_TYPE_LABEL,
  RELATION_TYPE_OPTIONS,
  SENSITIVITY_LABEL,
} from '../types'
import { ClassificationTags, ItemStatusTag, SensitivityTag } from '../components/labels'
import ItemEditorDrawer from '../components/ItemEditorDrawer'
import { fmtTime } from '../../../shared/utils/format'
import { showError } from '../../../shared/utils/showError'
import { pageRootScrollStyle } from '../../../shared/utils/pageLayout'
import { usePermissions } from '../../auth/usePermissions'

const RELATION_STATUS_COLOR: Record<string, string> = {
  PROPOSED: 'gold',
  CONFIRMED: 'green',
  REJECTED: 'default',
}

export default function ItemDetailPage() {
  const { itemId } = useParams<{ itemId: string }>()
  const navigate = useNavigate()
  const { canAction } = usePermissions()
  const canReview = canAction('admin.knowledge.action.review')
  const canManageGrant = canAction('admin.knowledge.action.manage-grant')

  const [detail, setDetail] = useState<ItemDetail | null>(null)
  const [loading, setLoading] = useState(false)
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [relations, setRelations] = useState<RelationView[]>([])
  const [relationsLoading, setRelationsLoading] = useState(false)
  const [grants, setGrants] = useState<ItemGrantView[]>([])
  const [grantsLoading, setGrantsLoading] = useState(false)
  const [acting, setActing] = useState(false)

  const [editorOpen, setEditorOpen] = useState(false)
  const [editing, setEditing] = useState<ItemRevisionView | null>(null)

  const [reviewDialog, setReviewDialog] = useState<{ action: string; title: string } | null>(null)
  const [reviewComment, setReviewComment] = useState('')

  const [relationForm] = Form.useForm<{ targetItemRevisionId: string; type: string; comment?: string }>()
  const [grantForm] = Form.useForm<{ subjectType: string; subjectId: string }>()

  const load = useCallback(() => {
    if (!itemId) return
    setLoading(true)
    getItem(itemId)
      .then((d) => {
        setDetail(d)
        setSelectedId((prev) => {
          if (prev && d.revisions.some((r) => r.id === prev)) return prev
          return d.revisions[0]?.id ?? null
        })
      })
      .catch((e) => showError(e, '加载知识条目失败'))
      .finally(() => setLoading(false))
  }, [itemId])

  useEffect(load, [load])

  const loadRelations = useCallback(() => {
    if (!itemId) return
    setRelationsLoading(true)
    listItemRelations(itemId)
      .then(setRelations)
      .catch((e) => showError(e, '加载条目关系失败'))
      .finally(() => setRelationsLoading(false))
  }, [itemId])

  useEffect(loadRelations, [loadRelations])

  const revision = useMemo(
    () => detail?.revisions.find((r) => r.id === selectedId) ?? null,
    [detail, selectedId],
  )

  const loadGrants = useCallback(() => {
    if (!revision || revision.status !== 'PUBLISHED') {
      setGrants([])
      return
    }
    setGrantsLoading(true)
    listItemGrants(revision.id)
      .then(setGrants)
      .catch((e) => showError(e, '加载结论授权失败'))
      .finally(() => setGrantsLoading(false))
  }, [revision])

  useEffect(() => {
    if (canManageGrant) loadGrants()
  }, [canManageGrant, loadGrants])

  const refreshAll = () => {
    load()
    loadRelations()
  }

  const doReview = async () => {
    if (!reviewDialog || !revision) return
    setActing(true)
    try {
      await reviewItem(revision.id, { action: reviewDialog.action, comment: reviewComment || undefined })
      message.success(
        reviewDialog.action === 'PUBLISH'
          ? '已发布'
          : reviewDialog.action === 'RETURN'
            ? '已退回作者'
            : '已归档',
      )
      setReviewDialog(null)
      setReviewComment('')
      refreshAll()
    } catch (e) {
      showError(e, '审核操作失败')
    } finally {
      setActing(false)
    }
  }

  const doSubmit = () => {
    if (!revision) return
    setActing(true)
    submitItem(revision.id)
      .then(() => {
        message.success('已提交审核')
        refreshAll()
      })
      .catch((e) => showError(e, '提交审核失败'))
      .finally(() => setActing(false))
  }

  const doNewDraft = () => {
    if (!revision) return
    setActing(true)
    newItemDraft(revision.id)
      .then((r) => {
        message.success(`已创建第 ${r.revisionNo} 版草稿`)
        load()
        setSelectedId(r.id)
      })
      .catch((e) => showError(e, '创建修订草稿失败'))
      .finally(() => setActing(false))
  }

  const doProposeRelation = async () => {
    if (!revision) return
    let v: { targetItemRevisionId: string; type: string; comment?: string }
    try {
      v = await relationForm.validateFields()
    } catch {
      return
    }
    try {
      await proposeRelation(revision.id, v)
      message.success('关系提案已登记')
      relationForm.resetFields()
      loadRelations()
    } catch (e) {
      showError(e, '关系提案失败')
    }
  }

  const doReviewRelation = (r: RelationView, action: 'CONFIRM' | 'REJECT') => {
    reviewRelation(r.id, { action })
      .then(() => {
        message.success(action === 'CONFIRM' ? '关系已确认' : '关系已驳回')
        loadRelations()
      })
      .catch((e) => showError(e, '审核关系失败'))
  }

  const doAddGrant = async () => {
    if (!revision) return
    let v: { subjectType: string; subjectId: string }
    try {
      v = await grantForm.validateFields()
    } catch {
      return
    }
    try {
      await addItemGrant(revision.id, v)
      message.success('已授予结论读取权')
      grantForm.resetFields()
      loadGrants()
    } catch (e) {
      showError(e, '授权失败')
    }
  }

  const doRevokeGrant = (g: ItemGrantView) => {
    if (!revision) return
    Modal.confirm({
      title: '撤销结论授权？',
      content: `${g.subjectType} ${g.subjectId} 将立即失去该修订结论的读取权。`,
      onOk: () =>
        revokeItemGrant(revision.id, g.id)
          .then(() => {
            message.success('已撤销')
            loadGrants()
          })
          .catch((e) => showError(e, '撤销授权失败')),
    })
  }

  const backToList = () => navigate('/admin/knowledge?view=review')

  /** FR-22 修订删除：草稿（作者/审核人）与已归档（审核人）可删；删最后一版时条目一并删除，回列表。 */
  const doDeleteRevision = () => {
    if (!revision) return
    Modal.confirm({
      centered: true,
      title: `删除第 ${revision.revisionNo} 版修订？`,
      content:
        detail && detail.revisions.length <= 1
          ? '将删除该修订及其分类、适用性、证据、结论授权与关系；这是该条目最后一版，删除后条目一并移除，不可恢复。'
          : '将删除该修订及其分类、适用性、证据、结论授权与关系，不可恢复；其余修订不受影响。',
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteItemRevision(revision.id)
          message.success('已删除修订')
          // 最后一版删除后条目随之移除：详情 404 时回列表
          if (itemId) {
            try {
              await getItem(itemId)
              refreshAll()
            } catch {
              backToList()
            }
          }
        } catch (e) {
          showError(e, '删除修订失败')
        }
      },
    })
  }

  /** FR-22 条目删除：全部修订删除（存在已发布/待审核修订时后端 409 原样透出）。 */
  const doDeleteItem = () => {
    if (!item) return
    Modal.confirm({
      centered: true,
      title: '删除知识条目？',
      content: `将删除条目「${item.title}」及其全部修订的分类、适用性、证据、结论授权与关系，不可恢复。`,
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteItem(item.id)
          message.success('已删除条目')
          backToList()
        } catch (e) {
          showError(e, '删除条目失败')
        }
      },
    })
  }

  const evidenceColumns: ColumnsType<EvidenceView> = [
    { title: '资料修订', dataIndex: 'materialRevisionId', width: 200 },
    { title: '定位类型', dataIndex: 'locatorType', width: 90 },
    { title: '定位', dataIndex: 'locator', width: 140 },
    {
      title: '引文',
      dataIndex: 'quote',
      render: (v: string | null) =>
        v ? (
          <Typography.Paragraph ellipsis={{ rows: 2, tooltip: v }} style={{ marginBottom: 0 }}>
            {v}
          </Typography.Paragraph>
        ) : (
          <Typography.Text type="secondary">无</Typography.Text>
        ),
    },
    { title: '登记人', dataIndex: 'createdBy', width: 120 },
  ]

  const applicabilityColumns: ColumnsType<ApplicabilityView> = [
    { title: '维度', dataIndex: 'dimension', width: 120 },
    { title: '操作符', dataIndex: 'operator', width: 90 },
    {
      title: '取值',
      key: 'value',
      render: (_, a) =>
        a.operator === 'RANGE' ? `${a.startValue ?? ''} ~ ${a.endValue ?? ''}${a.unit ?? ''}` : (a.value ?? '-'),
    },
    {
      title: '已确认',
      dataIndex: 'confirmed',
      width: 90,
      render: (v: boolean) => (v ? <Tag color="green">是</Tag> : <Tag>否</Tag>),
    },
  ]

  const relationColumns: ColumnsType<RelationView> = [
    { title: '关系', dataIndex: 'relationType', width: 90, render: (v: string) => RELATION_TYPE_LABEL[v] ?? v },
    { title: '目标修订', dataIndex: 'targetItemRevisionId', width: 200 },
    {
      title: '状态',
      dataIndex: 'status',
      width: 90,
      render: (v: string) => <Tag color={RELATION_STATUS_COLOR[v] ?? 'default'}>{RELATION_STATUS_LABEL[v] ?? v}</Tag>,
    },
    { title: '提案人', dataIndex: 'proposedBy', width: 120 },
    { title: '时间', dataIndex: 'createdAt', width: 170, render: (v: string) => fmtTime(v) },
    { title: '说明', dataIndex: 'comment' },
    ...(canReview
      ? [
          {
            title: '操作',
            key: 'op',
            width: 120,
            render: (_: unknown, r: RelationView) =>
              r.status === 'PROPOSED' ? (
                <Space>
                  <Button type="link" style={{ padding: 0 }} onClick={() => doReviewRelation(r, 'CONFIRM')}>
                    确认
                  </Button>
                  <Button danger type="link" style={{ padding: 0 }} onClick={() => doReviewRelation(r, 'REJECT')}>
                    驳回
                  </Button>
                </Space>
              ) : (
                '-'
              ),
          },
        ]
      : []),
  ]

  const grantColumns: ColumnsType<ItemGrantView> = [
    { title: '主体类型', dataIndex: 'subjectType', width: 100 },
    { title: '主体 ID', dataIndex: 'subjectId' },
    {
      title: '状态',
      dataIndex: 'status',
      width: 100,
      render: (v: string) => (v === 'ACTIVE' ? <Tag color="green">有效</Tag> : <Tag>已撤销</Tag>),
    },
    { title: '授权人', dataIndex: 'grantedBy', width: 120 },
    { title: '时间', dataIndex: 'createdAt', width: 170, render: (v: string) => fmtTime(v) },
    {
      title: '操作',
      key: 'op',
      width: 90,
      render: (_, g) =>
        g.status === 'ACTIVE' ? (
          <Button danger type="link" style={{ padding: 0 }} onClick={() => doRevokeGrant(g)}>
            撤销
          </Button>
        ) : (
          '-'
        ),
    },
  ]

  const item = detail?.item
  const draftEditable = revision?.status === 'DRAFT'
  /** FR-22：无已发布/待审核修订时条目级删除可用（已发布先归档、待审核先退回）。 */
  const itemDeletable = (detail?.revisions ?? []).every(
    (r) => r.status !== 'PUBLISHED' && r.status !== 'PENDING_REVIEW',
  )

  return (
    <>
      <Space direction="vertical" size={12} style={{ width: '100%', ...pageRootScrollStyle }}>
        <Card
          title={
            <Space size={8}>
              <Typography.Text strong>{item ? item.title : '知识条目详情'}</Typography.Text>
              {item && (
                <>
                  <Typography.Text code>{item.id}</Typography.Text>
                  <ItemStatusTag value={item.status} />
                  {revision && <Tag>第 {revision.revisionNo} 版</Tag>}
                </>
              )}
            </Space>
          }
          extra={
            <Space size={8} wrap>
              <Button icon={<ArrowLeftOutlined />} onClick={() => navigate('/admin/knowledge?view=review')}>
                返回
              </Button>
              <Button icon={<ReloadOutlined />} loading={loading} onClick={refreshAll}>
                刷新
              </Button>
            </Space>
          }
        >
          <Spin spinning={loading && !detail}>
            {!item ? (
              <Empty description={loading ? '加载中' : '条目不存在或无权访问'} />
            ) : (
              <Descriptions size="small" column={{ xs: 1, sm: 2 }}>
                <Descriptions.Item label="敏感级">
                  <SensitivityTag value={item.sensitivity} />
                </Descriptions.Item>
                <Descriptions.Item label="最新版本">第 {item.latestRevisionNo} 版</Descriptions.Item>
                <Descriptions.Item label="创建人">{item.createdBy}</Descriptions.Item>
                <Descriptions.Item label="更新时间">{fmtTime(item.updatedAt)}</Descriptions.Item>
                <Descriptions.Item label="待核实">
                  {item.needsVerification ? <Tag color="orange">是（缺证据）</Tag> : <Tag color="green">否</Tag>}
                </Descriptions.Item>
                <Descriptions.Item label="证据失效">
                  {item.evidenceStale ? <Tag color="red">是</Tag> : <Tag>否</Tag>}
                </Descriptions.Item>
              </Descriptions>
            )}
          </Spin>
        </Card>

        {item && (
          <Card size="small" title="修订与内容">
            {!revision ? (
              <Empty description="暂无可见修订" />
            ) : (
              <>
                <Space style={{ marginBottom: 12 }} wrap>
                  <Typography.Text strong>修订：</Typography.Text>
                  <Select
                    style={{ width: 260 }}
                    value={selectedId ?? undefined}
                    onChange={setSelectedId}
                    options={detail?.revisions.map((r) => ({
                      value: r.id,
                      label: `第 ${r.revisionNo} 版 · ${r.status}`,
                    }))}
                  />
                  {draftEditable && (
                    <>
                      <Button
                        onClick={() => {
                          setEditing(revision)
                          setEditorOpen(true)
                        }}
                      >
                        编辑草稿
                      </Button>
                      {canReview && (
                        <Button type="primary" loading={acting} onClick={doSubmit}>
                          提交审核
                        </Button>
                      )}
                    </>
                  )}
                  {revision.status === 'PENDING_REVIEW' && canReview && (
                    <>
                      <Button
                        type="primary"
                        onClick={() => {
                          setReviewComment('')
                          setReviewDialog({ action: 'PUBLISH', title: '发布知识' })
                        }}
                      >
                        发布
                      </Button>
                      <Button
                        onClick={() => {
                          setReviewComment('')
                          setReviewDialog({ action: 'RETURN', title: '退回草稿' })
                        }}
                      >
                        退回
                      </Button>
                    </>
                  )}
                  {revision.status !== 'ARCHIVED' && canReview && revision.status !== 'DRAFT' && (
                    <Button
                      onClick={() => {
                        setReviewComment('')
                        setReviewDialog({ action: 'ARCHIVE', title: '归档条目' })
                      }}
                    >
                      归档
                    </Button>
                  )}
                  {revision.status !== 'DRAFT' && (
                    <Button loading={acting} onClick={doNewDraft}>
                      新建修订草稿
                    </Button>
                  )}
                  {(revision.status === 'DRAFT' || revision.status === 'ARCHIVED') && canReview && (
                    <Button danger onClick={doDeleteRevision}>
                      删除修订
                    </Button>
                  )}
                  {canReview && itemDeletable && (
                    <Button danger onClick={doDeleteItem}>
                      删除条目
                    </Button>
                  )}
                </Space>

                {!revision.evidenceVisible && (
                  <Alert
                    type="info"
                    showIcon
                    style={{ marginBottom: 12 }}
                    message="仅结论授权可见：证据、原文位置与原件需具备来源资料读权限。"
                  />
                )}
                {revision.needsVerification && (
                  <Alert
                    type="warning"
                    showIcon
                    style={{ marginBottom: 12 }}
                    message="该修订缺少原文证据，标记待核实，不可发布。"
                  />
                )}

                <Tabs
                  items={[
                    {
                      key: 'content',
                      label: '结论与证据',
                      children: (
                        <>
                          <Typography.Title level={5} style={{ marginTop: 0 }}>
                            {revision.title}
                          </Typography.Title>
                          <pre
                            style={{
                              whiteSpace: 'pre-wrap',
                              wordBreak: 'break-word',
                              background: '#fafafa',
                              padding: 12,
                              borderRadius: 6,
                              marginBottom: 12,
                            }}
                          >
                            {revision.conclusion}
                          </pre>
                          {revision.applicabilitySummary && (
                            <Typography.Paragraph type="secondary">
                              适用性摘要：{revision.applicabilitySummary}
                            </Typography.Paragraph>
                          )}
                          <Space size={16} style={{ marginBottom: 8 }} wrap>
                            <Typography.Text>
                              主领域：{revision.primaryBusinessDomain ?? <Typography.Text type="secondary">待确认</Typography.Text>}
                            </Typography.Text>
                            <Typography.Text>
                              主类型：{revision.primaryContentType ?? <Typography.Text type="secondary">待确认</Typography.Text>}
                            </Typography.Text>
                            <span>
                              敏感级：<SensitivityTag value={revision.sensitivity} />
                            </span>
                          </Space>
                          <div style={{ marginBottom: 12 }}>
                            <ClassificationTags values={revision.businessDomains} />
                            {' '}
                            <ClassificationTags values={revision.contentTypes} />
                          </div>
                          <Typography.Title level={5}>原文证据</Typography.Title>
                          <Table<EvidenceView>
                            rowKey="id"
                            size="small"
                            pagination={false}
                            columns={evidenceColumns}
                            dataSource={revision.evidence}
                            locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="无证据（待核实，不可发布）" /> }}
                          />
                          <Typography.Title level={5} style={{ marginTop: 16 }}>
                            适用性
                          </Typography.Title>
                          <Table<ApplicabilityView>
                            rowKey="id"
                            size="small"
                            pagination={false}
                            columns={applicabilityColumns}
                            dataSource={revision.applicability}
                            locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="未登记结构化适用性" /> }}
                          />
                          <Descriptions size="small" column={2} style={{ marginTop: 16 }}>
                            <Descriptions.Item label="提交时间">{fmtTime(revision.submittedAt)}</Descriptions.Item>
                            <Descriptions.Item label="审核人">{revision.reviewedBy ?? '-'}</Descriptions.Item>
                            <Descriptions.Item label="审核时间">{fmtTime(revision.reviewedAt)}</Descriptions.Item>
                            <Descriptions.Item label="发布时间">{fmtTime(revision.publishedAt)}</Descriptions.Item>
                            <Descriptions.Item label="审核意见" span={2}>
                              {revision.reviewComment ?? '-'}
                            </Descriptions.Item>
                            <Descriptions.Item label="敏感级（含证据）">
                              {SENSITIVITY_LABEL[revision.sensitivity] ?? revision.sensitivity}
                            </Descriptions.Item>
                            <Descriptions.Item label="上游分析运行">{revision.upstreamAnalysisRunId ?? '-'}</Descriptions.Item>
                            <Descriptions.Item label="来源对话">
                              {revision.upstreamChatId
                                ? `会话 ${revision.upstreamChatId} · 消息 #${revision.upstreamChatSeqs.join(', #')}`
                                : '-'}
                            </Descriptions.Item>
                          </Descriptions>
                        </>
                      ),
                    },
                    {
                      key: 'relations',
                      label: '条目关系',
                      children: (
                        <>
                          <Typography.Paragraph type="secondary">
                            关系以修订为端点：提案后需审核确认。重复/补充/取代/冲突关系用于后续合并与巡检。
                          </Typography.Paragraph>
                          {canReview && (
                            <Form form={relationForm} layout="inline" style={{ marginBottom: 12 }} initialValues={{ type: 'SUPPLEMENT' }}>
                              <Form.Item
                                name="targetItemRevisionId"
                                rules={[{ required: true, message: '填写目标修订 ID' }]}
                              >
                                <Input placeholder="目标条目修订 ID（irev_…）" style={{ width: 260 }} />
                              </Form.Item>
                              <Form.Item name="type">
                                <Select style={{ width: 110 }} options={RELATION_TYPE_OPTIONS} />
                              </Form.Item>
                              <Form.Item name="comment">
                                <Input placeholder="说明（可选）" style={{ width: 200 }} />
                              </Form.Item>
                              <Form.Item>
                                <Button type="primary" onClick={doProposeRelation}>
                                  提案
                                </Button>
                              </Form.Item>
                            </Form>
                          )}
                          <Table<RelationView>
                            rowKey="id"
                            size="small"
                            loading={relationsLoading}
                            pagination={false}
                            columns={relationColumns}
                            dataSource={relations}
                            locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无关系" /> }}
                          />
                        </>
                      ),
                    },
                    {
                      key: 'grants',
                      label: '结论授权',
                      children: (
                        <>
                          <Typography.Paragraph type="secondary">
                            仅「已发布」修订可授予结论读取权；授权只覆盖结论，证据/原件仍按来源资料实时鉴权。
                          </Typography.Paragraph>
                          {revision.status !== 'PUBLISHED' ? (
                            <Empty description="当前修订未发布，不能授予结论读取权" />
                          ) : canManageGrant ? (
                            <>
                              <Form form={grantForm} layout="inline" style={{ marginBottom: 12 }} initialValues={{ subjectType: 'USER' }}>
                                <Form.Item name="subjectType">
                                  <Select style={{ width: 110 }} options={ITEM_SUBJECT_TYPE_OPTIONS} />
                                </Form.Item>
                                <Form.Item name="subjectId" rules={[{ required: true, message: '填写主体 ID' }]}>
                                  <Input placeholder="用户/角色 ID" style={{ width: 220 }} />
                                </Form.Item>
                                <Form.Item>
                                  <Button type="primary" onClick={doAddGrant}>
                                    授权
                                  </Button>
                                </Form.Item>
                              </Form>
                              <Table<ItemGrantView>
                                rowKey="id"
                                size="small"
                                loading={grantsLoading}
                                pagination={false}
                                columns={grantColumns}
                                dataSource={grants}
                                locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无结论授权" /> }}
                              />
                            </>
                          ) : (
                            <Empty description="无权管理结论授权" />
                          )}
                        </>
                      ),
                    },
                  ]}
                />
              </>
            )}
          </Card>
        )}
      </Space>

      {reviewDialog && (
        <Modal
          title={reviewDialog.title}
          open
          confirmLoading={acting}
          onCancel={() => setReviewDialog(null)}
          onOk={doReview}
          okText="确定"
        >
          <Form layout="vertical">
            <Form.Item label="审核意见" extra="发布/归档可留空；退回建议说明修改点。">
              <Input.TextArea
                rows={3}
                value={reviewComment}
                onChange={(e) => setReviewComment(e.target.value)}
              />
            </Form.Item>
          </Form>
        </Modal>
      )}

      <ItemEditorDrawer
        open={editorOpen}
        revision={editing}
        onClose={() => setEditorOpen(false)}
        onSaved={() => {
          setEditorOpen(false)
          load()
        }}
      />
    </>
  )
}
