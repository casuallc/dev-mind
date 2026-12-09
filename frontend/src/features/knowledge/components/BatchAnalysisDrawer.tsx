// CAP-119 M3 FR-19 批量与多资料任务：批量选择资料发起分析，逐项记录读取/成功/失败/跳过及原因；
// 部分失败以 PARTIAL 呈现，绝不包装成全量成功；失败/跳过条目可单独或整体重试。
import { PlusOutlined, ReloadOutlined } from '@ant-design/icons'
import {
  Alert,
  Button,
  Descriptions,
  Drawer,
  Empty,
  Form,
  Input,
  InputNumber,
  message,
  Modal,
  Progress,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from 'antd'
import type { TableColumnsType } from 'antd'
import { useCallback, useEffect, useMemo, useState } from 'react'
import { fmtTime } from '../../../shared/utils/format'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'
import {
  createAnalysisBatch,
  getAnalysisBatch,
  getAnalysisTemplate,
  listAnalysisBatches,
  listAnalysisTemplates,
  listMaterials,
  retryAnalysisBatch,
} from '../api'
import type {
  AnalysisBatchDetailView,
  AnalysisBatchItemView,
  AnalysisBatchSummaryView,
  MaterialView,
} from '../types'
import {
  ANALYSIS_BATCH_STATUS_COLOR,
  ANALYSIS_BATCH_STATUS_LABEL,
  ANALYSIS_RUN_STATUS_COLOR,
  ANALYSIS_RUN_STATUS_LABEL,
  ANALYSIS_STEP_STATUS_COLOR,
  ANALYSIS_STEP_STATUS_LABEL,
} from '../types'

interface VersionOption {
  value: string
  label: string
}

interface BatchFormValues {
  templateVersionId?: string
  materialIds?: string[]
  name?: string
  concurrency?: number
}

/** 批次还在排队/执行时轮询列表与明细，结束后停止。 */
const ACTIVE_STATUSES = new Set(['QUEUED', 'RUNNING'])
const POLL_MS = 4000

export default function BatchAnalysisDrawer({
  open,
  onClose,
}: {
  open: boolean
  onClose: () => void
}) {
  const [batches, setBatches] = useState<AnalysisBatchSummaryView[]>([])
  const [loading, setLoading] = useState(false)
  const [createOpen, setCreateOpen] = useState(false)
  const [creating, setCreating] = useState(false)
  const [form] = Form.useForm<BatchFormValues>()
  const [versionOptions, setVersionOptions] = useState<VersionOption[]>([])
  const [materials, setMaterials] = useState<MaterialView[]>([])
  const [catalogLoading, setCatalogLoading] = useState(false)
  const [detailId, setDetailId] = useState<string | null>(null)
  const [detail, setDetail] = useState<AnalysisBatchDetailView | null>(null)
  const [detailLoading, setDetailLoading] = useState(false)
  const [retrying, setRetrying] = useState<string | null>(null)

  const load = useCallback(async () => {
    setLoading(true)
    try {
      setBatches(await listAnalysisBatches())
    } catch (e) {
      message.error(`加载批量分析任务失败：${(e as Error).message}`)
    } finally {
      setLoading(false)
    }
  }, [])

  const loadDetail = useCallback(async (batchId: string) => {
    setDetailLoading(true)
    try {
      setDetail(await getAnalysisBatch(batchId))
    } catch (e) {
      message.error(`加载批次明细失败：${(e as Error).message}`)
    } finally {
      setDetailLoading(false)
    }
  }, [])

  useEffect(() => {
    if (open) void load()
  }, [open, load])

  const active = batches.some((b) => ACTIVE_STATUSES.has(b.status))
  useEffect(() => {
    if (!open || !active) return
    const timer = window.setTimeout(() => {
      void load()
      if (detailId) void loadDetail(detailId)
    }, POLL_MS)
    return () => window.clearTimeout(timer)
  }, [open, active, batches, detailId, load, loadDetail])

  const openDetail = (batchId: string) => {
    setDetailId(batchId)
    setDetail(null)
    void loadDetail(batchId)
  }

  const closeDetail = () => {
    setDetailId(null)
    setDetail(null)
  }

  const openCreate = () => {
    form.resetFields()
    setCreateOpen(true)
    if (versionOptions.length > 0) return
    setCatalogLoading(true)
    Promise.all([listAnalysisTemplates(), listMaterials('ACTIVE')])
      .then(async ([templates, materialRows]) => {
        const details = await Promise.all(templates.map((t) => getAnalysisTemplate(t.id)))
        const options: VersionOption[] = []
        for (const d of details) {
          for (const v of d.versions) {
            if (v.status !== 'PUBLISHED') continue
            options.push({
              value: v.id,
              label: `${d.template.name} v${v.version}（${d.template.templateKey}）`,
            })
          }
        }
        setVersionOptions(options)
        setMaterials(materialRows)
      })
      .catch((e) => message.error(`加载批量分析可选范围失败：${(e as Error).message}`))
      .finally(() => setCatalogLoading(false))
  }

  const submitCreate = async () => {
    let values: BatchFormValues
    try {
      await form.validateFields()
      // 不用 validateFields 的返回值：命名列表会静默丢掉未列字段
      values = form.getFieldsValue(true)
    } catch {
      return
    }
    const materialIds = (values.materialIds ?? []).filter(Boolean)
    if (!values.templateVersionId || materialIds.length === 0) {
      message.error('请选择模板版本与至少一份资料')
      return
    }
    setCreating(true)
    try {
      const created = await createAnalysisBatch({
        templateVersionId: values.templateVersionId,
        materialIds,
        name: values.name?.trim() || undefined,
        concurrency: values.concurrency ?? undefined,
      })
      setCreateOpen(false)
      const skipped = created.items.filter((i) => i.status === 'SKIPPED').length
      if (created.batch.status === 'FAILED') {
        message.warning(`批量分析已登记，但全部 ${created.batch.total} 条在发起前被跳过，未执行`)
      } else if (skipped > 0) {
        message.warning(`批量分析已发起，其中 ${skipped} 条在发起前被跳过，详见批次明细`)
      } else {
        message.success('批量分析已发起')
      }
      await load()
      setDetailId(created.batch.id)
      setDetail(created)
    } catch (e) {
      message.error(`发起批量分析失败：${(e as Error).message}`)
    } finally {
      setCreating(false)
    }
  }

  const retry = async (batchId: string, itemIds?: string[]) => {
    setRetrying(itemIds?.[0] ?? 'ALL')
    try {
      const updated = await retryAnalysisBatch(batchId, itemIds)
      setDetail(updated)
      setDetailId(batchId)
      message.success(itemIds?.length ? '条目已重新排队' : '失败/跳过条目已全部重新排队')
      void load()
    } catch (e) {
      message.error(`重试失败：${(e as Error).message}`)
    } finally {
      setRetrying(null)
    }
  }

  const columns = useMemo<TableColumnsType<AnalysisBatchSummaryView>>(
    () => [
      {
        title: '批次',
        dataIndex: 'name',
        render: (_: unknown, b) => (
          <Space direction="vertical" size={0}>
            <Typography.Text strong>{b.name}</Typography.Text>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {b.templateKey} v{b.templateVersion} · 并发 {b.concurrency}
            </Typography.Text>
          </Space>
        ),
      },
      {
        title: '状态',
        dataIndex: 'status',
        width: 100,
        render: (v: string) => (
          <Tag color={ANALYSIS_BATCH_STATUS_COLOR[v] ?? 'default'}>
            {ANALYSIS_BATCH_STATUS_LABEL[v] ?? v}
          </Tag>
        ),
      },
      {
        title: '进度',
        key: 'progress',
        width: 210,
        render: (_: unknown, b) => {
          const done = b.succeeded + b.failed + b.skipped
          const percent = b.total === 0 ? 0 : Math.round((done / b.total) * 100)
          const status =
            b.status === 'FAILED' || b.status === 'PARTIAL'
              ? 'exception'
              : b.status === 'SUCCEEDED'
                ? 'success'
                : 'active'
          return (
            <Space direction="vertical" size={0} style={{ width: '100%' }}>
              <Progress
                percent={percent}
                size="small"
                status={b.status === 'QUEUED' ? 'normal' : status}
                showInfo={false}
              />
              <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                成功 {b.succeeded} · 失败 {b.failed} · 跳过 {b.skipped} · 待 {b.pending + b.running}/{b.total}
              </Typography.Text>
            </Space>
          )
        },
      },
      {
        title: '创建',
        key: 'created',
        width: 170,
        render: (_: unknown, b) => (
          <Typography.Text style={{ fontSize: 12 }}>
            {b.createdBy ?? '-'} · {fmtTime(b.createdAt)}
          </Typography.Text>
        ),
      },
      {
        title: '说明',
        dataIndex: 'error',
        render: (v: string | null) =>
          v ? (
            <Typography.Text type="secondary" style={{ fontSize: 12 }} ellipsis={{ tooltip: v }}>
              {v}
            </Typography.Text>
          ) : (
            '-'
          ),
      },
      {
        title: '操作',
        key: 'ops',
        width: 150,
        render: (_: unknown, b) => (
          <Space size={0}>
            <Button type="link" size="small" onClick={() => openDetail(b.id)}>
              明细
            </Button>
            {b.retryable && (
              <Button
                type="link"
                size="small"
                loading={retrying === 'ALL' && detailId === b.id}
                onClick={() => void retry(b.id)}
              >
                重试
              </Button>
            )}
          </Space>
        ),
      },
    ],
    // retry/openDetail 只依赖稳定 setter 与 api，此处按批次列表重算即可
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [retrying, detailId],
  )

  const itemColumns = useMemo<TableColumnsType<AnalysisBatchItemView>>(
    () => [
      { title: '#', dataIndex: 'position', width: 52, render: (v: number) => v + 1 },
      {
        title: '资料',
        key: 'title',
        render: (_: unknown, it) => (
          <Space direction="vertical" size={0}>
            <Typography.Text>{it.title ?? it.revisionId ?? it.materialId ?? '-'}</Typography.Text>
            {it.revisionId && (
              <Typography.Text type="secondary" style={{ fontSize: 12 }} copyable>
                {it.revisionId}
              </Typography.Text>
            )}
          </Space>
        ),
      },
      {
        title: '状态',
        dataIndex: 'status',
        width: 90,
        render: (v: string) => (
          <Tag color={ANALYSIS_STEP_STATUS_COLOR[v] ?? 'default'}>
            {ANALYSIS_STEP_STATUS_LABEL[v] ?? v}
          </Tag>
        ),
      },
      {
        title: '原因 / 说明',
        dataIndex: 'reason',
        render: (v: string | null) =>
          v ? (
            <Typography.Text type="secondary" style={{ fontSize: 12 }} ellipsis={{ tooltip: v }}>
              {v}
            </Typography.Text>
          ) : (
            '-'
          ),
      },
      {
        title: '分析运行',
        key: 'run',
        width: 190,
        render: (_: unknown, it) =>
          it.runId ? (
            <Space direction="vertical" size={0}>
              <Tag color={it.runStatus ? ANALYSIS_RUN_STATUS_COLOR[it.runStatus] ?? 'default' : 'default'}>
                {it.runStatus ? ANALYSIS_RUN_STATUS_LABEL[it.runStatus] ?? it.runStatus : '未知'}
              </Tag>
              <Typography.Text type="secondary" style={{ fontSize: 12 }} copyable>
                {it.runId}
              </Typography.Text>
            </Space>
          ) : (
            '-'
          ),
      },
      { title: '尝试', dataIndex: 'attempts', width: 60 },
      {
        title: '完成时间',
        dataIndex: 'finishedAt',
        width: 160,
        render: (v: string | null) => (v ? fmtTime(v) : '-'),
      },
      {
        title: '操作',
        key: 'ops',
        width: 80,
        render: (_: unknown, it) => {
          const retryable =
            detail?.batch.retryable && (it.status === 'FAILED' || it.status === 'SKIPPED')
          if (!retryable) return null
          return (
            <Button
              type="link"
              size="small"
              loading={retrying === it.id}
              onClick={() => detailId && void retry(detailId, [it.id])}
            >
              重试
            </Button>
          )
        },
      },
    ],
    [detail, retrying, detailId],
  )

  const detailBatch = detail?.batch
  const detailAlertType =
    detailBatch?.status === 'FAILED' ? 'error' : detailBatch?.status === 'PARTIAL' ? 'warning' : null

  return (
    <>
      <Drawer
        title="批量分析任务"
        width={DRAWER_DEFAULT}
        open={open}
        onClose={onClose}
        extra={
          <Space>
            <Button icon={<ReloadOutlined />} onClick={() => void load()}>
              刷新
            </Button>
            <Button type="primary" icon={<PlusOutlined />} onClick={openCreate}>
              发起批量分析
            </Button>
          </Space>
        }
      >
        <Typography.Paragraph type="secondary">
          批量选择资料（按各自最新修订）发起同一模板版本的分析；发起前不可读、无修订或分类不兼容的条目
          会直接标记为「已跳过」并记录原因，不影响其余条目。部分失败显示为「部分失败」，不会当作全量成功。
        </Typography.Paragraph>
        <Table<AnalysisBatchSummaryView>
          rowKey="id"
          size="small"
          loading={loading}
          columns={columns}
          dataSource={batches}
          pagination={false}
          locale={{
            emptyText: (
              <Empty description="还没有批量分析任务">
                <Button type="primary" onClick={openCreate}>
                  发起批量分析
                </Button>
              </Empty>
            ),
          }}
        />
      </Drawer>

      <Modal
        title="发起批量分析"
        open={createOpen}
        width={720}
        confirmLoading={creating}
        okText="发起"
        onOk={() => void submitCreate()}
        onCancel={() => setCreateOpen(false)}
        destroyOnHidden
      >
        <Form form={form} layout="vertical" preserve={false}>
          <Form.Item
            name="templateVersionId"
            label="分析模板版本（仅已发布）"
            rules={[{ required: true, message: '请选择已发布的分析模板版本' }]}
            extra={
              catalogLoading
                ? '正在加载可选范围…'
                : versionOptions.length === 0
                  ? '暂无已发布的分析模板版本，请先在模板中发布版本'
                  : undefined
            }
          >
            <Select
              showSearch
              loading={catalogLoading}
              disabled={!catalogLoading && versionOptions.length === 0}
              optionFilterProp="label"
              placeholder="选择已发布模板版本"
              options={versionOptions.map((o) => ({ value: o.value, label: o.label }))}
            />
          </Form.Item>
          <Form.Item
            name="materialIds"
            label="资料（按各自最新修订执行）"
            rules={[{ required: true, message: '请至少选择一份资料' }]}
            extra="发起前逐项校验读取权限、可用修订与分类兼容性；不兼容条目记跳过并显示原因"
          >
            <Select
              mode="multiple"
              showSearch
              loading={catalogLoading}
              optionFilterProp="label"
              placeholder="选择资料（可多选）"
              options={materials.map((m) => ({
                value: m.id,
                label: `${m.title}（${m.sourceRecordId} · 第 ${m.latestRevisionNo} 版）`,
              }))}
            />
          </Form.Item>
          <Space style={{ width: '100%' }} align="start">
            <Form.Item name="name" label="批次名称（空=自动生成）" style={{ width: 420 }}>
              <Input maxLength={200} placeholder="如 2026-12 运维资料批量分析" />
            </Form.Item>
            <Form.Item
              name="concurrency"
              label="并发数（空=服务端默认）"
              extra="同时执行的分析条目数上限"
            >
              <InputNumber min={1} max={8} style={{ width: 180 }} placeholder="默认 2" />
            </Form.Item>
          </Space>
        </Form>
      </Modal>

      <Modal
        title={detailBatch ? `批次明细：${detailBatch.name}` : '批次明细'}
        open={detailId != null}
        width={1080}
        onCancel={closeDetail}
        footer={
          <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
            <Button icon={<ReloadOutlined />} onClick={() => detailId && void loadDetail(detailId)}>
              刷新
            </Button>
            <Button onClick={closeDetail}>关闭</Button>
            {detailBatch?.retryable && (
              <Button
                type="primary"
                loading={retrying === 'ALL'}
                onClick={() => detailId && void retry(detailId)}
              >
                重试全部失败/跳过
              </Button>
            )}
          </Space>
        }
      >
        {!detailBatch ? (
          <Empty description={detailLoading ? '加载中…' : '暂无数据'} />
        ) : (
          <>
            <Descriptions size="small" column={3} bordered style={{ marginBottom: 12 }}>
              <Descriptions.Item label="状态">
                <Tag color={ANALYSIS_BATCH_STATUS_COLOR[detailBatch.status] ?? 'default'}>
                  {ANALYSIS_BATCH_STATUS_LABEL[detailBatch.status] ?? detailBatch.status}
                </Tag>
              </Descriptions.Item>
              <Descriptions.Item label="模板">
                {detailBatch.templateKey} v{detailBatch.templateVersion}
              </Descriptions.Item>
              <Descriptions.Item label="并发">{detailBatch.concurrency}</Descriptions.Item>
              <Descriptions.Item label="进度">
                成功 {detailBatch.succeeded}/{detailBatch.total} · 失败 {detailBatch.failed} · 跳过{' '}
                {detailBatch.skipped} · 待执行 {detailBatch.pending + detailBatch.running}
              </Descriptions.Item>
              <Descriptions.Item label="创建人">{detailBatch.createdBy ?? '-'}</Descriptions.Item>
              <Descriptions.Item label="创建时间">{fmtTime(detailBatch.createdAt)}</Descriptions.Item>
              <Descriptions.Item label="开始时间">
                {detailBatch.startedAt ? fmtTime(detailBatch.startedAt) : '-'}
              </Descriptions.Item>
              <Descriptions.Item label="结束时间">
                {detailBatch.finishedAt ? fmtTime(detailBatch.finishedAt) : '-'}
              </Descriptions.Item>
            </Descriptions>
            {detailBatch.error && detailAlertType && (
              <Alert
                type={detailAlertType}
                showIcon
                message={detailBatch.error}
                style={{ marginBottom: 12 }}
              />
            )}
            <Table<AnalysisBatchItemView>
              rowKey="id"
              size="small"
              loading={detailLoading}
              columns={itemColumns}
              dataSource={detail?.items ?? []}
              pagination={false}
              scroll={{ x: 'max-content' }}
              locale={{ emptyText: <Empty description="暂无条目" /> }}
            />
          </>
        )}
      </Modal>
    </>
  )
}
