// CAP-119 M1 来源实例管理：插件目录驱动的来源 CRUD、连接测试/预览、同步运行与游标管理。
// CAP-120 FR-05 去掉内层嵌套 Card 与其他页签对齐；新建/刷新收口到页面 extra（ref 触发）。
import { ReloadOutlined, SyncOutlined } from '@ant-design/icons'
import {
  Alert,
  Button,
  Drawer,
  Empty,
  Form,
  Input,
  InputNumber,
  message,
  Popconfirm,
  Radio,
  Select,
  Space,
  Steps,
  Switch,
  Table,
  Tag,
  Typography,
} from 'antd'
import { useCallback, useEffect, useImperativeHandle, useMemo, useRef, useState, type Ref } from 'react'
import FitTable from '../../../shared/components/FitTable'
import { fmtTime } from '../../../shared/utils/format'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'
import { LIST_PAGINATION } from '../../../shared/utils/table'
import {
  createSource,
  deleteSource,
  getClassifications,
  listPlugins,
  listSourceRuns,
  listSources,
  previewSource,
  retrySourceRun,
  testSource,
  triggerSourceRun,
  updateSource,
  updateSourceCursor,
} from '../api'
import type {
  Classifications,
  ConfigFieldView,
  PluginView,
  SourceInstanceView,
  SourcePreviewView,
  SourceRunView,
  SourceUpsertRequest,
} from '../types'
import {
  ACCESS_MODE_OPTIONS,
  RUN_ITEM_STATUS_COLOR,
  RUN_ITEM_STATUS_LABEL,
  RUN_STATUS_COLOR,
  RUN_STATUS_LABEL,
  SENSITIVITY_OPTIONS,
  SOURCE_STATUS_COLOR,
  SOURCE_STATUS_LABEL,
  TRIGGER_MODE_LABEL,
} from '../types'
import { ClipText } from './labels'

const SECRET_MASK = '******'

export interface SourcesViewHandle {
  reload: () => void
  /** 打开新建来源抽屉（页面 extra「新建来源」/ 收集入口「配置自动来源」调用） */
  create: () => void
}

