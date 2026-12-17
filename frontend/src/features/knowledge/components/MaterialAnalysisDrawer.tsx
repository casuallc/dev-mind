// CAP-119 资料分析链抽屉：从资料列表操作列「分析链」或资料详情页流水线进入。
// 含当前选链、运行历史（步骤展开）、重新选链 / 多资料分析 / 结果查看与候选回流（FR-11~15）。
import { useCallback, useEffect, useRef, useState } from 'react'
import {
  Alert,
  Button,
  Descriptions,
  Drawer,
  Empty,
  Form,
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
  createMultiMaterialAnalysis,
  deleteAnalysisRun,
  flowBackAnalysisDrafts,
  getAnalysisResult,
  getMaterial,
  listAnalysisRecommendations,
  listMaterials,
  listRevisionAnalysisRuns,
  reselectAnalysisChain,
  retryAnalysisRun,
} from '../api'
import type {
  AnalysisRecommendationView,
  AnalysisResultView,
  AnalysisRunView,
  AnalysisStepRunView,
  MaterialDetail,
  MaterialView,
  RevisionView,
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
} from '../types'
import { fmtTime } from '../../../shared/utils/format'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_SCREEN } from '../../../shared/utils/overlay'
import { usePermissions } from '../../auth/usePermissions'
import { getUserSnapshot } from '../../auth/authStore'

/** 打开抽屉后自动执行的意图（详情页流水线主按钮直达）：开选链弹窗 / 查看某次运行结果。 */
export type AnalysisDrawerIntent =
  | { type: 'reselect' }
  | { type: 'result'; run: AnalysisRunView }
  | null

interface Props {
  materialId: string | null
  open: boolean
  onClose: () => void
  intent?: AnalysisDrawerIntent
  /** 运行状态变化（重试/新建运行/回流）后回调，详情页用来刷新流水线 */
  onRunsChanged?: () => void
}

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

