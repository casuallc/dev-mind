// CAP-119 资料详情页（/admin/knowledge/materials/:materialId）：二级页面，不再是抽屉。
// 内容收敛为：状态流水线（唯一下一步主按钮）+ 基本信息（平铺不折叠）+ 修订与正文阅读。
// 分析链经 extra/流水线按钮进 MaterialAnalysisDrawer（与列表操作列共用）；授权经列表操作列进 MaterialGrantsDrawer。
// 全部读取经 KnowledgeAccessGateway（资料级 ACL，未授权 404）。
import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react'
import {
  Alert,
  Button,
  Card,
  Descriptions,
  Empty,
  List,
  Space,
  Spin,
  Steps,
  Table,
  Tag,
  Typography,
  message,
} from 'antd'
import { ArrowLeftOutlined, DeploymentUnitOutlined, ReloadOutlined } from '@ant-design/icons'
import { useNavigate, useParams } from 'react-router-dom'
import type { ColumnsType } from 'antd/es/table'
import {
  getMaterial,
  getOutline,
  getSection,
  listRevisionAnalysisRuns,
  retryAnalysisRun,
  retryParse,
} from '../api'
import type {
  AnalysisRunView,
  MaterialDetail,
  OutlineView,
  RevisionView,
  SectionRef,
} from '../types'
import { ACCESS_MODE_OPTIONS } from '../types'
import { ClassificationTags, ParseStatusTag, SensitivityTag } from '../components/labels'
import MaterialAnalysisDrawer, {
  type AnalysisDrawerIntent,
} from '../components/MaterialAnalysisDrawer'
import { confirmDownloadOriginal } from '../components/confirmDownload'
import { fmtTime } from '../../../shared/utils/format'
import { showError } from '../../../shared/utils/showError'
import { pageRootScrollStyle } from '../../../shared/utils/pageLayout'
import { usePermissions } from '../../auth/usePermissions'

const ACCESS_MODE_LABEL: Record<string, string> = Object.fromEntries(
  ACCESS_MODE_OPTIONS.map((o) => [o.value, o.label]),
)

