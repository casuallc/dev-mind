// 设置页「数据备份」视图（/settings/db-backup，CAP-125）：PostgreSQL 定时备份策略 + 执行记录。
// 服务端每小时 tick，命中「启用 + 当前小时 == 执行时间 + 今日未成功」才执行一轮；
// 产物 = pg_dump 自定义格式（.dump），落本地暂存目录，按保留天数收敛，月度首份转归档豁免；
// 非 PostgreSQL 数据源能力不可用（整页置灰，调度跳过，手动触发 400）。
// 操作按钮在页面 Card extra，故以 ref 暴露 reload/save/runNow（同 WorkspaceCleanupPanel 模式）。
import {
  Alert,
  Button,
  Form,
  Input,
  InputNumber,
  Select,
  Spin,
  Switch,
  Table,
  Tag,
  Tooltip,
  Typography,
  message,
} from 'antd'
import { useCallback, useEffect, useImperativeHandle, useRef, useState, type Ref } from 'react'
import type { ColumnsType } from 'antd/es/table'
import {
  getBackupConfig,
  getBackupStatus,
  listBackupRecords,
  runBackupNow,
  saveBackupConfig,
  verifyBackupRecord,
} from '../api'
import type { BackupConfig, BackupRecord, BackupStatus } from '../types'
import { fmtBytes, fmtDuration, fmtTime } from '../../../shared/utils/format'
import { showError } from '../../../shared/utils/showError'
import { usePermissions } from '../../auth/usePermissions'

/** 页面壳（SettingsPage）工具栏在 Card extra，靠该句柄触发刷新 / 保存 / 立即备份 */
export interface BackupPanelHandle {
  reload: () => void
  /** 校验失败直接 resolve（已 toast），保存失败已在内部 toast */
  save: () => Promise<void>
  /** 立即备份一次（无视开关与执行时间）；触发后排程刷新状态与记录 */
  runNow: () => Promise<void>
}

interface FormValues {
  enabled: boolean
  runHour: number
  retentionDays: number
  archiveMonths: number
  pgDumpPath?: string
  verifyRestore: boolean
}

const HOUR_OPTIONS = Array.from({ length: 24 }, (_, h) => ({ value: h, label: `${h}:00` }))

const STATUS_TAG: Record<string, { color: string; label: string }> = {
  SUCCESS: { color: 'success', label: '成功' },
  FAILED: { color: 'error', label: '失败' },
  RUNNING: { color: 'processing', label: '进行中' },
}

const VERIFY_TAG: Record<string, { color: string; label: string }> = {
  OK: { color: 'success', label: '通过' },
  FAILED: { color: 'error', label: '失败' },
}

const TRIGGER_LABEL: Record<string, string> = { MANUAL: '手动', SCHEDULED: '定时' }
const TYPE_LABEL: Record<string, string> = { DAILY: '每日', MONTHLY_ARCHIVE: '月度归档' }

