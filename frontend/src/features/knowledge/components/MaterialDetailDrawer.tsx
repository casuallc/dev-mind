// CAP-119 资料详情抽屉：修订列表、章节目录与分页正文阅读、原件下载、解析重试、资料授权。
// 全部读取经 KnowledgeAccessGateway（资料级 ACL，未授权 404）。
import { useCallback, useEffect, useMemo, useState } from 'react'
import {
  Alert,
  Button,
  Descriptions,
  Drawer,
  Empty,
  Form,
  Input,
  List,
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
import {
  addMaterialGrant,
  downloadOriginal,
  getMaterial,
  getOutline,
  getSection,
  listAnalysisRecommendations,
  listMaterialGrants,
  listRevisionAnalysisRuns,
  removeMaterialGrant,
  reselectAnalysisChain,
  retryAnalysisRun,
  retryParse,
} from '../api'
import type {
  AnalysisRecommendationView,
  AnalysisRunView,
  AnalysisStepRunView,
  MaterialDetail,
  MaterialGrant,
  OutlineView,
  RevisionView,
  SectionRef,
} from '../types'
import {
  ANALYSIS_MODE_COLOR,
  ANALYSIS_MODE_LABEL,
  ANALYSIS_PLUGIN_TYPE_COLOR,
  ANALYSIS_PLUGIN_TYPE_LABEL,
  ANALYSIS_RUN_STATUS_COLOR,
  ANALYSIS_RUN_STATUS_LABEL,
  ANALYSIS_SELECTION_SOURCE_LABEL,
  ANALYSIS_STEP_STATUS_COLOR,
  ANALYSIS_STEP_STATUS_LABEL,
  MATERIAL_PERMISSION_OPTIONS,
  MATERIAL_SUBJECT_TYPE_OPTIONS,
  SENSITIVITY_LABEL,
  ACCESS_MODE_OPTIONS,
} from '../types'
import { ClassificationTags, ParseStatusTag, SensitivityTag } from './labels'
import { fmtTime } from '../../../shared/utils/format'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_SCREEN } from '../../../shared/utils/overlay'
import { usePermissions } from '../../auth/usePermissions'

interface Props {
  materialId: string | null
  open: boolean
  onClose: () => void
  /** 打开后默认页签；授权管理视图直接落到「授权管理」 */
  initialTab?: 'revisions' | 'grants'
}

const ACCESS_MODE_LABEL: Record<string, string> = Object.fromEntries(
  ACCESS_MODE_OPTIONS.map((o) => [o.value, o.label]),
)