export default function MaterialAnalysisDrawer({ materialId, open, onClose, intent = null, onRunsChanged }: Props) {
  const { canAction } = usePermissions()
  const canContribute = canAction('admin.knowledge.action.contribute')
  // FR-23 运行删除：创建人本人或 manage-analysis 授权（最终边界在后端）
  const canManageAnalysis = canAction('admin.knowledge.action.manage-analysis')
  const currentUsername = getUserSnapshot()?.username ?? null
  const canDeleteRun = (r: AnalysisRunView) =>
    ['SUCCEEDED', 'FAILED', 'SKIPPED'].includes(r.status) &&
    (canManageAnalysis || (currentUsername != null && r.createdBy === currentUsername))

  const [detail, setDetail] = useState<MaterialDetail | null>(null)
  const [detailLoading, setDetailLoading] = useState(false)
  const [activeRevision, setActiveRevision] = useState<RevisionView | null>(null)
  const [analysisRuns, setAnalysisRuns] = useState<AnalysisRunView[]>([])
  const [analysisLoading, setAnalysisLoading] = useState(false)
  const [reselectOpen, setReselectOpen] = useState(false)
  const [reselectOptions, setReselectOptions] = useState<AnalysisRecommendationView[]>([])
  const [reselectLoading, setReselectLoading] = useState(false)
  const [reselectValue, setReselectValue] = useState<string | undefined>()
  const [reselection, setReselection] = useState(false)
  const [retryingRunId, setRetryingRunId] = useState<string | null>(null)
  // FR-14：结果与分析链共用一个抽屉，通过页签切换，避免双层 Drawer 与遮罩。
  const [activeTab, setActiveTab] = useState<'analysis' | 'result'>('analysis')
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
  // intent 每次打开只消费一次
  const intentConsumed = useRef(false)

  const openReselect = (rev: RevisionView | null = activeRevision) => {
    if (!rev) return
    setReselectOpen(true)
    setReselectValue(undefined)
    setReselectLoading(true)
    listAnalysisRecommendations(
      rev.businessDomains.map((d) => d.code),
      rev.contentTypes.map((c) => c.code),
    )
      .then(setReselectOptions)
      .catch(() => setReselectOptions([]))
      .finally(() => setReselectLoading(false))
  }

  const openResult = async (run: AnalysisRunView) => {
    setActiveTab('result')
    setResultRun(run)
    setResult(null)
    setFlowBackIndexes([])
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

  useEffect(() => {
    if (!open) {
      setDetail(null)
      setActiveRevision(null)
      setAnalysisRuns([])
      setReselectOpen(false)
      setActiveTab('analysis')
      setResult(null)
      setResultRun(null)
      setMultiOpen(false)
      setMultiMaterialIds([])
      setMultiMaterials([])
      setMultiTemplateValue(undefined)
      setFlowBackIndexes([])
      setFlowBacking(false)
      intentConsumed.current = false
      return
    }
    if (!materialId) return
    setDetailLoading(true)
    getMaterial(materialId)
      .then((d) => {
        setDetail(d)
        const latest = [...d.revisions].sort((a, b) => b.revisionNo - a.revisionNo)[0] ?? null
        setActiveRevision(latest)
        if (intent && !intentConsumed.current) {
          intentConsumed.current = true
          if (intent.type === 'result') void openResult(intent.run)
          else if (intent.type === 'reselect' && latest) openReselect(latest)
        }
      })
      .catch((e) => showError(e, '加载资料失败'))
      .finally(() => setDetailLoading(false))
    // intent 只在打开瞬间消费一次，不作为依赖
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, materialId])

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

  const onRetryRun = async (run: AnalysisRunView) => {
    setRetryingRunId(run.id)
    try {
      await retryAnalysisRun(run.id)
      message.success('已重新提交分析任务，成功步骤将复用')
      loadAnalysisRuns()
      onRunsChanged?.()
    } catch (e) {
      showError(e, '重试分析任务失败')
    } finally {
      setRetryingRunId(null)
    }
  }

  /** FR-23 运行删除：终态可删；排队/执行中与被回流草稿/批次/当前选链引用时后端 409 原样透出。 */
  const onDeleteRun = (run: AnalysisRunView) => {
    Modal.confirm({
      centered: true,
      title: '删除分析运行？',
      content: `将删除运行 ${run.id} 及其全部步骤与产物，不可恢复；被其他运行复用的步骤来源会降级为「来源已删除」。`,
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteAnalysisRun(run.id)
          message.success('已删除分析运行')
          loadAnalysisRuns()
          onRunsChanged?.()
        } catch (e) {
          showError(e, '删除分析运行失败')
        }
      },
    })
  }

  const doReselect = async () => {
    if (!activeRevision || !reselectValue) return
    setReselection(true)
    try {
      const run = await reselectAnalysisChain(activeRevision.id, reselectValue)
      message.success(`已按新分析链创建运行（${run.templateKey ?? run.mode}）`)
      setReselectOpen(false)
      loadAnalysisRuns()
      onRunsChanged?.()
    } catch (e) {
      showError(e, '重新选链失败')
    } finally {
      setReselection(false)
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
      onRunsChanged?.()
    } catch (e) {
      showError(e, '创建多资料分析失败')
    } finally {
      setMultiCreating(false)
    }
  }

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
      width: 180,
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
          {canDeleteRun(r) && (
            <Button size="small" danger onClick={() => onDeleteRun(r)}>
              删除
            </Button>
          )}
        </Space>
      ),
    },
  ]

  const revisions = detail?.revisions ?? []
  const revisionAnalysisMode = activeRevision?.analysisMode ?? null

  return (
    <>
      <Drawer
        title={
          activeTab === 'result'
            ? `分析结果${resultRun ? `：${resultRun.templateKey ?? resultRun.mode} v${resultRun.templateVersion ?? '-'}` : ''}`
            : detail
              ? `分析链：${detail.material.title}`
              : '分析链'
        }
        width={DRAWER_SCREEN}
        open={open}
        onClose={onClose}
        destroyOnHidden
      >
        <Tabs
          activeKey={activeTab}
          onChange={(key) => setActiveTab(key as 'analysis' | 'result')}
          items={[
            { key: 'analysis', label: '分析链' },
            { key: 'result', label: '分析结果' },
          ]}
        />
        {activeTab === 'analysis' && (
        <Spin spinning={detailLoading && !detail}>
          <Typography.Paragraph type="secondary">
            选链在提交时固化到修订与提交记录：分类、模板版本、插件配置与输入修订清单快照在分析任务上；
            同一修订重新选链会新建运行并保留历史，执行顺序以模板发布版本为准。
          </Typography.Paragraph>
          {!activeRevision ? (
            <Empty description={detail ? '该资料暂无修订' : '加载中'} />
          ) : (
            <>
              {revisions.length > 1 && (
                <Space style={{ marginBottom: 12 }}>
                  <Typography.Text type="secondary">修订</Typography.Text>
                  <Select
                    style={{ width: 200 }}
                    value={activeRevision.id}
                    onChange={(id) =>
                      setActiveRevision(revisions.find((r) => r.id === id) ?? activeRevision)
                    }
                    options={[...revisions]
                      .sort((a, b) => b.revisionNo - a.revisionNo)
                      .map((r) => ({ value: r.id, label: `第 ${r.revisionNo} 版（${r.parseStatus}）` }))}
                  />
                </Space>
              )}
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
                      <Button size="small" onClick={() => openReselect()}>
                        {analysisRuns.length === 0 ? '发起 AI 分析' : '重新选链'}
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
        </Spin>
        )}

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

      {activeTab === 'result' && (
        <Spin spinning={resultLoading}>
          {!result ? (
            <Empty description={resultRun ? '结果加载中…' : '请先在「分析链」页签选择一次运行查看结果'} />
          ) : (
            <>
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
      )}
      </Drawer>
    </>
  )
}