export default function BackupPanel({ ref }: { ref?: Ref<BackupPanelHandle> }) {
  const [form] = Form.useForm<FormValues>()
  const [loading, setLoading] = useState(false)
  const [config, setConfig] = useState<BackupConfig | null>(null)
  const [status, setStatus] = useState<BackupStatus | null>(null)
  const [records, setRecords] = useState<BackupRecord[]>([])
  const [total, setTotal] = useState(0)
  const [page, setPage] = useState(0)
  const [size, setSize] = useState(10)
  const [recordsLoading, setRecordsLoading] = useState(false)
  const [verifyingId, setVerifyingId] = useState<number | null>(null)
  // 「立即备份」后轮询刷新的定时器，卸载时清理
  const pollTimers = useRef<number[]>([])
  const { canAction } = usePermissions()
  const canManage = canAction('top.settings.action.manage-db-backup')

  const loadRecords = useCallback((p: number, s: number) => {
    setRecordsLoading(true)
    listBackupRecords(p, s)
      .then((r) => {
        setRecords(r.items)
        setTotal(r.total)
      })
      .catch((e) => showError(e, '加载备份记录失败'))
      .finally(() => setRecordsLoading(false))
  }, [])

  const reload = useCallback(() => {
    setLoading(true)
    Promise.all([getBackupConfig(), getBackupStatus()])
      .then(([c, st]) => {
        setConfig(c)
        setStatus(st)
        form.setFieldsValue({
          enabled: c.enabled,
          runHour: c.runHour,
          retentionDays: c.retentionDays,
          archiveMonths: c.archiveMonths,
          pgDumpPath: c.pgDumpPath ?? undefined,
          verifyRestore: c.verifyRestore,
        })
      })
      .catch((e) => showError(e, '加载备份配置失败'))
      .finally(() => setLoading(false))
  }, [form])

  useEffect(reload, [reload])
  useEffect(() => loadRecords(page, size), [loadRecords, page, size])
  useEffect(() => () => pollTimers.current.forEach((t) => window.clearTimeout(t)), [])

  const save = async () => {
    const v = form.getFieldsValue()
    try {
      // 传输目标字段（M2）不在本表单编辑，保存时按已加载配置原样带回，避免被重置
      const saved = await saveBackupConfig({
        enabled: v.enabled,
        runHour: v.runHour,
        retentionDays: v.retentionDays,
        archiveMonths: v.archiveMonths,
        pgDumpPath: v.pgDumpPath?.trim() || null,
        verifyRestore: v.verifyRestore,
        targetType: config?.targetType ?? 'NONE',
        targetDir: config?.targetDir ?? null,
        sshHost: config?.sshHost ?? null,
        sshPort: config?.sshPort ?? null,
        sshUser: config?.sshUser ?? null,
      })
      setConfig(saved)
      message.success('备份策略已保存')
      reload()
    } catch (e) {
      showError(e, '保存失败')
    }
  }

  const refreshSoon = () => {
    pollTimers.current.forEach((t) => window.clearTimeout(t))
    pollTimers.current = [2000, 5000, 10000, 20000].map((ms) =>
      window.setTimeout(() => {
        reload()
        loadRecords(page, size)
      }, ms),
    )
  }

  const runNow = async () => {
    try {
      await runBackupNow()
      message.success('已触发一次备份，完成后自动刷新状态与记录')
      refreshSoon()
    } catch (e) {
      showError(e, '触发备份失败')
    }
  }

  const onVerify = async (r: BackupRecord) => {
    setVerifyingId(r.id)
    try {
      const saved = await verifyBackupRecord(r.id)
      if (saved.verifyStatus === 'OK') {
        message.success(`记录 #${r.id} 校验通过`)
      } else {
        message.warning(`记录 #${r.id} 校验失败：${saved.errorMessage ?? '未知原因'}`)
      }
      loadRecords(page, size)
    } catch (e) {
      showError(e, '校验失败')
    } finally {
      setVerifyingId(null)
    }
  }

  useImperativeHandle(ref, () => ({
    reload: () => {
      reload()
      loadRecords(page, size)
    },
    save,
    runNow,
  }))

  const columns: ColumnsType<BackupRecord> = [
    {
      title: '备份文件',
      dataIndex: 'fileName',
      render: (v: string | null, r) =>
        v ? (
          <Tooltip title={r.sha256 ? `SHA-256：${r.sha256}` : undefined}>
            <span>{v}</span>
          </Tooltip>
        ) : (
          '—'
        ),
    },
    {
      title: '触发',
      dataIndex: 'triggerType',
      width: 70,
      render: (v: string) => TRIGGER_LABEL[v] ?? v,
    },
    {
      title: '类型',
      dataIndex: 'backupType',
      width: 90,
      render: (v: string) => TYPE_LABEL[v] ?? v,
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 90,
      render: (v: string) => {
        const t = STATUS_TAG[v]
        return t ? <Tag color={t.color}>{t.label}</Tag> : v
      },
    },
    {
      title: '校验',
      dataIndex: 'verifyStatus',
      width: 80,
      render: (v: string | null) => {
        if (!v) return '—'
        const t = VERIFY_TAG[v]
        return t ? <Tag color={t.color}>{t.label}</Tag> : v
      },
    },
    {
      title: '大小',
      dataIndex: 'sizeBytes',
      width: 90,
      render: (v: number | null) => (v != null ? fmtBytes(v) : '—'),
    },
    {
      title: '耗时',
      dataIndex: 'durationMs',
      width: 90,
      render: (v: number | null) => (v != null ? fmtDuration(Math.round(v / 1000)) : '—'),
    },
    {
      title: '完成时间',
      dataIndex: 'finishedAt',
      width: 160,
      render: (v: string | null) => (v ? fmtTime(v) : '—'),
    },
    ...(canManage
      ? [
          {
            title: '操作',
            key: 'actions',
            width: 90,
            render: (_: unknown, r: BackupRecord) =>
              r.status === 'SUCCESS' ? (
                <Button
                  type="link"
                  size="small"
                  loading={verifyingId === r.id}
                  onClick={() => onVerify(r)}
                >
                  重跑校验
                </Button>
              ) : null,
          },
        ]
      : []),
  ]

  const unavailable = status != null && !status.postgresql

  return (
    <div>
      <Typography.Paragraph type="secondary" style={{ maxWidth: 720 }}>
        每天定时对平台 PostgreSQL 数据库执行 pg_dump 全量备份（自定义格式），产物落本地暂存目录，
        逐份校验（文件大小 + SHA-256 + pg_restore --list）；超过保留天数的每日备份自动清理，
        每月首份转月度归档长期保留。备份失败或超过 36 小时无成功备份时发送站内通知。
        恢复操作见《备份恢复演练手册》（docs/guides/backup-restore-runbook.md）。
      </Typography.Paragraph>
      {unavailable && (
        <Alert
          type="warning"
          showIcon
          style={{ maxWidth: 720, marginBottom: 16 }}
          message="当前数据源非 PostgreSQL"
          description="数据备份能力仅支持 PostgreSQL 数据源；当前平台使用内嵌 H2，定时调度已跳过，配置保留但不生效。"
        />
      )}
      {status?.postgresql && status.overdue && (
        <Alert
          type="error"
          showIcon
          style={{ maxWidth: 720, marginBottom: 16 }}
          message="备份已超期"
          description="超过 36 小时没有成功备份，请检查 pg_dump 配置与磁盘空间后立即手动备份一次。"
        />
      )}
      {status?.runningRecordId != null && (
        <Alert
          type="info"
          showIcon
          style={{ maxWidth: 720, marginBottom: 16 }}
          message={`备份进行中（记录 #${status.runningRecordId}），完成后自动刷新`}
        />
      )}
      <Spin spinning={loading}>
        <div style={{ maxWidth: 640, opacity: unavailable ? 0.5 : 1 }}>
          <Typography.Title level={5}>备份策略</Typography.Title>
          <Typography.Paragraph type="secondary">
            {status?.postgresql
              ? `上次成功：${
                  status.lastSuccessAt
                    ? `${fmtTime(status.lastSuccessAt)}（${fmtBytes(status.lastSuccessSizeBytes ?? null)}）`
                    : '从未成功'
                }　下次执行：${status.nextRunAt ? fmtTime(status.nextRunAt) : '—'}`
              : '能力不可用（非 PostgreSQL 数据源）'}
          </Typography.Paragraph>
          <Form form={form} layout="vertical" disabled={unavailable}>
            <Form.Item
              name="enabled"
              valuePropName="checked"
              label="启用定时备份"
              extra="关闭后已配置的策略保留，仅不再自动执行；「立即备份」不受影响"
            >
              <Switch />
            </Form.Item>
            <Form.Item
              name="runHour"
              label="每天执行时间"
              extra="按服务器本地时区，每小时整点判定一次，当天只执行一轮"
              rules={[{ required: true, message: '请选择执行时间' }]}
            >
              <Select options={HOUR_OPTIONS} style={{ width: '100%' }} />
            </Form.Item>
            <Form.Item
              name="retentionDays"
              label="每日备份保留天数"
              extra="超过该天数的每日备份自动删除，1~365 天"
              rules={[{ required: true, message: '请填写保留天数' }]}
            >
              <InputNumber min={1} max={365} style={{ width: '100%' }} placeholder="如 14" />
            </Form.Item>
            <Form.Item
              name="archiveMonths"
              label="月度归档保留月数"
              extra="每月首份成功备份转归档，保留该月数后删除；0 = 不做月度归档（0~60）"
              rules={[{ required: true, message: '请填写归档保留月数' }]}
            >
              <InputNumber min={0} max={60} style={{ width: '100%' }} placeholder="如 6" />
            </Form.Item>
            <Form.Item
              name="pgDumpPath"
              label="pg_dump 路径（可选）"
              extra="留空按 PATH 探测；可填目录或完整可执行文件路径。客户端版本须 ≥ 服务端版本"
            >
              <Input placeholder="如 /usr/pgsql-16/bin 或留空" allowClear />
            </Form.Item>
            <Form.Item
              name="verifyRestore"
              valuePropName="checked"
              label="深度恢复校验"
              extra="开启后每份备份额外做一次临时库试恢复（耗时较长）；关闭则只做 pg_restore --list 结构校验"
            >
              <Switch />
            </Form.Item>
          </Form>
        </div>
        <Typography.Title level={5}>备份记录</Typography.Title>
        <Table<BackupRecord>
          rowKey="id"
          size="small"
          columns={columns}
          dataSource={records}
          loading={recordsLoading}
          expandable={{
            rowExpandable: (r) => !!r.errorMessage,
            expandedRowRender: (r) => (
              <pre style={{ margin: 0, fontSize: 12, whiteSpace: 'pre-wrap' }}>{r.errorMessage}</pre>
            ),
          }}
          pagination={{
            current: page + 1,
            pageSize: size,
            total,
            showSizeChanger: true,
            pageSizeOptions: [10, 20, 50],
            showTotal: (t) => `共 ${t} 条`,
            onChange: (p, s) => {
              setPage(p - 1)
              setSize(s)
            },
          }}
        />
      </Spin>
    </div>
  )
}