export default function MaterialDetailDrawer({ materialId, open, onClose, initialTab = 'revisions' }: Props) {
  const { canAction } = usePermissions()
  const canContribute = canAction('admin.knowledge.action.contribute')
  const canManageGrant = canAction('admin.knowledge.action.manage-grant')

  const [detail, setDetail] = useState<MaterialDetail | null>(null)
  const [loading, setLoading] = useState(false)
  const [activeRevision, setActiveRevision] = useState<RevisionView | null>(null)
  const [outline, setOutline] = useState<OutlineView | null>(null)
  const [outlineLoading, setOutlineLoading] = useState(false)
  const [activeSection, setActiveSection] = useState<SectionRef | null>(null)
  const [sectionBody, setSectionBody] = useState('')
  const [sectionInfo, setSectionInfo] = useState<{ total: number; nextOffset: number | null } | null>(null)
  const [sectionLoading, setSectionLoading] = useState(false)
  const [grants, setGrants] = useState<MaterialGrant[]>([])
  const [grantsLoading, setGrantsLoading] = useState(false)
  const [grantForm] = Form.useForm<{ subjectType: string; subjectId: string; permission: string }>()
  const [granting, setGranting] = useState(false)
  const [analysisRuns, setAnalysisRuns] = useState<AnalysisRunView[]>([])
  const [analysisLoading, setAnalysisLoading] = useState(false)
  const [reselectOpen, setReselectOpen] = useState(false)
  const [reselectOptions, setReselectOptions] = useState<AnalysisRecommendationView[]>([])
  const [reselectLoading, setReselectLoading] = useState(false)
  const [reselectValue, setReselectValue] = useState<string | undefined>()
  const [reselection, setReselection] = useState(false)
  const [retryingRunId, setRetryingRunId] = useState<string | null>(null)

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

  useEffect(() => {
    if (!open) {
      setDetail(null)
      setActiveRevision(null)
      setOutline(null)
      setActiveSection(null)
      setSectionBody('')
      setSectionInfo(null)
      setGrants([])
      setAnalysisRuns([])
      setReselectOpen(false)
      return
    }
    load()
  }, [open, load])

  const loadGrants = useCallback(() => {
    if (!materialId) return
    setGrantsLoading(true)
    listMaterialGrants(materialId)
      .then(setGrants)
      .catch((e) => showError(e, '加载资料授权失败'))
      .finally(() => setGrantsLoading(false))
  }, [materialId])

  useEffect(() => {
    if (open && materialId && canManageGrant) loadGrants()
  }, [open, materialId, canManageGrant, loadGrants])

  // 切换修订 → 重新拉该修订的分析运行历史（重新选链会新增运行，旧运行保留）
  const loadAnalysisRuns = useCallback(() => {
    if (!activeRevision) {
      setAnalysisRuns([])
      return
    }
    setAnalysisLoading(true)
    listRevisionAnalysisRuns(activeRevision.id)
      .then(setAnalysisRuns)
      .catch((e) => showError(e, '加载分析运行失败'))
      .finally(() => setAnalysisLoading(false))
  }, [activeRevision])

  useEffect(() => {
    if (open) loadAnalysisRuns()
  }, [open, loadAnalysisRuns])

  const openReselect = () => {
    if (!activeRevision) return
    setReselectOpen(true)
    setReselectValue(undefined)
    setReselectLoading(true)
    listAnalysisRecommendations(
      activeRevision.businessDomains.map((d) => d.code),
      activeRevision.contentTypes.map((c) => c.code),
    )
      .then(setReselectOptions)
      .catch(() => setReselectOptions([]))
      .finally(() => setReselectLoading(false))
  }

  const onRetryRun = async (run: AnalysisRunView) => {
    setRetryingRunId(run.id)
    try {
      await retryAnalysisRun(run.id)
      message.success('已重新提交分析任务，成功步骤将复用')
      loadAnalysisRuns()
    } catch (e) {
      showError(e, '重试分析任务失败')
    } finally {
      setRetryingRunId(null)
    }
  }

  const doReselect = async () => {
    if (!activeRevision || !reselectValue) return
    setReselection(true)
    try {
      const run = await reselectAnalysisChain(activeRevision.id, reselectValue)
      message.success(`已按新分析链创建运行（${run.templateKey ?? run.mode}）`)
      setReselectOpen(false)
      loadAnalysisRuns()
      load()
      setActiveRevision({ ...activeRevision })
    } catch (e) {
      showError(e, '重新选链失败')
    } finally {
      setReselection(false)
    }
  }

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

  const onAddGrant = async () => {
    if (!materialId) return
    let v: { subjectType: string; subjectId: string; permission: string }
    try {
      v = await grantForm.validateFields()
    } catch {
      return
    }
    setGranting(true)
    try {
      await addMaterialGrant(materialId, v)
      message.success('已授权')
      grantForm.resetFields()
      loadGrants()
    } catch (e) {
      showError(e, '授权失败')
    } finally {
      setGranting(false)
    }
  }

  const onRemoveGrant = (grant: MaterialGrant) => {
    Modal.confirm({
      title: '撤销授权？',
      content: `${grant.subjectType} ${grant.subjectId} 的 ${grant.permission} 权限将立即失效。`,
      onOk: () =>
        removeMaterialGrant(grant.materialId, grant.id)
          .then(() => {
            message.success('已撤销')
            loadGrants()
          })
          .catch((e) => showError(e, '撤销授权失败')),
    })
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
            <Button
              type="link"
              style={{ padding: 0 }}
              onClick={() => downloadOriginal(r).catch((e) => showError(e, '下载原件失败'))}
            >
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

  const grantColumns: ColumnsType<MaterialGrant> = [
    { title: '主体类型', dataIndex: 'subjectType', width: 100 },
    { title: '主体 ID', dataIndex: 'subjectId' },
    { title: '权限', dataIndex: 'permission', width: 100 },
    { title: '授权人', dataIndex: 'grantedBy', width: 140 },
    { title: '时间', dataIndex: 'createdAt', width: 170, render: (v: string) => fmtTime(v) },
    {
      title: '操作',
      key: 'op',
      width: 90,
      render: (_, g) => (
        <Button danger type="link" style={{ padding: 0 }} onClick={() => onRemoveGrant(g)}>
          撤销
        </Button>
      ),
    },
  ]

  const stepColumns: ColumnsType<AnalysisStepRunView> = [
    { title: '顺序', dataIndex: 'order', width: 60 },
    { title: '步骤', dataIndex: 'name' },
    {
      title: '插件',
      key: 'plugin',
      width: 190,
      render: (_, s) => `${s.pluginId}@${s.pluginVersion}`,
    },
    {
      title: '类型',
      dataIndex: 'pluginType',
      width: 90,
      render: (v: string) => (
        <Tag color={ANALYSIS_PLUGIN_TYPE_COLOR[v]}>{ANALYSIS_PLUGIN_TYPE_LABEL[v] ?? v}</Tag>
      ),
    },
    {
      title: '模型',
      dataIndex: 'aiModel',
      width: 130,
      render: (v: string | null) => v ?? '-',
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 90,
      render: (v: string) => (
        <Tag color={ANALYSIS_STEP_STATUS_COLOR[v]}>{ANALYSIS_STEP_STATUS_LABEL[v] ?? v}</Tag>
      ),
    },
    { title: '尝试', dataIndex: 'attempts', width: 60 },
    {
      title: '超时 / 重试',
      key: 'policy',
      width: 120,
      render: (_, s) => `${s.timeoutSeconds}s / ${s.maxAttempts} 次`,
    },
    { title: '错误', dataIndex: 'error', render: (v: string | null) => v ?? '-' },
  ]

  const analysisColumns: ColumnsType<AnalysisRunView> = [
    { title: '创建时间', dataIndex: 'createdAt', width: 170, render: (v: string) => fmtTime(v) },
    {
      title: '模式',
      dataIndex: 'mode',
      width: 100,
      render: (v: string) => (
        <Tag color={ANALYSIS_MODE_COLOR[v]}>{ANALYSIS_MODE_LABEL[v] ?? v}</Tag>
      ),
    },
    {
      title: '分析链',
      key: 'chain',
      render: (_, r) =>
        r.mode === 'TEMPLATE' ? (
          `${r.templateKey ?? r.templateId} v${r.templateVersion ?? '-'}`
        ) : (
          <Typography.Text type="secondary">仅结构解析</Typography.Text>
        ),
    },
    {
      title: '选链来源',
      dataIndex: 'selectionSource',
      width: 110,
      render: (v: string) => ANALYSIS_SELECTION_SOURCE_LABEL[v] ?? v,
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 100,
      render: (v: string) => (
        <Tag color={ANALYSIS_RUN_STATUS_COLOR[v]}>{ANALYSIS_RUN_STATUS_LABEL[v] ?? v}</Tag>
      ),
    },
    {
      title: '步骤',
      key: 'steps',
      width: 90,
      render: (_, r) =>
        `${r.steps.filter((s) => s.status === 'SUCCEEDED').length}/${r.steps.length}`,
    },
    { title: '创建人', dataIndex: 'createdBy', width: 110, render: (v: string | null) => v ?? '-' },
    {
      title: '结束时间',
      dataIndex: 'finishedAt',
      width: 170,
      render: (v: string | null) => (v ? fmtTime(v) : '-'),
    },
    {
      title: '操作',
      key: 'actions',
      width: 90,
      render: (_, r) =>
        (r.status === 'FAILED' || r.status === 'SKIPPED') && canContribute ? (
          <Button
            size="small"
            loading={retryingRunId === r.id}
            onClick={() => onRetryRun(r)}
          >
            重试
          </Button>
        ) : (
          '-'
        ),
    },
  ]

  const sections = outline?.sections ?? []
  const material = detail?.material
  const revisionAnalysisMode = activeRevision?.analysisMode ?? null

  const body = useMemo(() => {
    if (!material) return <Empty description="选择左侧资料查看详情" />
    return (
      <>
        <Descriptions size="small" column={2} bordered style={{ marginBottom: 16 }}>
          <Descriptions.Item label="标题" span={2}>
            {material.title}
          </Descriptions.Item>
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

        <Tabs
          defaultActiveKey={initialTab}
          items={[
            {
              key: 'revisions',
              label: '修订与正文',
              children: (
                <>
                  <Table<RevisionView>
                    rowKey="id"
                    size="small"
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
                </>
              ),
            },
            {
              key: 'analysis',
              label: '分析链',
              children: (
                <>
                  <Typography.Paragraph type="secondary">
                    选链在提交时固化到修订与提交记录：分类、模板版本、插件配置与输入修订清单快照在分析任务上；
                    同一修订重新选链会新建运行并保留历史，执行顺序以模板发布版本为准。
                  </Typography.Paragraph>
                  {!activeRevision ? (
                    <Empty description="先选择修订查看分析链" />
                  ) : (
                    <>
                      <Descriptions size="small" column={4} bordered style={{ marginBottom: 12 }}>
                        <Descriptions.Item label="当前选链">
                          {revisionAnalysisMode ? (
                            <Tag color={ANALYSIS_MODE_COLOR[revisionAnalysisMode]}>
                              {ANALYSIS_MODE_LABEL[revisionAnalysisMode] ?? revisionAnalysisMode}
                            </Tag>
                          ) : (
                            <Typography.Text type="secondary">未记录</Typography.Text>
                          )}
                        </Descriptions.Item>
                        <Descriptions.Item label="模板">
                          {activeRevision.analysisTemplateKey
                            ? `${activeRevision.analysisTemplateKey} v${activeRevision.analysisTemplateVersion ?? '-'}`
                            : '-'}
                        </Descriptions.Item>
                        <Descriptions.Item label="运行">
                          {activeRevision.analysisRunId ?? '-'}
                        </Descriptions.Item>
                        <Descriptions.Item label="操作">
                          {canContribute && (
                            <Button size="small" onClick={openReselect}>
                              重新选链
                            </Button>
                          )}
                        </Descriptions.Item>
                      </Descriptions>
                      <Table<AnalysisRunView>
                        rowKey="id"
                        size="small"
                        pagination={false}
                        loading={analysisLoading}
                        columns={analysisColumns}
                        dataSource={analysisRuns}
                        expandable={{
                          expandedRowRender: (r) => (
                            <Table<AnalysisStepRunView>
                              rowKey="id"
                              size="small"
                              pagination={false}
                              columns={stepColumns}
                              dataSource={r.steps}
                            />
                          ),
                        }}
                        locale={{
                          emptyText: <Empty description="暂无分析运行（基础解析不创建运行）" />,
                        }}
                      />
                    </>
                  )}
                </>
              ),
            },
            {
              key: 'grants',
              label: '授权管理',
              children: (
                <>
                  <Typography.Paragraph type="secondary">
                    资料授权在来源策略与项目可见性基础上追加主体读写权限；维护人与 ADMIN 恒可管理。
                  </Typography.Paragraph>
                  {canManageGrant && (
                    <Form
                      form={grantForm}
                      layout="inline"
                      style={{ marginBottom: 12 }}
                      initialValues={{ subjectType: 'USER', permission: 'READ' }}
                    >
                      <Form.Item name="subjectType" label="主体">
                        <Select style={{ width: 110 }} options={MATERIAL_SUBJECT_TYPE_OPTIONS} />
                      </Form.Item>
                      <Form.Item
                        name="subjectId"
                        label="主体 ID"
                        rules={[{ required: true, message: '填写主体 ID' }]}
                      >
                        <Input placeholder="用户/角色/部门/项目 ID" style={{ width: 220 }} />
                      </Form.Item>
                      <Form.Item name="permission" label="权限">
                        <Select style={{ width: 110 }} options={MATERIAL_PERMISSION_OPTIONS} />
                      </Form.Item>
                      <Form.Item>
                        <Button type="primary" loading={granting} onClick={onAddGrant}>
                          授权
                        </Button>
                      </Form.Item>
                    </Form>
                  )}
                  {canManageGrant ? (
                    <Table<MaterialGrant>
                      rowKey="id"
                      size="small"
                      pagination={false}
                      loading={grantsLoading}
                      columns={grantColumns}
                      dataSource={grants}
                      locale={{ emptyText: <Empty description="暂无独立授权（维护人/ADMIN 可直接访问）" /> }}
                    />
                  ) : (
                    <Empty description="无权管理资料授权（仅维护人/授权管理人或管理员）" />
                  )}
                </>
              ),
            },
          ]}
        />
      </>
    )
  }, [material, detail, loading, activeRevision, outline, outlineLoading, sections, activeSection, sectionBody, sectionInfo, sectionLoading, grants, grantsLoading, canManageGrant, canContribute, granting, analysisRuns, analysisLoading, revisionAnalysisMode])

  return (
    <>
      <Drawer
        title="资料详情"
      width={DRAWER_SCREEN}
      open={open}
      onClose={onClose}
      destroyOnHidden
      extra={
        material ? (
          <Space>
            <Tag color="blue">{material.sourceInstanceId}</Tag>
            <Tag>{material.status === 'ARCHIVED' ? '已归档' : '有效'}</Tag>
            <Typography.Text type="secondary">敏感级：{SENSITIVITY_LABEL[material.sensitivity] ?? material.sensitivity}</Typography.Text>
          </Space>
        ) : null
      }
    >
        <Spin spinning={loading && !detail}>{body}</Spin>
        {detail && detail.revisions.some((r) => r.parseStatus === 'FAILED') && (
          <Alert
            style={{ marginTop: 12 }}
            type="warning"
            showIcon
            message="存在解析失败的修订，可尝试重试解析；重试不改变修订内容摘要。"
          />
        )}
      </Drawer>
      <Modal
        title="重新选链"
        open={reselectOpen}
        onCancel={() => setReselectOpen(false)}
        onOk={doReselect}
        confirmLoading={reselection}
        okButtonProps={{ disabled: !reselectValue }}
        okText="创建新运行"
      >
        <Typography.Paragraph type="secondary">
          重新选链会基于该修订当前分类新建分析运行，旧运行历史保留；可选链已按内容类型优先、业务领域其次过滤。
        </Typography.Paragraph>
        <Select
          style={{ width: '100%' }}
          loading={reselectLoading}
          value={reselectValue}
          onChange={setReselectValue}
          placeholder="选择兼容的分析链"
          options={reselectOptions.map((r) => ({
            value: r.templateVersionId,
            label: `${r.templateName} v${r.templateVersion}（内容类型命中 ${r.contentTypeMatches} 项）`,
          }))}
        />
      </Modal>
    </>
  )
}
