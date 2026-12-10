// CAP-119 资料详情抽屉：修订列表、章节目录与分页正文阅读、原件下载、解析重试、资料授权。
// 全部读取经 KnowledgeAccessGateway（资料级 ACL，未授权 404）。
// CAP-120 FR-03 顶部状态流水线（已接收→已解析→AI 分析→转草稿与审核），按当前状态给唯一主按钮。
import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react'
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
  Steps,
  Table,
  Tabs,
  Tag,
  Typography,
  message,
} from 'antd'
import type { ColumnsType } from 'antd/es/table'
import { DeleteOutlined, DownloadOutlined, ReloadOutlined } from '@ant-design/icons'
import {
  addMaterialGrant,
  createMultiMaterialAnalysis,
  deleteMaterial,
  downloadOriginal,
  flowBackAnalysisDrafts,
  getAnalysisResult,
  getMaterial,
  getOutline,
  getSection,
  listAnalysisRecommendations,
  listMaterialGrants,
  listMaterials,
  listRevisionAnalysisRuns,
  removeMaterialGrant,
  reselectAnalysisChain,
  retryAnalysisRun,
  retryParse,
} from '../api'
import type {
  AnalysisRecommendationView,
  AnalysisResultView,
  AnalysisRunView,
  AnalysisStepRunView,
  MaterialDetail,
  MaterialGrant,
  MaterialView,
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
  /** 资料在抽屉内被删除后回调（列表刷新） */
  onDeleted?: () => void
}

const ACCESS_MODE_LABEL: Record<string, string> = Object.fromEntries(
  ACCESS_MODE_OPTIONS.map((o) => [o.value, o.label]),
)

/** FR-14 结构化结果字段兜底（模型输出经服务端校验，这里只做渲染防御）。 */
function strList(value: unknown): string[] {
  return Array.isArray(value) ? value.map((v) => String(v)) : []
}

function rowList(value: unknown): Record<string, unknown>[] {
  return Array.isArray(value) ? (value as Record<string, unknown>[]) : []
}

function evidenceText(value: unknown): string {
  const rows = rowList(value)
  if (rows.length === 0) return '-'
  return rows
    .map((e) => `${e.revisionId ?? ''} ${e.locatorType ?? ''}:${e.locator ?? ''}`.trim())
    .join('；')
}

function applicabilityText(value: unknown): string {
  const rows = rowList(value)
  if (rows.length === 0) return '-'
  return rows
    .map((a) => {
      const base = [a.dimension, a.operator, a.value ?? a.startValue ?? ''].filter(Boolean).join(' ')
      return a.unit ? `${base}${a.unit}` : base
    })
    .join('；')
}

