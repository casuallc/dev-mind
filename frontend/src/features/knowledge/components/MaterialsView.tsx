// CAP-119 FR-01/02 资料视图：资料列表（按状态过滤 + 标题过滤）、接收异常核查。
// 提交资料抽屉由页面壳持有（extra 主操作），提交成功回调本视图跳详情页。
// 详情为二级页面（点标题或操作列「详情」进入）；操作列收纳高频动作：
// 分析链抽屉 / 原件下载（二次确认）/ 授权抽屉 / 删除；低频动作（阅读正文/修订切换）在详情页。
import {
  useCallback,
  useEffect,
  useImperativeHandle,
  useMemo,
  useState,
  type Ref,
} from 'react'
import {
  Button,
  Drawer,
  Empty,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
  message,
} from 'antd'
import type { ColumnsType } from 'antd/es/table'
import { useNavigate } from 'react-router-dom'
import FitTable from '../../../shared/components/FitTable'
import { fmtTime } from '../../../shared/utils/format'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'
import { isAdmin } from '../../auth/authStore'
import { usePermissions } from '../../auth/usePermissions'
import {
  deleteMaterial,
  downloadOriginal,
  getMaterial,
  listAnomalies,
  listMaterials,
  resolveAnomaly,
  retryParse,
} from '../api'
import type { AnomalyView, MaterialView, RevisionView } from '../types'
import { ACCESS_MODE_OPTIONS } from '../types'
import { ClassificationTags, ParseStatusTag, SensitivityTag, ClipText } from './labels'
import MaterialAnalysisDrawer from './MaterialAnalysisDrawer'
import MaterialGrantsDrawer from './MaterialGrantsDrawer'

export interface MaterialsViewHandle {
  reload: () => void
  /** 跳转资料详情页（提交成功等场景直接落详情） */
  openMaterial: (id: string) => void
}

const ACCESS_LABEL: Record<string, string> = Object.fromEntries(
  ACCESS_MODE_OPTIONS.map((o) => [o.value, o.label.split('（')[0]]),
)

/** CAP-120 FR-03 列表「进展」列：按解析态给出下一步指引 */
const MATERIAL_PROGRESS_HINT: Record<string, string> = {
  PENDING: '解析中…',
  PARSED: '已解析，可发起 AI 分析',
  PARTIAL: '部分解析，可发起分析',
  FAILED: '解析失败，可重试',
}