export default function SourcesView({ ref }: { ref?: Ref<SourcesViewHandle> }) {
  const [rows, setRows] = useState<SourceInstanceView[]>([])
  const [plugins, setPlugins] = useState<PluginView[]>([])
  const [classifications, setClassifications] = useState<Classifications | null>(null)
  const [loading, setLoading] = useState(false)
  const [editor, setEditor] = useState<{ open: boolean; record: SourceInstanceView | null }>({
    open: false,
    record: null,
  })
  const [manage, setManage] = useState<SourceInstanceView | null>(null)
  const [runsOf, setRunsOf] = useState<SourceInstanceView | null>(null)

  const load = useCallback(async () => {
    setLoading(true)
    try {
      const [sources, pluginList, cls] = await Promise.all([
        listSources(),
        listPlugins(),
        getClassifications(),
      ])
      setRows(sources)
      setPlugins(pluginList)
      setClassifications(cls)
    } catch (e) {
      message.error(`加载来源实例失败：${(e as Error).message}`)
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    void load()
  }, [load])

  useImperativeHandle(
    ref,
    () => ({
      reload: () => void load(),
      create: () => setEditor({ open: true, record: null }),
    }),
    [load],
  )

  const pluginMap = useMemo(() => {
    const map = new Map<string, PluginView>()
    plugins.forEach((p) => map.set(p.pluginId, p))
    return map
  }, [plugins])

  const onTrigger = async (record: SourceInstanceView) => {
    try {
      await triggerSourceRun(record.id)
      message.success('已发起同步运行，稍候可在「运行」查看结果')
      setRunsOf(record)
    } catch (e) {
      message.error(`发起同步失败：${(e as Error).message}`)
    }
  }

  const columns = [
    {
      title: '名称 / 标识',
      dataIndex: 'name',
      render: (_: unknown, r: SourceInstanceView) => (
        <Space direction="vertical" size={0}>
          <Typography.Text strong>{r.name}</Typography.Text>
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {r.sourceKey}
          </Typography.Text>
        </Space>
      ),
    },
    {
      title: '插件',
      dataIndex: 'pluginId',
      width: 160,
      render: (_: unknown, r: SourceInstanceView) => `${r.pluginId}@${r.pluginVersion}`,
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 90,
      render: (v: string) => (
        <Tag color={SOURCE_STATUS_COLOR[v] ?? 'default'}>{SOURCE_STATUS_LABEL[v] ?? v}</Tag>
      ),
    },
    {
      title: '触发方式',
      dataIndex: 'triggerMode',
      width: 90,
      render: (v: string) => TRIGGER_MODE_LABEL[v] ?? v,
    },
    { title: '维护人', dataIndex: 'maintainer', width: 110, render: (v: string | null) => v ?? '-' },
    {
      title: '同步游标',
      dataIndex: 'syncCursor',
      width: 140,
      render: (v: string | null) => <ClipText text={v} max={18} />,
    },
    {
      title: '更新时间',
      dataIndex: 'updatedAt',
      width: 160,
      render: (v: string) => fmtTime(v),
    },
    {
      title: '操作',
      key: 'ops',
      width: 240,
      render: (_: unknown, r: SourceInstanceView) => {
        const plugin = pluginMap.get(r.pluginId)
        return (
          <Space>
            <Button onClick={() => setEditor({ open: true, record: r })}>编辑</Button>
            <Button
              icon={<SyncOutlined />}
              disabled={r.status !== 'ACTIVE' || plugin?.supportsCollect === false}
              onClick={() => void onTrigger(r)}
            >
              同步
            </Button>
            <Button onClick={() => setRunsOf(r)}>运行</Button>
            <Button onClick={() => setManage(r)}>管理</Button>
          </Space>
        )
      },
    },
  ]

  return (
    <div style={{ display: 'flex', flexDirection: 'column', flex: 1, minHeight: 0 }}>
      <Typography.Paragraph type="secondary" style={{ marginBottom: 12 }}>
        来源是知识进入平台的自动通道（采集插件 + 连接配置 + 来源策略）。配好后点「同步」拉取资料，
        每次运行逐项登记结果，游标只推进到最后一个连续确认条目。
      </Typography.Paragraph>
      <FitTable
        rowKey="id"
        loading={loading}
        columns={columns}
        dataSource={rows}
        pagination={LIST_PAGINATION}
        locale={{
          emptyText: (
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description="尚无自动来源；点右上角「新建来源」接入链接、目录等自动采集通道"
            />
          ),
        }}
      />
      <SourceEditorDrawer
        open={editor.open}
        record={editor.record}
        plugins={plugins}
        classifications={classifications}
        onClose={() => setEditor({ open: false, record: null })}
        onSaved={() => {
          setEditor({ open: false, record: null })
          void load()
        }}
      />
      <SourceManageDrawer
        record={manage}
        onClose={() => setManage(null)}
        onChanged={() => {
          setManage(null)
          void load()
        }}
      />
      <SourceRunsDrawer record={runsOf} onClose={() => setRunsOf(null)} />
    </div>
  )
}

// ---------------- 新建 / 编辑抽屉 ----------------

function SourceEditorDrawer({
  open,
  record,
  plugins,
  classifications,
  onClose,
  onSaved,
}: {
  open: boolean
  record: SourceInstanceView | null
  plugins: PluginView[]
  classifications: Classifications | null
  onClose: () => void
  onSaved: () => void
}) {
  const [form] = Form.useForm()
  const [saving, setSaving] = useState(false)
  const [testResult, setTestResult] = useState<{ ok: boolean; message: string } | null>(null)
  const [preview, setPreview] = useState<SourcePreviewView | null>(null)
  const [testing, setTesting] = useState(false)
  const [previewing, setPreviewing] = useState(false)
  const editing = record != null
  // CAP-120 FR-04 新建态三步向导：选插件 → 连接配置 → 保存后在本页测试与预览；编辑态保持单表单
  const [step, setStep] = useState(0)
  const [created, setCreated] = useState<SourceInstanceView | null>(null)
  const liveRecord = record ?? created

  const pluginId = Form.useWatch('pluginId', form) as string | undefined
  const accessMode = Form.useWatch('defaultAccessMode', form) as string | undefined
  const plugin = plugins.find((p) => p.pluginId === (editing ? record.pluginId : pluginId))

  useEffect(() => {
    if (!open) return
    setTestResult(null)
    setPreview(null)
    setStep(0)
    setCreated(null)
    if (record) {
      const config = parseJsonObject(record.configJson)
      const mapping = parseJsonObject(record.mappingJson)
      form.setFieldsValue({
        pluginId: record.pluginId,
        sourceKey: record.sourceKey,
        name: record.name,
        triggerMode: record.triggerMode ?? 'MANUAL',
        maintainer: record.maintainer ?? undefined,
        defaultAccessMode: record.defaultAccessMode ?? 'PRIVATE',
        defaultSensitivity: record.defaultSensitivity ?? 'NORMAL',
        projectId: record.projectId ?? undefined,
        mappingDomains: (mapping.businessDomains as string[] | undefined) ?? [],
        mappingTypes: (mapping.contentTypes as string[] | undefined) ?? [],
        cursorPolicy: 'KEEP',
        config,
      })
    } else {
      form.resetFields()
      form.setFieldsValue({
        triggerMode: 'MANUAL',
        defaultAccessMode: 'PRIVATE',
        defaultSensitivity: 'NORMAL',
        mappingDomains: [],
        mappingTypes: [],
        config: {},
      })
    }
  }, [open, record, form])

  const onSave = async () => {
    const v = await form.validateFields()
    const config = (v.config ?? {}) as Record<string, unknown>
    // 未填写且非必填的配置键不下发（secret 留空 = 保留已存密文）；NUMBER/BOOLEAN 归一为字符串
    Object.keys(config).forEach((k) => {
      const val = config[k]
      if (val === undefined || val === null || val === '') {
        delete config[k]
      } else if (typeof val !== 'string') {
        config[k] = String(val)
      }
    })
    const body: SourceUpsertRequest = {
      pluginId: editing ? record.pluginId : v.pluginId,
      pluginVersion: editing ? record.pluginVersion : plugin?.version,
      sourceKey: editing ? record.sourceKey : v.sourceKey,
      name: v.name,
      triggerMode: v.triggerMode,
      maintainer: v.maintainer,
      defaultAccessMode: v.defaultAccessMode,
      defaultSensitivity: v.defaultSensitivity,
      projectId: v.defaultAccessMode === 'PROJECT' ? v.projectId : undefined,
      mapping: {
        businessDomains: v.mappingDomains ?? [],
        contentTypes: v.mappingTypes ?? [],
        valueSource: 'SUGGESTED',
      },
      config: config as Record<string, string>,
      cursorPolicy: editing ? v.cursorPolicy : undefined,
    }
    setSaving(true)
    try {
      if (editing) {
        await updateSource(record.id, body)
        message.success('来源已更新')
        onSaved()
      } else {
        const createdRecord = await createSource(body)
        message.success('来源已创建，可在下方连接测试与预览')
        setCreated(createdRecord)
      }
    } catch (e) {
      message.error(`保存失败：${(e as Error).message}`)
    } finally {
      setSaving(false)
    }
  }

  const onTest = async () => {
    if (!liveRecord) return
    setTesting(true)
    try {
      setTestResult(await testSource(liveRecord.id))
    } catch (e) {
      setTestResult({ ok: false, message: (e as Error).message })
    } finally {
      setTesting(false)
    }
  }

  const onPreview = async () => {
    if (!liveRecord) return
    setPreviewing(true)
    try {
      setPreview(await previewSource(liveRecord.id, 20))
    } catch (e) {
      message.error(`预览失败：${(e as Error).message}`)
    } finally {
      setPreviewing(false)
    }
  }

  // 向导已创建来源后关闭 = 完成，需走 onSaved 刷新列表
  const close = () => {
    if (created) onSaved()
    else onClose()
  }

  // 向导「下一步」只校验当前步字段；配置项是嵌套名路径
  const next = async () => {
    if (step === 0) {
      await form.validateFields(['pluginId', 'sourceKey', 'name'])
    } else if (step === 1) {
      const names: (string | string[])[] = (plugin?.configSchema ?? [])
        .filter((f) => f.required)
        .map((f) => ['config', f.key])
      if (accessMode === 'PROJECT') names.push('projectId')
      if (names.length > 0) await form.validateFields(names)
    }
    setStep((s) => s + 1)
  }

  return (
    <Drawer
      title={editing ? `编辑来源：${record.name}` : '新建来源'}
      width={DRAWER_DEFAULT}
      open={open}
      onClose={close}
      destroyOnHidden
      footer={
        editing ? (
          <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
            <Button onClick={close}>取消</Button>
            <Button type="primary" loading={saving} onClick={() => void onSave()}>
              保存
            </Button>
          </Space>
        ) : created ? (
          <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
            <Button type="primary" onClick={close}>
              完成
            </Button>
          </Space>
        ) : (
          <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
            {step === 0 ? (
              <Button onClick={close}>取消</Button>
            ) : (
              <Button onClick={() => setStep(step - 1)}>上一步</Button>
            )}
            {step < 2 ? (
              <Button type="primary" onClick={() => void next().catch(() => undefined)}>
                下一步
              </Button>
            ) : (
              <Button type="primary" loading={saving} onClick={() => void onSave().catch(() => undefined)}>
                创建来源
              </Button>
            )}
          </Space>
        )
      }
    >
      {!editing && (
        <Steps
          size="small"
          current={step}
          items={[{ title: '选插件' }, { title: '连接配置' }, { title: '测试与预览' }]}
          style={{ marginBottom: 16 }}
        />
      )}
      <Form form={form} layout="vertical" preserve={false}>
        {/* 向导按步显隐分组（display:none 保持字段挂载，已填值不丢） */}
        <div style={!editing && step !== 0 ? { display: 'none' } : undefined}>
          <Form.Item
            name="pluginId"
            label="采集插件"
            rules={[{ required: true, message: '请选择采集插件' }]}
          >
            <Select
              disabled={editing}
              options={plugins.map((p) => ({
                value: p.pluginId,
                label: `${p.pluginId}@${p.version}${p.supportsCollect ? '' : '（不支持拉取）'}`,
              }))}
              placeholder="选择采集插件"
            />
          </Form.Item>
          <Form.Item
            name="sourceKey"
            label="来源标识（sourceKey）"
            rules={[{ required: true, message: '请输入来源标识' }]}
            extra="同一插件下唯一，创建后不可改"
          >
            <Input disabled={editing} placeholder="如 GITLAB-WIKI-MAIN" />
          </Form.Item>
          <Form.Item name="name" label="名称" rules={[{ required: true, message: '请输入名称' }]}>
            <Input />
          </Form.Item>
          <Form.Item name="maintainer" label="维护人">
            <Input placeholder="同步运行以维护人身份登记条目" />
          </Form.Item>
        </div>
        <div style={!editing && step !== 1 ? { display: 'none' } : undefined}>
          <Form.Item name="triggerMode" label="触发方式">
          <Radio.Group
            options={[
              { value: 'MANUAL', label: '手动触发' },
              { value: 'SCHEDULED', label: '周期任务（经 devmind-task 调度）' },
            ]}
          />
        </Form.Item>
        <Form.Item name="defaultAccessMode" label="默认访问范围">
          <Select options={ACCESS_MODE_OPTIONS} />
        </Form.Item>
        {accessMode === 'PROJECT' && (
          <Form.Item name="projectId" label="项目 ID" rules={[{ required: true, message: '项目可见需填项目' }]}>
            <Input />
          </Form.Item>
        )}
        <Form.Item name="defaultSensitivity" label="默认敏感级">
          <Select options={SENSITIVITY_OPTIONS} />
        </Form.Item>
        <Form.Item name="mappingDomains" label="来源级业务域映射（条目未带分类时套用）">
          <Select
            mode="multiple"
            options={(classifications?.businessDomains ?? []).map((o) => ({
              value: o.code,
              label: `${o.code} ${o.name}`,
            }))}
          />
        </Form.Item>
        <Form.Item name="mappingTypes" label="来源级内容类型映射">
          <Select
            mode="multiple"
            options={(classifications?.contentTypes ?? []).map((o) => ({
              value: o.code,
              label: `${o.code} ${o.name}`,
            }))}
          />
        </Form.Item>

        {plugin && plugin.configSchema.length > 0 && (
          <Typography.Title level={5}>连接配置（{plugin.pluginId}@{plugin.version}）</Typography.Title>
        )}
        {plugin?.configSchema.map((field) => (
          <ConfigFieldItem key={field.key} field={field} editing={editing} />
        ))}
        {editing && (
          <Form.Item
            name="cursorPolicy"
            label="游标策略（配置或分类映射变化时生效）"
            extra="KEEP 保留游标增量续采；RESET 清空游标全量重采"
          >
            <Radio.Group
              options={[
                { value: 'KEEP', label: 'KEEP 保留' },
                { value: 'RESET', label: 'RESET 清空重采' },
              ]}
            />
          </Form.Item>
        )}
        </div>
      </Form>

      {!editing && step === 2 && !created && (
        <Alert
          style={{ marginBottom: 12 }}
          type="info"
          showIcon
          message="确认后点「创建来源」"
          description="创建成功后可直接在本页做连接测试与预览，确认无误再离开。"
        />
      )}
      {!editing && step === 2 && created && (
        <Alert
          style={{ marginBottom: 12 }}
          type="success"
          showIcon
          message={`来源「${created.name}」已创建`}
          description="可在下方做连接测试与预览；也可稍后在列表点「编辑」调整。"
        />
      )}

      {(editing || created != null) && plugin?.supportsCollect && (
        <>
          <Space style={{ marginBottom: 12 }}>
            <Button loading={testing} onClick={() => void onTest()}>
              连接测试
            </Button>
            <Button loading={previewing} onClick={() => void onPreview()}>
              预览
            </Button>
          </Space>
          {testResult && (
            <Alert
              style={{ marginBottom: 12 }}
              type={testResult.ok ? 'success' : 'error'}
              message={testResult.message}
              showIcon
            />
          )}
          {preview && (
            <Table
              rowKey="sourceRecordId"
              size="small"
              pagination={false}
              dataSource={preview.items}
              columns={[
                { title: '记录 ID', dataIndex: 'sourceRecordId' },
                { title: '标题', dataIndex: 'title' },
                { title: '源修订', dataIndex: 'sourceRevision', render: (v: string | null) => v ?? '-' },
              ]}
            />
          )}
        </>
      )}
    </Drawer>
  )
}

/** 按插件 config-schema 渲染单个配置项；secret 编辑态显示掩码，留空/掩码 = 保留已存密文。 */
function ConfigFieldItem({ field, editing }: { field: ConfigFieldView; editing: boolean }) {
  const common = {
    label: field.label || field.key,
    name: ['config', field.key],
    rules: field.required && !editing ? [{ required: true, message: `请填写${field.label}` }] : [],
    tooltip:
      field.type === 'SECRET' && editing
        ? `已存密文显示为 ${SECRET_MASK}；留空或掩码表示不修改`
        : undefined,
  }
  switch (field.type) {
    case 'SECRET':
      return (
        <Form.Item {...common}>
          <Input.Password placeholder={editing ? SECRET_MASK : field.placeholder ?? undefined} />
        </Form.Item>
      )
    case 'TEXT':
      return (
        <Form.Item {...common}>
          <Input.TextArea rows={4} placeholder={field.placeholder ?? undefined} />
        </Form.Item>
      )
    case 'NUMBER':
      return (
        <Form.Item {...common} getValueProps={(v) => ({ value: v == null ? undefined : Number(v) })}>
          <InputNumber style={{ width: '100%' }} placeholder={field.placeholder ?? undefined} />
        </Form.Item>
      )
    case 'BOOLEAN':
      return (
        <Form.Item {...common} valuePropName="checked" getValueProps={(v) => ({ checked: v === 'true' })}>
          <Switch />
        </Form.Item>
      )
    case 'SELECT':
      return (
        <Form.Item {...common}>
          <Select
            options={(field.options ?? []).map((o) => ({ value: o, label: o }))}
            placeholder={field.placeholder ?? undefined}
          />
        </Form.Item>
      )
    default:
      return (
        <Form.Item {...common}>
          <Input placeholder={field.placeholder ?? field.defaultValue ?? undefined} />
        </Form.Item>
      )
  }
}

// ---------------- 管理抽屉（状态 / 游标 / 删除） ----------------

function SourceManageDrawer({
  record,
  onClose,
  onChanged,
}: {
  record: SourceInstanceView | null
  onClose: () => void
  onChanged: () => void
}) {
  const [cursorForm] = Form.useForm()
  const isManual = record?.pluginId === 'manual'

  const setStatus = async (status: 'ACTIVE' | 'DISABLED') => {
    if (!record) return
    try {
      await updateSource(record.id, {
        pluginId: record.pluginId,
        pluginVersion: record.pluginVersion,
        sourceKey: record.sourceKey,
        name: record.name,
        status,
        cursorPolicy: 'KEEP',
      })
      message.success(status === 'ACTIVE' ? '已启用' : '已停用')
      onChanged()
    } catch (e) {
      message.error(`操作失败：${(e as Error).message}`)
    }
  }

  const onCursorSave = async () => {
    if (!record) return
    const v = await cursorForm.validateFields()
    try {
      await updateSourceCursor(record.id, { cursor: v.cursor ?? '', reason: v.reason })
      message.success('游标已更新')
      onChanged()
    } catch (e) {
      message.error(`游标更新失败：${(e as Error).message}`)
    }
  }

  const onDelete = async () => {
    if (!record) return
    try {
      await deleteSource(record.id)
      message.success('来源已删除')
      onChanged()
    } catch (e) {
      message.error(`删除失败：${(e as Error).message}`)
    }
  }

  return (
    <Drawer
      title={record ? `管理来源：${record.name}` : ''}
      width={DRAWER_DEFAULT}
      open={record != null}
      onClose={onClose}
      destroyOnHidden
    >
      {record && (
        <Space direction="vertical" size={16} style={{ width: '100%' }}>
          <div>
            <Typography.Title level={5}>状态</Typography.Title>
            <Space>
              <Tag color={SOURCE_STATUS_COLOR[record.status] ?? 'default'}>
                {SOURCE_STATUS_LABEL[record.status] ?? record.status}
              </Tag>
              {record.status === 'ACTIVE' ? (
                <Button danger disabled={isManual} onClick={() => void setStatus('DISABLED')}>
                  停用
                </Button>
              ) : (
                <Button type="primary" onClick={() => void setStatus('ACTIVE')}>
                  启用
                </Button>
              )}
              {isManual && (
                <Typography.Text type="secondary">手工来源为内置实例，不可停用/删除</Typography.Text>
              )}
            </Space>
          </div>
          <div>
            <Typography.Title level={5}>同步游标</Typography.Title>
            <Typography.Paragraph type="secondary">
              当前游标：<Typography.Text code>{record.syncCursor ?? '（空，从头采集）'}</Typography.Text>
            </Typography.Paragraph>
            <Form form={cursorForm} layout="vertical" initialValues={{ cursor: record.syncCursor ?? '' }}>
              <Form.Item name="cursor" label="游标值（留空 = 清空重采）">
                <Input />
              </Form.Item>
              <Form.Item
                name="reason"
                label="调整原因（必填，写审计）"
                rules={[{ required: true, message: '请填写调整原因' }]}
              >
                <Input />
              </Form.Item>
              <Button type="primary" onClick={() => void onCursorSave()}>
                保存游标
              </Button>
            </Form>
          </div>
          <div>
            <Typography.Title level={5}>危险操作</Typography.Title>
            <Popconfirm
              title="删除来源实例？"
              description="已有资料的来源无法删除（建议停用）；删除不影响已登记资料。"
              onConfirm={() => void onDelete()}
            >
              <Button danger disabled={isManual}>
                删除来源
              </Button>
            </Popconfirm>
          </div>
        </Space>
      )}
    </Drawer>
  )
}

// ---------------- 运行记录抽屉 ----------------

function SourceRunsDrawer({
  record,
  onClose,
}: {
  record: SourceInstanceView | null
  onClose: () => void
}) {
  const [runs, setRuns] = useState<SourceRunView[]>([])
  const [loading, setLoading] = useState(false)
  const timer = useRef<ReturnType<typeof setInterval> | null>(null)

  const load = useCallback(async () => {
    if (!record) return
    setLoading(true)
    try {
      setRuns(await listSourceRuns(record.id))
    } catch (e) {
      message.error(`加载运行记录失败：${(e as Error).message}`)
    } finally {
      setLoading(false)
    }
  }, [record])

  useEffect(() => {
    setRuns([])
    void load()
  }, [load])

  // 有进行中的运行时 3s 轮询
  useEffect(() => {
    const hasRunning = runs.some((r) => r.status === 'RUNNING')
    if (record && hasRunning && !timer.current) {
      timer.current = setInterval(() => void load(), 3000)
    }
    if ((!hasRunning || !record) && timer.current) {
      clearInterval(timer.current)
      timer.current = null
    }
    return () => {
      if (timer.current) {
        clearInterval(timer.current)
        timer.current = null
      }
    }
  }, [runs, record, load])

  const onRetry = async (runId: string) => {
    if (!record) return
    try {
      await retrySourceRun(record.id, runId)
      message.success('已发起重试')
      await load()
    } catch (e) {
      message.error(`重试失败：${(e as Error).message}`)
    }
  }

  return (
    <Drawer
      title={record ? `同步运行：${record.name}` : ''}
      width={DRAWER_DEFAULT}
      open={record != null}
      onClose={onClose}
      destroyOnHidden
      extra={
        <Button icon={<ReloadOutlined />} onClick={() => void load()}>
          刷新
        </Button>
      }
    >
      <FitTable
        rowKey="id"
        loading={loading}
        dataSource={runs}
        pagination={LIST_PAGINATION}
        expandable={{
          rowExpandable: (r) => r.items.length > 0,
          expandedRowRender: (r) => (
            <Table
              rowKey="sourceRecordId"
              size="small"
              pagination={false}
              dataSource={r.items}
              columns={[
                { title: '记录 ID', dataIndex: 'sourceRecordId', width: 160 },
                { title: '标题', dataIndex: 'title', render: (v: string | null) => v ?? '-' },
                {
                  title: '结果',
                  dataIndex: 'status',
                  width: 90,
                  render: (v: string) => (
                    <Tag color={RUN_ITEM_STATUS_COLOR[v] ?? 'default'}>
                      {RUN_ITEM_STATUS_LABEL[v] ?? v}
                    </Tag>
                  ),
                },
                {
                  title: '错误',
                  dataIndex: 'error',
                  render: (v: string | null) => <ClipText text={v} max={60} />,
                },
              ]}
            />
          ),
        }}
        columns={[
          {
            title: '状态',
            dataIndex: 'status',
            width: 100,
            render: (v: string) => (
              <Tag color={RUN_STATUS_COLOR[v] ?? 'default'}>{RUN_STATUS_LABEL[v] ?? v}</Tag>
            ),
          },
          {
            title: '触发',
            dataIndex: 'triggerMode',
            width: 80,
            render: (v: string) => TRIGGER_MODE_LABEL[v] ?? v,
          },
          {
            title: '条目（收/放/败）',
            key: 'counts',
            width: 120,
            render: (_: unknown, r: SourceRunView) =>
              `${r.totalCount}（${r.receivedCount}/${r.replayCount}/${r.failedCount}）`,
          },
          {
            title: '游标',
            key: 'cursor',
            width: 140,
            render: (_: unknown, r: SourceRunView) => (
              <ClipText text={`${r.cursorBefore ?? '∅'} → ${r.cursorAfter ?? '∅'}`} max={20} />
            ),
          },
          {
            title: '开始时间',
            dataIndex: 'startedAt',
            width: 160,
            render: (v: string | null) => fmtTime(v),
          },
          {
            title: '错误',
            dataIndex: 'error',
            render: (v: string | null) => <ClipText text={v} max={40} />,
          },
          {
            title: '操作',
            key: 'ops',
            width: 80,
            render: (_: unknown, r: SourceRunView) =>
              r.status === 'PARTIAL' || r.status === 'FAILED' ? (
                <Button onClick={() => void onRetry(r.id)}>重试</Button>
              ) : null,
          },
        ]}
      />
    </Drawer>
  )
}

function parseJsonObject(json: string | null): Record<string, unknown> {
  if (!json) return {}
  try {
    const v = JSON.parse(json) as unknown
    return v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : {}
  } catch {
    return {}
  }
}