export default function MaterialDetailDrawer({ materialId, open, onClose, initialTab = 'revisions', onDeleted }: Props) {
  const { canAction } = usePermissions()
  const canContribute = canAction('admin.knowledge.action.contribute')
  const canManageGrant = canAction('admin.knowledge.action.manage-grant')

  const [detail, setDetail] = useState<MaterialDetail | null>(null)
  const [loading, setLoading] = useState(false)
  const [activeTab, setActiveTab] = useState<string>(initialTab)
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
  // FR-14：分析结果查看（抽屉内「分析结果」页签，不再叠弹窗）与多资料分析
  const [resultLoading, setResultLoading] = useState(false)
  const [result, setResult] = useState<AnalysisResultView | null>(null)
  const [resultRun, setResultRun] = useState<AnalysisRunView | null>(null)
  const [multiOpen, setMultiOpen] = useState(false)
  const [multiMaterialIds, setMultiMaterialIds] = useState<string[]>([])
  const [multiMaterials, setMultiMaterials] = useState<MaterialView[]>([])
  const [multiMaterialsLoading, setMultiMaterialsLoading] = useState(false)
  const [multiTemplateValue, setMultiTemplateValue] = useState<string | undefined>()
  const [multiCreating, setMultiCreating] = useState(false)
  // FR-15：候选回流（默认全选，用户可取消勾选）
  const [flowBackIndexes, setFlowBackIndexes] = useState<number[]>([])
  const [flowBacking, setFlowBacking] = useState(false)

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
      setResult(null)
      setResultRun(null)
      setMultiOpen(false)
      setMultiMaterialIds([])
      setMultiMaterials([])
      setMultiTemplateValue(undefined)
      setFlowBackIndexes([])
      setFlowBacking(false)
      return
    }
    setActiveTab(initialTab)
    load()
    // initialTab 只在打开瞬间生效，不随父级后续渲染重置用户已切页签
    // eslint-disable-next-line react-hooks/exhaustive-deps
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

  /** FR-14 结果查看：切到抽屉内「分析结果」页签，避免抽屉上再叠弹窗。 */
  const openResult = async (run: AnalysisRunView) => {
    setResultRun(run)
    setResult(null)
    setFlowBackIndexes([])
    setActiveTab('result')
    setResultLoading(true)
    try {
      const loaded = await getAnalysisResult(run.id)
      setResult(loaded)
      setFlowBackIndexes(loaded.candidates.map((_, i) => i))
    } catch (e) {
      showError(e, '加载分析结果失败')
    } finally {
      setResultLoading(false)
    }
  }

  /** FR-15 回流：选中候选生成新草稿（走 FR-05 审核发布，不覆盖历史）。 */
  const doFlowBack = async () => {
    if (!resultRun || flowBackIndexes.length === 0) return
    setFlowBacking(true)
    try {
      const drafts = await flowBackAnalysisDrafts(
        resultRun.id,
        [...flowBackIndexes].sort((a, b) => a - b),
      )
      message.success(`已回流 ${drafts.length} 份草稿，进入审核发布流程`)
      setActiveTab('analysis')
    } catch (e) {
      showError(e, '回流分析成果失败')
    } finally {
      setFlowBacking(false)
    }
  }

  const openMulti = () => {
    if (!activeRevision) return
    setMultiOpen(true)
    setMultiMaterialIds([])
    setMultiMaterials([])
    setMultiTemplateValue(undefined)
    setMultiMaterialsLoading(true)
    listMaterials()
      .then((rows) => setMultiMaterials(rows.filter((m) => m.id !== materialId)))
      .catch((e) => showError(e, '加载候选资料失败'))
      .finally(() => setMultiMaterialsLoading(false))
    setReselectLoading(true)
    listAnalysisRecommendations(
      activeRevision.businessDomains.map((d) => d.code),
      activeRevision.contentTypes.map((c) => c.code),
    )
      .then(setReselectOptions)
      .catch(() => setReselectOptions([]))
      .finally(() => setReselectLoading(false))
  }

  /** 多资料分析：主资料为当前修订，其余资料取各自最新修订。 */
  const doMulti = async () => {
    if (!activeRevision || !multiTemplateValue || multiMaterialIds.length === 0) return
    setMultiCreating(true)
    try {
      const others = await Promise.all(
        multiMaterialIds.map(async (id) => {
          const d = await getMaterial(id)
          const latest = [...d.revisions].sort((a, b) => b.revisionNo - a.revisionNo)[0]
          return latest?.id
        }),
      )
      const revisionIds = [activeRevision.id, ...others.filter((id): id is string => !!id)]
      const run = await createMultiMaterialAnalysis(revisionIds, multiTemplateValue)
      message.success(`已创建多资料分析运行（${run.inputRevisionIds.length} 份资料）`)
      setMultiOpen(false)
      loadAnalysisRuns()
    } catch (e) {
      showError(e, '创建多资料分析失败')
    } finally {
      setMultiCreating(false)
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
      title: '路由',
      dataIndex: 'aiRoute',
      width: 90,
      render: (v: string | null) =>
        v ? (
          <Tag color={v === 'RUNNER' ? 'purple' : 'default'}>
            {v === 'RUNNER' ? 'Runner' : '模型直连'}
          </Tag>
        ) : (
          '-'
        ),
    },
    {
      title: '执行端',
      key: 'endpoint',
      width: 220,
      render: (_, s) =>
        s.aiSessionId ? (
          <Typography.Text copyable style={{ fontSize: 12 }} ellipsis>
            会话 {s.aiSessionId}
          </Typography.Text>
        ) : (
          (s.aiModel ?? '-')
        ),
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
    {
      title: '复用 / 失效',
      key: 'reuse',
      width: 220,
      render: (_, s) =>
        s.reuseSourceStepRunId ? (
          <Typography.Text type="secondary" style={{ fontSize: 12 }} ellipsis>
            复用 {s.reuseSourceStepRunId}
          </Typography.Text>
        ) : s.invalidatedReason ? (
          <Typography.Text
            type="warning"
            style={{ fontSize: 12 }}
            ellipsis={{ tooltip: s.invalidatedReason }}
          >
            {s.invalidatedReason}
          </Typography.Text>
        ) : (
          '-'
        ),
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
      width: 150,
      render: (_, r) => (
        <Space size={4}>
          <Button type="link" style={{ padding: 0 }} onClick={() => openResult(r)}>
            结果
          </Button>
          {(r.status === 'FAILED' || r.status === 'SKIPPED') && canContribute && (
            <Button
              size="small"
              loading={retryingRunId === r.id}
              onClick={() => onRetryRun(r)}
            >
              重试
            </Button>
          )}
        </Space>
      ),
    },
  ]

  const sections = outline?.sections ?? []
  const material = detail?.material
  const revisionAnalysisMode = activeRevision?.analysisMode ?? null

  /** 头部快捷下载：取当前选中修订的原件（行级下载仍在修订表）。 */
  const onDownloadLatest = () => {
    if (!activeRevision) return
    downloadOriginal(activeRevision).catch((e) => showError(e, '下载原件失败'))
  }

  /** 抽屉内删除：后端对排队/执行中分析任务返回 409，成功后关闭抽屉并通知列表刷新。 */
  const onDelete = () => {
    if (!material) return
    Modal.confirm({
      centered: true,
      title: '删除资料？',
      content: `将删除资料「${material.title}」及其全部修订、解析产物、分析任务与授权（不影响已回流生成的知识草稿）。`,
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteMaterial(material.id)
          message.success('已删除')
          onClose()
          onDeleted?.()
        } catch (e) {
          showError(e, '删除失败')
        }
      },
    })
  }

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
            AI 分析进行中，完成后可在这里查看结果转草稿
          </Typography.Text>
        )
      } else if (succeeded) {
        action = (
          <Button type="primary" onClick={() => void openResult(succeeded)}>
            查看结果，转草稿
          </Button>
        )
      } else if (failed) {
        action = (
          <Button type="primary" loading={retryingRunId === failed.id} onClick={() => void onRetryRun(failed)}>
            重试分析
          </Button>
        )
      } else {
        action = (
          <Button type="primary" onClick={openReselect}>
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
          marginBottom: 16,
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
  }, [material, activeRevision, analysisRuns, canContribute, retryingRunId])

  // FR-14/FR-15 分析结果页签内容（原叠层弹窗迁入抽屉内，避免「抽屉套弹窗」两层遮罩）
  const resultPanel = (
    <Spin spinning={resultLoading}>
      {!result ? (
        <Empty
          description={
            resultRun ? '结果加载中…' : '先从顶部流水线或「分析链」页签打开一次分析结果'
          }
        />
      ) : (
        <>
          {resultRun && (
            <Typography.Paragraph type="secondary">
              运行 {resultRun.id} · {resultRun.templateKey ?? resultRun.mode} v
              {resultRun.templateVersion ?? '-'}
            </Typography.Paragraph>
          )}
          <Descriptions size="small" column={2} bordered style={{ marginBottom: 12 }}>
            <Descriptions.Item label="输入修订" span={2}>
              <Space size={[4, 4]} wrap>
                {result.inputRevisionIds.map((id) => (
                  <Tag key={id} color={id === result.revisionId ? 'blue' : undefined}>
                    {id}
                    {id === result.revisionId ? '（主资料）' : ''}
                  </Tag>
                ))}
              </Space>
            </Descriptions.Item>
            <Descriptions.Item label="状态">
              <Tag color={ANALYSIS_RUN_STATUS_COLOR[result.status]}>
                {ANALYSIS_RUN_STATUS_LABEL[result.status] ?? result.status}
              </Tag>
            </Descriptions.Item>
            <Descriptions.Item label="分析链">
              {result.templateKey ? `${result.templateKey} v${result.templateVersion ?? '-'}` : '-'}
            </Descriptions.Item>
          </Descriptions>
          {result.error && <Alert type="error" showIcon message={result.error} style={{ marginBottom: 12 }} />}
          <Typography.Title level={5}>摘要</Typography.Title>
          <Typography.Paragraph style={{ whiteSpace: 'pre-wrap' }}>
            {typeof result.summary === 'string' ? result.summary : result.summary ? JSON.stringify(result.summary) : '暂无摘要'}
          </Typography.Paragraph>
          <Typography.Title level={5}>分类建议</Typography.Title>
          <Space size={[4, 4]} wrap style={{ marginBottom: 12 }}>
            {strList(result.classification.businessDomains).map((c) => (
              <Tag key={`d-${c}`}>{c}</Tag>
            ))}
            {strList(result.classification.contentTypes).map((c) => (
              <Tag key={`t-${c}`} color="blue">
                {c}
              </Tag>
            ))}
            {strList(result.classification.businessDomains).length === 0
              && strList(result.classification.contentTypes).length === 0 && (
                <Typography.Text type="secondary">暂无建议（AI 建议与人工确认值分别保存，不覆盖原分类）</Typography.Text>
              )}
          </Space>
          <Typography.Title level={5}>候选知识</Typography.Title>
          <Table<Record<string, unknown>>
            rowKey={(_, i) => String(i)}
            size="small"
            pagination={false}
            dataSource={result.candidates}
            rowSelection={{
              selectedRowKeys: flowBackIndexes.map(String),
              onChange: (keys) => setFlowBackIndexes(keys.map((k) => Number(k))),
            }}
            locale={{ emptyText: <Empty description="暂无候选知识" /> }}
            columns={[
              { title: '标题', dataIndex: 'title' },
              { title: '结论', dataIndex: 'conclusion' },
              {
                title: '适用条件',
                key: 'applicability',
                render: (_, c) => applicabilityText(c.applicability),
              },
              {
                title: '待核实',
                dataIndex: 'needsVerification',
                width: 90,
                render: (v: unknown) => (v ? <Tag color="orange">待核实</Tag> : '-'),
              },
              {
                title: '证据（修订 + 章节/页码/单元格）',
                dataIndex: 'evidence',
                render: (v: unknown) => evidenceText(v),
              },
            ]}
          />
          <Space style={{ marginTop: 8, marginBottom: 8 }} wrap>
            <Button
              type="primary"
              size="small"
              loading={flowBacking}
              disabled={result.status !== 'SUCCEEDED' || flowBackIndexes.length === 0}
              onClick={doFlowBack}
            >
              回流为草稿（{flowBackIndexes.length}）
            </Button>
            <Typography.Text type="secondary">
              已确认候选生成新草稿，保留上游分析任务、证据与授权输入清单；AI 分类仅作建议，需人工确认后发布。
            </Typography.Text>
          </Space>
          {result.differences.length > 0 && (
            <>
              <Typography.Title level={5} style={{ marginTop: 16 }}>版本 / 环境差异</Typography.Title>
              <List
                size="small"
                dataSource={result.differences}
                renderItem={(d) => (
                  <List.Item>
                    <Space>
                      <Tag color="purple">{String(d.type ?? 'OTHER')}</Tag>
                      <span>{String(d.description ?? '')}</span>
                      {d.needsVerification ? <Tag color="orange">待核实</Tag> : null}
                    </Space>
                  </List.Item>
                )}
              />
            </>
          )}
          {result.conflicts.length > 0 && (
            <>
              <Typography.Title level={5} style={{ marginTop: 16 }}>同条件冲突</Typography.Title>
              <List
                size="small"
                dataSource={result.conflicts}
                renderItem={(c) => (
                  <List.Item>
                    <Space>
                      <span>{String(c.description ?? '')}</span>
                      {c.needsVerification ? <Tag color="orange">待核实</Tag> : null}
                    </Space>
                  </List.Item>
                )}
              />
            </>
          )}
          {(result.evidenceGaps.length > 0 || result.pendingReview.length > 0) && (
            <Alert
              style={{ marginTop: 16 }}
              type="warning"
              showIcon
              message="证据缺口 / 待核实"
              description={
                <>
                  {result.evidenceGaps.length > 0 && (
                    <div>证据缺口：{result.evidenceGaps.join('；')}</div>
                  )}
                  {result.pendingReview.length > 0 && (
                    <div>待核实：{result.pendingReview.join('；')}</div>
                  )}
                </>
              }
            />
          )}
          <Typography.Title level={5} style={{ marginTop: 16 }}>执行步骤</Typography.Title>
          <Table
            rowKey="stepRunId"
            size="small"
            pagination={false}
            dataSource={result.steps}
            columns={[
              { title: '顺序', dataIndex: 'order', width: 60 },
              { title: '步骤', dataIndex: 'name' },
              {
                title: '插件',
                key: 'plugin',
                width: 220,
                render: (_, s) => `${s.pluginId}@${s.pluginVersion}`,
              },
              {
                title: '状态',
                dataIndex: 'status',
                width: 100,
                render: (v: string) => (
                  <Tag color={ANALYSIS_STEP_STATUS_COLOR[v]}>
                    {ANALYSIS_STEP_STATUS_LABEL[v] ?? v}
                  </Tag>
                ),
              },
            ]}
          />
        </>
      )}
    </Spin>
  )

  const body = useMemo(() => {
    if (!material) return <Empty description="选择左侧资料查看详情" />
    return (
      <>
        {pipeline}
        {/* 与项目详情同款：非边框小密度描述列表，标题/状态已在抽屉头部 */}
        <Descriptions size="small" column={{ xs: 1, sm: 2 }} style={{ marginBottom: 8 }}>
          <Descriptions.Item label="维护人">{material.maintainer}</Descriptions.Item>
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
          activeKey={activeTab}
          onChange={setActiveTab}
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
                            <Space>
                              <Button size="small" onClick={openReselect}>
                                重新选链
                              </Button>
                              <Button size="small" onClick={openMulti}>
                                多资料分析
                              </Button>
                            </Space>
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
            // 分析结果页签只在打开过一次结果后出现，避免常驻空页签
            ...(resultRun
              ? [{ key: 'result', label: '分析结果', children: resultPanel }]
              : []),
          ]}
        />
      </>
    )
  }, [material, detail, loading, pipeline, activeTab, activeRevision, outline, outlineLoading, sections, activeSection, sectionBody, sectionInfo, sectionLoading, grants, grantsLoading, canManageGrant, canContribute, granting, analysisRuns, analysisLoading, revisionAnalysisMode, resultRun, resultPanel])

  return (
    <>
      {/* 头部对齐项目详情：名称 + ID + 状态/敏感级标签，动作按钮收进 extra */}
      <Drawer
        title={
          material ? (
            <Space size={8}>
              <Typography.Text strong ellipsis style={{ maxWidth: 420 }}>
                {material.title}
              </Typography.Text>
              <Typography.Text code>{material.id}</Typography.Text>
              <Tag color={material.status === 'ARCHIVED' ? 'default' : 'green'}>
                {material.status === 'ARCHIVED' ? '已归档' : '有效'}
              </Tag>
              <SensitivityTag value={material.sensitivity} />
            </Space>
          ) : (
            '资料详情'
          )
        }
        width={DRAWER_SCREEN}
        open={open}
        onClose={onClose}
        destroyOnHidden
        extra={
          material ? (
            <Space>
              <Button icon={<ReloadOutlined />} onClick={load}>
                刷新
              </Button>
              {activeRevision?.attachmentId && (
                <Button icon={<DownloadOutlined />} onClick={onDownloadLatest}>
                  原件
                </Button>
              )}
              {canContribute && (
                <Button danger icon={<DeleteOutlined />} onClick={onDelete}>
                  删除
                </Button>
              )}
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
        title={analysisRuns.length === 0 ? '发起 AI 分析' : '重新选链'}
        open={reselectOpen}
        onCancel={() => setReselectOpen(false)}
        onOk={doReselect}
        confirmLoading={reselection}
        okButtonProps={{ disabled: !reselectValue }}
        okText="创建分析运行"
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
      <Modal
        title="多资料分析"
        open={multiOpen}
        onCancel={() => setMultiOpen(false)}
        onOk={doMulti}
        confirmLoading={multiCreating}
        okButtonProps={{ disabled: !multiTemplateValue || multiMaterialIds.length === 0 }}
        okText="创建运行"
      >
        <Typography.Paragraph type="secondary">
          当前修订作为主资料（分类兼容性按它判定），其余资料取各自最新修订；一次最多 10 份，
          全部资料须对当前用户可读，读取与产物落库前服务端会再次校验权限。
        </Typography.Paragraph>
        <Form layout="vertical">
          <Form.Item label="协同资料">
            <Select
              mode="multiple"
              style={{ width: '100%' }}
              loading={multiMaterialsLoading}
              value={multiMaterialIds}
              onChange={(ids: string[]) => setMultiMaterialIds(ids.slice(0, 9))}
              placeholder="选择一起分析的资料（可多选）"
              options={multiMaterials.map((m) => ({
                value: m.id,
                label: `${m.title}（第 ${m.latestRevisionNo} 版）`,
              }))}
            />
          </Form.Item>
          <Form.Item label="分析链">
            <Select
              style={{ width: '100%' }}
              loading={reselectLoading}
              value={multiTemplateValue}
              onChange={setMultiTemplateValue}
              placeholder="选择兼容的分析链"
              options={reselectOptions.map((r) => ({
                value: r.templateVersionId,
                label: `${r.templateName} v${r.templateVersion}（内容类型命中 ${r.contentTypeMatches} 项）`,
              }))}
            />
          </Form.Item>
        </Form>
      </Modal>
    </>
  )
}