export default function MaterialDetailPage() {
  const { materialId } = useParams<{ materialId: string }>()
  const navigate = useNavigate()
  const { canAction } = usePermissions()
  const canContribute = canAction('admin.knowledge.action.contribute')

  const [detail, setDetail] = useState<MaterialDetail | null>(null)
  const [loading, setLoading] = useState(false)
  const [activeRevision, setActiveRevision] = useState<RevisionView | null>(null)
  const [outline, setOutline] = useState<OutlineView | null>(null)
  const [outlineLoading, setOutlineLoading] = useState(false)
  const [activeSection, setActiveSection] = useState<SectionRef | null>(null)
  const [sectionBody, setSectionBody] = useState('')
  const [sectionInfo, setSectionInfo] = useState<{ total: number; nextOffset: number | null } | null>(null)
  const [sectionLoading, setSectionLoading] = useState(false)
  const [analysisRuns, setAnalysisRuns] = useState<AnalysisRunView[]>([])
  const [analysisOpen, setAnalysisOpen] = useState(false)
  const [analysisIntent, setAnalysisIntent] = useState<AnalysisDrawerIntent>(null)

  const load = useCallback(() => {
    if (!materialId) return
    setLoading(true)
    getMaterial(materialId)
      .then((d) => {
        setDetail(d)
        const latest = d.revisions.find((r) => r.id === activeRevision?.id) ?? d.revisions[0] ?? null
        setActiveRevision(latest)
      })
      .catch((e) => showError(e, '加载资料失败'))
      .finally(() => setLoading(false))
    // activeRevision 仅用于保持当前选择，不作为重载依赖
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [materialId])

  useEffect(load, [load])

  // 流水线需要该修订的分析运行历史来推导「AI 分析」步状态与主按钮
  const loadAnalysisRuns = useCallback(() => {
    if (!activeRevision) {
      setAnalysisRuns([])
      return
    }
    listRevisionAnalysisRuns(activeRevision.id)
      .then(setAnalysisRuns)
      .catch(() => setAnalysisRuns([]))
  }, [activeRevision])

  useEffect(loadAnalysisRuns, [loadAnalysisRuns])

  // 切换修订 → 重新拉目录并清空阅读区
  useEffect(() => {
    setActiveSection(null)
    setSectionBody('')
    setSectionInfo(null)
    setOutline(null)
    if (!activeRevision) return
    setOutlineLoading(true)
    getOutline(activeRevision.id)
      .then(setOutline)
      .catch((e) => {
        setOutline(null)
        showError(e, '加载正文目录失败')
      })
      .finally(() => setOutlineLoading(false))
  }, [activeRevision])

  const openSection = async (section: SectionRef) => {
    if (!activeRevision) return
    setActiveSection(section)
    setSectionLoading(true)
    try {
      const res = await getSection(activeRevision.id, section.ref, 0)
      setSectionBody(res.body)
      setSectionInfo({ total: res.totalChars, nextOffset: res.nextOffset })
    } catch (e) {
      setSectionBody('')
      setSectionInfo(null)
      showError(e, '加载章节正文失败')
    } finally {
      setSectionLoading(false)
    }
  }

  const loadMoreSection = async () => {
    if (!activeRevision || !activeSection || !sectionInfo?.nextOffset) return
    setSectionLoading(true)
    try {
      const res = await getSection(activeRevision.id, activeSection.ref, sectionInfo.nextOffset)
      setSectionBody((prev) => prev + res.body)
      setSectionInfo({ total: res.totalChars, nextOffset: res.nextOffset })
    } catch (e) {
      showError(e, '加载后续正文失败')
    } finally {
      setSectionLoading(false)
    }
  }

  const onRetryParse = (revision: RevisionView) => {
    retryParse(revision.id)
      .then((run) => {
        message.success(`已重新解析：${run.artifact.status}`)
        load()
        if (activeRevision?.id === revision.id) setActiveRevision({ ...revision })
      })
      .catch((e) => showError(e, '重试解析失败'))
  }

  const openAnalysis = (intent: AnalysisDrawerIntent = null) => {
    setAnalysisIntent(intent)
    setAnalysisOpen(true)
  }

  const revisionColumns: ColumnsType<RevisionView> = [
    { title: '版本', dataIndex: 'revisionNo', width: 80, render: (n: number) => `第 ${n} 版` },
    { title: '标题', dataIndex: 'title' },
    { title: '格式', dataIndex: 'format', width: 80 },
    {
      title: '源修订',
      dataIndex: 'sourceRevision',
      width: 120,
      render: (v: string | null) => v ?? <Typography.Text type="secondary">未知</Typography.Text>,
    },
    {
      title: '解析',
      dataIndex: 'parseStatus',
      width: 100,
      render: (v: string) => <ParseStatusTag value={v} />,
    },
    {
      title: '分类',
      key: 'class',
      width: 220,
      render: (_, r) => (
        <Space size={[4, 4]} wrap>
          <ClassificationTags values={r.businessDomains} />
          <ClassificationTags values={r.contentTypes} />
        </Space>
      ),
    },
    { title: '采集时间', dataIndex: 'collectedAt', width: 170, render: (v: string) => fmtTime(v) },
    {
      title: '操作',
      key: 'actions',
      width: 200,
      render: (_, r) => (
        <Space>
          <Button type="link" style={{ padding: 0 }} onClick={() => setActiveRevision(r)}>
            阅读
          </Button>
          {r.attachmentId && (
            <Button type="link" style={{ padding: 0 }} onClick={() => confirmDownloadOriginal(r)}>
              原件
            </Button>
          )}
          {canContribute && (
            <Button type="link" style={{ padding: 0 }} onClick={() => onRetryParse(r)}>
              重试解析
            </Button>
          )}
        </Space>
      ),
    },
  ]

  const sections = outline?.sections ?? []
  const material = detail?.material

  // CAP-120 FR-03 状态流水线：从当前修订解析态 + 该修订分析运行历史推导，给出唯一下一步主按钮
  const pipeline = useMemo(() => {
    if (!material || !activeRevision) return null
    const ps = activeRevision.parseStatus
    const parsed = ps === 'PARSED' || ps === 'PARTIAL'
    const parseFailed = ps === 'FAILED'
    const byCreatedDesc = (a: AnalysisRunView, b: AnalysisRunView) => b.createdAt.localeCompare(a.createdAt)
    const running = analysisRuns.some((r) => r.status === 'RUNNING' || r.status === 'QUEUED')
    const succeeded = [...analysisRuns].sort(byCreatedDesc).find((r) => r.status === 'SUCCEEDED') ?? null
    const latest = [...analysisRuns].sort(byCreatedDesc)[0] ?? null
    const failed =
      !running && !succeeded && latest && (latest.status === 'FAILED' || latest.status === 'SKIPPED')
        ? latest
        : null

    const stepParse = parsed ? 'finish' : parseFailed ? 'error' : 'process'
    const stepAnalysis = !parsed
      ? 'wait'
      : running
        ? 'process'
        : succeeded
          ? 'finish'
          : failed
            ? 'error'
            : 'wait'
    const stepDraft = succeeded ? 'process' : 'wait'

    let action: ReactNode = null
    if (canContribute) {
      if (parseFailed) {
        action = (
          <Button type="primary" onClick={() => onRetryParse(activeRevision)}>
            重试解析
          </Button>
        )
      } else if (!parsed) {
        action = <Typography.Text type="secondary">解析中，稍后刷新查看</Typography.Text>
      } else if (running) {
        action = (
          <Typography.Text type="secondary">
            AI 分析进行中，完成后可在分析链查看结果转草稿
          </Typography.Text>
        )
      } else if (succeeded) {
        action = (
          <Button type="primary" onClick={() => openAnalysis({ type: 'result', run: succeeded })}>
            查看结果，转草稿
          </Button>
        )
      } else if (failed) {
        action = (
          <Button
            type="primary"
            onClick={() =>
              retryAnalysisRun(failed.id)
                .then(() => {
                  message.success('已重新提交分析任务，成功步骤将复用')
                  loadAnalysisRuns()
                })
                .catch((e) => showError(e, '重试分析任务失败'))
            }
          >
            重试分析
          </Button>
        )
      } else {
        action = (
          <Button type="primary" onClick={() => openAnalysis({ type: 'reselect' })}>
            发起 AI 分析
          </Button>
        )
      }
    }

    return (
      <div
        style={{
          display: 'flex',
          alignItems: 'center',
          gap: 16,
          flexWrap: 'wrap',
          padding: '12px 16px',
          background: '#fafafa',
          borderRadius: 8,
        }}
      >
        <Steps
          size="small"
          style={{ flex: 1, minWidth: 480 }}
          items={[
            { title: '已接收', status: 'finish' },
            { title: '已解析', status: stepParse },
            { title: 'AI 分析', status: stepAnalysis },
            {
              title: '转草稿与审核',
              status: stepDraft,
              description: succeeded ? '转草稿后到「知识库」页签提交审核发布' : undefined,
            },
          ]}
        />
        {action}
      </div>
    )
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [material, activeRevision, analysisRuns, canContribute])

  return (
    <>
      <Space direction="vertical" size={12} style={{ width: '100%', ...pageRootScrollStyle }}>
        <Card
          title={
            <Space size={8}>
              <Typography.Text strong>{material ? material.title : '资料详情'}</Typography.Text>
              {material && (
                <>
                  <Typography.Text code>{material.id}</Typography.Text>
                  <Tag color={material.status === 'ACTIVE' ? 'green' : 'default'}>
                    {material.status === 'ARCHIVED' ? '已归档' : '有效'}
                  </Tag>
                </>
              )}
            </Space>
          }
          extra={
            <Space size={8} wrap>
              <Button icon={<ArrowLeftOutlined />} onClick={() => navigate('/admin/knowledge')}>
                返回
              </Button>
              <Button icon={<ReloadOutlined />} loading={loading} onClick={load}>
                刷新
              </Button>
              {material && (
                <Button icon={<DeploymentUnitOutlined />} onClick={() => openAnalysis()}>
                  分析链
                </Button>
              )}
            </Space>
          }
        >
          <Spin spinning={loading && !detail}>
            {!material ? (
              <Empty description="加载中" />
            ) : (
              <Descriptions size="small" column={{ xs: 1, sm: 2 }}>
                <Descriptions.Item label="维护人">{material.maintainer}</Descriptions.Item>
                <Descriptions.Item label="敏感级">
                  <SensitivityTag value={material.sensitivity} />
                </Descriptions.Item>
                <Descriptions.Item label="访问范围">
                  {ACCESS_MODE_LABEL[material.accessMode] ?? material.accessMode}
                  {material.projectId ? `（${material.projectId}）` : ''}
                </Descriptions.Item>
                <Descriptions.Item label="来源">
                  {material.sourceInstanceId} / {material.sourceRecordId}
                </Descriptions.Item>
                <Descriptions.Item label="最新版本">第 {material.latestRevisionNo} 版</Descriptions.Item>
                <Descriptions.Item label="解析状态">
                  <ParseStatusTag value={material.parseStatus} />
                </Descriptions.Item>
                <Descriptions.Item label="创建时间">{fmtTime(material.createdAt)}</Descriptions.Item>
                <Descriptions.Item label="更新时间">{fmtTime(material.updatedAt)}</Descriptions.Item>
                <Descriptions.Item label="业务领域" span={2}>
                  <ClassificationTags values={material.businessDomains} />
                </Descriptions.Item>
                <Descriptions.Item label="内容类型" span={2}>
                  <ClassificationTags values={material.contentTypes} />
                </Descriptions.Item>
              </Descriptions>
            )}
          </Spin>
        </Card>

        {material && (
          <>
            <Card size="small" title="处理进展">
              {pipeline}
            </Card>

            <Card size="small" title={`修订与正文（${detail?.revisions.length ?? 0}）`}>
              <Table<RevisionView>
                rowKey="id"
                pagination={false}
                loading={loading}
                columns={revisionColumns}
                dataSource={detail?.revisions ?? []}
                rowClassName={(r) => (r.id === activeRevision?.id ? 'ant-table-row-selected' : '')}
              />
              <div style={{ display: 'flex', gap: 16, marginTop: 16, minHeight: 320 }}>
                <div style={{ width: 280, flexShrink: 0, borderRight: '1px solid #f0f0f0', paddingRight: 8 }}>
                  <Typography.Text strong>目录</Typography.Text>
                  <Spin spinning={outlineLoading}>
                    {sections.length === 0 ? (
                      <Empty
                        image={Empty.PRESENTED_IMAGE_SIMPLE}
                        description={outline ? `解析状态：${outline.status}` : '暂无目录'}
                      />
                    ) : (
                      <List
                        size="small"
                        dataSource={sections}
                        renderItem={(s) => (
                          <List.Item
                            style={{
                              cursor: 'pointer',
                              paddingLeft: s.kind === 'HEADING' ? 8 : 20,
                              background: activeSection?.ref === s.ref ? '#e6f4ff' : undefined,
                            }}
                            onClick={() => openSection(s)}
                          >
                            <Typography.Text ellipsis style={{ maxWidth: 240 }}>
                              {s.label || s.ref}
                            </Typography.Text>
                          </List.Item>
                        )}
                      />
                    )}
                  </Spin>
                </div>
                <div style={{ flex: 1, minWidth: 0 }}>
                  {!activeSection ? (
                    <Empty description="从左侧目录选择章节读取正文" />
                  ) : (
                    <Spin spinning={sectionLoading}>
                      <Typography.Title level={5} style={{ marginTop: 0 }}>
                        {activeSection.label || activeSection.ref}
                      </Typography.Title>
                      {sectionInfo && (
                        <Typography.Paragraph type="secondary" style={{ marginBottom: 8 }}>
                          已读 {sectionBody.length} / {sectionInfo.total} 字符
                        </Typography.Paragraph>
                      )}
                      <pre
                        style={{
                          whiteSpace: 'pre-wrap',
                          wordBreak: 'break-word',
                          background: '#fafafa',
                          padding: 12,
                          borderRadius: 6,
                          margin: 0,
                          fontFamily: 'inherit',
                        }}
                      >
                        {sectionBody}
                      </pre>
                      {sectionInfo?.nextOffset != null && (
                        <Button style={{ marginTop: 12 }} onClick={loadMoreSection}>
                          加载后续内容
                        </Button>
                      )}
                    </Spin>
                  )}
                </div>
              </div>
              {detail && detail.revisions.some((r) => r.parseStatus === 'FAILED') && (
                <Alert
                  style={{ marginTop: 12 }}
                  type="warning"
                  showIcon
                  message="存在解析失败的修订，可尝试重试解析；重试不改变修订内容摘要。"
                />
              )}
            </Card>
          </>
        )}
      </Space>

      <MaterialAnalysisDrawer
        materialId={materialId ?? null}
        open={analysisOpen}
        onClose={() => setAnalysisOpen(false)}
        intent={analysisIntent}
        onRunsChanged={loadAnalysisRuns}
      />
    </>
  )
}