export default function MaterialsView({ ref }: { ref?: Ref<MaterialsViewHandle> }) {
  // 接收异常接口仅 ADMIN 可用（其他角色一律 404），菜单操作权限不足以放行
  const canResolveAnomaly = isAdmin()
  const { canAction } = usePermissions()
  const canContribute = canAction('admin.knowledge.action.contribute')
  const canManageGrant = canAction('admin.knowledge.action.manage-grant')

  const [rows, setRows] = useState<MaterialView[]>([])
  const [loading, setLoading] = useState(false)
  const [status, setStatus] = useState<string | undefined>()
  const [keyword, setKeyword] = useState('')
  const [analysisTarget, setAnalysisTarget] = useState<MaterialView | null>(null)
  const [grantTarget, setGrantTarget] = useState<MaterialView | null>(null)
  const [rowBusyId, setRowBusyId] = useState<string | null>(null)

  const [anomalyOpen, setAnomalyOpen] = useState(false)
  const [anomalies, setAnomalies] = useState<AnomalyView[]>([])
  const [anomalyLoading, setAnomalyLoading] = useState(false)

  const load = useCallback(() => {
    setLoading(true)
    listMaterials(status)
      .then(setRows)
      .catch((e) => showError(e, '加载资料失败'))
      .finally(() => setLoading(false))
  }, [status])

  useEffect(load, [load])

  const loadAnomalies = useCallback(() => {
    setAnomalyLoading(true)
    listAnomalies('OPEN')
      .then(setAnomalies)
      .catch((e) => showError(e, '加载接收异常失败'))
      .finally(() => setAnomalyLoading(false))
  }, [])

  useEffect(() => {
    if (canResolveAnomaly) loadAnomalies()
  }, [canResolveAnomaly, loadAnomalies])

  const navigate = useNavigate()
  const openMaterial = useCallback(
    (id: string) => navigate(`/admin/knowledge/materials/${encodeURIComponent(id)}`),
    [navigate],
  )

  useImperativeHandle(ref, () => ({ reload: load, openMaterial }), [load, openMaterial])

  const filtered = useMemo(() => {
    const kw = keyword.trim().toLowerCase()
    if (!kw) return rows
    return rows.filter(
      (r) =>
        r.title.toLowerCase().includes(kw) ||
        r.sourceRecordId.toLowerCase().includes(kw) ||
        r.id.toLowerCase().includes(kw),
    )
  }, [rows, keyword])

  const onResolve = (anomaly: AnomalyView) => {
    resolveAnomaly(anomaly.id)
      .then(() => {
        message.success('异常已核查关闭')
        loadAnomalies()
      })
      .catch((e) => showError(e, '核查异常失败'))
  }

  /** 行内动作需修订对象（列表行不含修订），先取详情拿最新修订再执行。 */
  const withLatestRevision = async (
    row: MaterialView,
    act: (revision: RevisionView) => Promise<void>,
  ) => {
    setRowBusyId(row.id)
    try {
      const d = await getMaterial(row.id)
      const latest = [...d.revisions].sort((a, b) => b.revisionNo - a.revisionNo)[0]
      if (!latest) {
        message.warning('该资料暂无修订')
        return
      }
      await act(latest)
    } catch (e) {
      showError(e, '操作失败')
    } finally {
      setRowBusyId(null)
    }
  }

  const onDownloadRow = (row: MaterialView) => {
    Modal.confirm({
      title: '下载原件？',
      content: `将下载「${row.title}」最新版（第 ${row.latestRevisionNo} 版）的原件文件。`,
      okText: '下载',
      onOk: () =>
        withLatestRevision(row, async (revision) => {
          if (!revision.attachmentId) {
            message.info('最新版无原件附件（纯文本录入）')
            return
          }
          await downloadOriginal(revision)
        }),
    })
  }

  const onRetryParseRow = (row: MaterialView) =>
    void withLatestRevision(row, async (revision) => {
      const run = await retryParse(revision.id)
      message.success(`已重新解析：${run.artifact.status}`)
      load()
    })

  /** 资料硬删除：后端对排队/执行中的分析任务返回 409，这里原样透出。 */
  const onDeleteRow = (row: MaterialView) => {
    Modal.confirm({
      centered: true,
      title: '删除资料？',
      content: `将删除资料「${row.title}」及其全部修订、解析产物、分析任务与授权（不影响已回流生成的知识草稿）。`,
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        try {
          await deleteMaterial(row.id)
          message.success('已删除')
          load()
        } catch (e) {
          showError(e, '删除失败')
        }
      },
    })
  }

  const columns: ColumnsType<MaterialView> = [
    {
      title: '标题',
      dataIndex: 'title',
      render: (v: string, r) => (
        <Typography.Link onClick={() => openMaterial(r.id)}>
          <ClipText text={v} max={80} />
        </Typography.Link>
      ),
    },
    { title: '来源记录', dataIndex: 'sourceRecordId', width: 150 },
    {
      title: '访问范围',
      dataIndex: 'accessMode',
      width: 110,
      render: (v: string, r) => (
        <Space size={4}>
          <span>{ACCESS_LABEL[v] ?? v}</span>
          {r.projectId && <Tag>{r.projectId}</Tag>}
        </Space>
      ),
    },
    {
      title: '敏感级',
      dataIndex: 'sensitivity',
      width: 110,
      render: (v: string) => <SensitivityTag value={v} />,
    },
    {
      title: '解析',
      dataIndex: 'parseStatus',
      width: 100,
      render: (v: string) => <ParseStatusTag value={v} />,
    },
    {
      // CAP-120 FR-03 列表级下一步提示（分析状态以详情页流水线为准，列表不带分析字段）
      title: '进展',
      key: 'progress',
      width: 170,
      render: (_, r) => {
        const hint = MATERIAL_PROGRESS_HINT[r.parseStatus]
        return hint ? (
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {hint}
          </Typography.Text>
        ) : (
          '-'
        )
      },
    },
    {
      title: '分类',
      key: 'class',
      width: 240,
      render: (_, r) => (
        <Space size={[4, 4]} wrap>
          <ClassificationTags values={r.businessDomains} />
          <ClassificationTags values={r.contentTypes} />
        </Space>
      ),
    },
    { title: '维护人', dataIndex: 'maintainer', width: 130 },
    { title: '最新版本', dataIndex: 'latestRevisionNo', width: 90, render: (n: number) => `第 ${n} 版` },
    { title: '更新时间', dataIndex: 'updatedAt', width: 170, render: (v: string) => fmtTime(v) },
    {
      title: '操作',
      key: 'op',
      width: 290,
      render: (_, r) => (
        <Space size={0} wrap>
          <Button type="link" style={{ padding: 0 }} onClick={() => openMaterial(r.id)}>
            详情
          </Button>
          <Button type="link" style={{ padding: 0 }} onClick={() => setAnalysisTarget(r)}>
            分析链
          </Button>
          <Button
            type="link"
            style={{ padding: 0 }}
            loading={rowBusyId === r.id}
            onClick={() => onDownloadRow(r)}
          >
            原件
          </Button>
          {canContribute && r.parseStatus === 'FAILED' && (
            <Button
              type="link"
              style={{ padding: 0 }}
              loading={rowBusyId === r.id}
              onClick={() => onRetryParseRow(r)}
            >
              重试解析
            </Button>
          )}
          {canManageGrant && (
            <Button type="link" style={{ padding: 0 }} onClick={() => setGrantTarget(r)}>
              授权
            </Button>
          )}
          {canContribute && (
            <Button type="link" style={{ padding: 0 }} danger onClick={() => onDeleteRow(r)}>
              删除
            </Button>
          )}
        </Space>
      ),
    },
  ]

  return (
    <div style={{ display: 'flex', flexDirection: 'column', flex: 1, minHeight: 0 }}>
      <Typography.Paragraph type="secondary" style={{ marginBottom: 8 }}>
        资料是知识的原料。点标题或「详情」进入详情页按流水线推进：AI 分析 → 候选转草稿 → 到「知识库」页签提交审核发布；
        操作列可直接看分析链、下载原件、重试解析、管理授权、删除。
      </Typography.Paragraph>
      <div style={{ display: 'flex', gap: 8, marginBottom: 12, flexWrap: 'wrap' }}>
        <Input.Search
          allowClear
          placeholder="按标题/来源记录/ID 过滤"
          style={{ width: 280 }}
          onSearch={setKeyword}
          onChange={(e) => !e.target.value && setKeyword('')}
        />
        <Select
          allowClear
          placeholder="全部状态"
          style={{ width: 140 }}
          value={status}
          onChange={setStatus}
          options={[
            { value: 'ACTIVE', label: '有效' },
            { value: 'ARCHIVED', label: '已归档' },
          ]}
        />
        {canResolveAnomaly && (
          <Button onClick={() => (setAnomalyOpen(true), loadAnomalies())}>
            接收异常{anomalies.length > 0 ? `（${anomalies.length}）` : ''}
          </Button>
        )}
      </div>
      <FitTable<MaterialView>
        rowKey="id"
        loading={loading}
        columns={columns}
        dataSource={filtered}
        pagination={{ defaultPageSize: 10, showSizeChanger: true, showTotal: (t) => `共 ${t} 条` }}
        locale={{
          emptyText: (
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description="尚无资料；点右上角「提交资料」上传文件或粘贴文本"
            />
          ),
        }}
      />

      <MaterialAnalysisDrawer
        materialId={analysisTarget?.id ?? null}
        open={analysisTarget != null}
        onClose={() => setAnalysisTarget(null)}
      />

      <MaterialGrantsDrawer
        materialId={grantTarget?.id ?? null}
        materialTitle={grantTarget?.title}
        open={grantTarget != null}
        onClose={() => setGrantTarget(null)}
      />

      <Drawer
        title="接收异常"
        width={DRAWER_DEFAULT}
        open={anomalyOpen}
        onClose={() => setAnomalyOpen(false)}
        destroyOnHidden
      >
        <Typography.Paragraph type="secondary">
          同来源记录同一源修订号对应不同内容时登记异常并保留原修订；人工核查确认后关闭，不覆盖既有资料。
        </Typography.Paragraph>
        <Table<AnomalyView>
          rowKey="id"
          size="small"
          loading={anomalyLoading}
          pagination={false}
          dataSource={anomalies}
          locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="无待核查异常" /> }}
          columns={[
            { title: '来源', key: 'src', render: (_, a) => `${a.sourceInstanceId} / ${a.sourceRecordId}` },
            { title: '源修订', dataIndex: 'sourceRevision', width: 120 },
            { title: '详情', dataIndex: 'details' },
            { title: '时间', dataIndex: 'createdAt', width: 170, render: (v: string) => fmtTime(v) },
            {
              title: '操作',
              key: 'op',
              width: 90,
              render: (_, a) => (
                <Button type="link" style={{ padding: 0 }} onClick={() => onResolve(a)}>
                  核查关闭
                </Button>
              ),
            },
          ]}
        />
      </Drawer>
    </div>
  )
}
