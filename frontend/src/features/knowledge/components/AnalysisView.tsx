// CAP-119 M2 FR-10 分析链管理：已注册分析插件目录 + 线性模板的创建、版本化与发布。
// M3 FR-16 版本治理：试跑（任意状态）、停用、回退生成新发布版本、删除草稿/停用版本。
// M5 FR-24 模板级删除：级联全部版本，仍有已发布版本或被运行中任务引用时后端 409。
// 版本草稿创建时校验插件注册/依赖/输入类型；发布时额外校验 AI 步骤可解析到对话模型端点。
import { PlusOutlined } from '@ant-design/icons'
import {
  Alert,
  Button,
  Card,
  Col,
  Descriptions,
  Drawer,
  Empty,
  Form,
  Input,
  InputNumber,
  List,
  message,
  Modal,
  Row,
  Select,
  Space,
  Switch,
  Table,
  Tag,
  Typography,
} from 'antd'
import type { TableColumnsType } from 'antd'
import { forwardRef, useCallback, useEffect, useImperativeHandle, useMemo, useState } from 'react'
import FitTable from '../../../shared/components/FitTable'
import { fmtTime } from '../../../shared/utils/format'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'
import { LIST_PAGINATION } from '../../../shared/utils/table'
import {
  createAnalysisTemplate,
  createAnalysisTemplateVersion,
  deleteAnalysisTemplate,
  deleteAnalysisTemplateVersion,
  disableAnalysisTemplateVersion,
  getAnalysisTemplate,
  getClassifications,
  getMaterial,
  listAnalysisPlugins,
  listAnalysisTemplates,
  listMaterials,
  publishAnalysisTemplateVersion,
  rollbackAnalysisTemplateVersion,
  trialAnalysisTemplateVersion,
} from '../api'
import BatchAnalysisDrawer from './BatchAnalysisDrawer'
import { usePermissions } from '../../auth/usePermissions'
import type {
  AnalysisPluginView,
  AnalysisStepRequest,
  AnalysisStepView,
  AnalysisTemplateDetail,
  AnalysisTemplateVersionView,
  AnalysisTemplateView,
  AnalysisTrialStepDiffView,
  AnalysisTrialView,
  Classifications,
  ConfigFieldView,
  MaterialView,
} from '../types'
import {
  ANALYSIS_PLUGIN_TYPE_COLOR,
  ANALYSIS_PLUGIN_TYPE_LABEL,
  ANALYSIS_RUN_STATUS_COLOR,
  ANALYSIS_RUN_STATUS_LABEL,
  ANALYSIS_STEP_FIELD_LABEL,
  ANALYSIS_STEP_STATUS_COLOR,
  ANALYSIS_STEP_STATUS_LABEL,
  ANALYSIS_TRIAL_DIFF_COLOR,
  ANALYSIS_TRIAL_DIFF_LABEL,
  ANALYSIS_VERSION_STATUS_COLOR,
  ANALYSIS_VERSION_STATUS_LABEL,
} from '../types'

export interface AnalysisViewHandle {
  reload: () => void
  create: () => void
  batch: () => void
}

interface EditorState {
  open: boolean
  template: AnalysisTemplateView | null
  base: AnalysisTemplateVersionView | null
}

interface EditorStep {
  stepKey?: string
  name?: string
  pluginRef?: string
  configJson?: string
  required?: boolean
  timeoutSeconds?: number
  maxAttempts?: number
  aiRoute?: string | null
  modelEndpointId?: number | null
}

interface PluginOption {
  value: string
  label: string
  plugin: AnalysisPluginView
}

const pluginRef = (p: Pick<AnalysisPluginView, 'pluginId' | 'version'>) => `${p.pluginId}@${p.version}`

const AnalysisView = forwardRef<AnalysisViewHandle>(function AnalysisView(_props, ref) {
  const [rows, setRows] = useState<AnalysisTemplateView[]>([])
  const [plugins, setPlugins] = useState<AnalysisPluginView[]>([])
  const [classifications, setClassifications] = useState<Classifications | null>(null)
  const [loading, setLoading] = useState(false)
  const [editor, setEditor] = useState<EditorState>({ open: false, template: null, base: null })
  const [detailId, setDetailId] = useState<string | null>(null)
  const [pluginCatalogOpen, setPluginCatalogOpen] = useState(false)
  const [batchOpen, setBatchOpen] = useState(false)
  // FR-24 模板级删除（manage-analysis 授权，最终边界在后端）
  const { canAction } = usePermissions()
  const canManageAnalysis = canAction('admin.knowledge.action.manage-analysis')
  const [deletingId, setDeletingId] = useState<string | null>(null)

  const load = useCallback(async () => {
    setLoading(true)
    try {
      const [templates, pluginList, cls] = await Promise.all([
        listAnalysisTemplates(),
        listAnalysisPlugins(),
        getClassifications(),
      ])
      setRows(templates)
      setPlugins(pluginList)
      setClassifications(cls)
    } catch (e) {
      message.error(`加载分析模板失败：${(e as Error).message}`)
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    void load()
  }, [load])

  const openCreate = useCallback(() => {
    setEditor({ open: true, template: null, base: null })
  }, [])

  useImperativeHandle(
    ref,
    () => ({ reload: () => void load(), create: openCreate, batch: () => setBatchOpen(true) }),
    [load, openCreate],
  )

  const openNewVersion = async (template: AnalysisTemplateView) => {
    try {
      const detail = await getAnalysisTemplate(template.id)
      setDetailId(null)
      setEditor({ open: true, template, base: detail.versions[0] ?? null })
    } catch (e) {
      message.error(`读取模板版本失败：${(e as Error).message}`)
    }
  }

  /** FR-24 模板删除：仍有已发布版本或被排队/执行中任务引用时后端 409 原样透出。 */
  const confirmDeleteTemplate = (template: AnalysisTemplateView) => {
    Modal.confirm({
      title: `删除分析模板「${template.name}」？`,
      content:
        '将级联删除该模板的全部版本，不可恢复；仍有已发布版本或版本被运行中的分析任务引用时会被拒绝。',
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        setDeletingId(template.id)
        try {
          await deleteAnalysisTemplate(template.id)
          message.success('分析模板已删除')
          await load()
        } catch (e) {
          message.error(`删除失败：${(e as Error).message}`)
        } finally {
          setDeletingId(null)
        }
      },
    })
  }

  const columns = useMemo<TableColumnsType<AnalysisTemplateView>>(
    () => [
      {
        title: '名称 / 标识',
        dataIndex: 'name',
        render: (_: unknown, r) => (
          <Space direction="vertical" size={0}>
            <Typography.Text strong>{r.name}</Typography.Text>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {r.templateKey}
            </Typography.Text>
          </Space>
        ),
      },
      {
        title: '版本',
        key: 'versions',
        width: 220,
        render: (_: unknown, r) => (
          <Space size={4} wrap>
            <Tag>最新 v{r.latestVersion}</Tag>
            {r.publishedVersion != null ? (
              <Tag color="green">已发布 v{r.publishedVersion}</Tag>
            ) : (
              <Tag color="default">未发布</Tag>
            )}
          </Space>
        ),
      },
      {
        title: '创建人',
        dataIndex: 'createdBy',
        width: 110,
        render: (v: string | null) => v ?? '-',
      },
      { title: '更新时间', dataIndex: 'updatedAt', width: 160, render: (v: string) => fmtTime(v) },
      {
        title: '操作',
        key: 'ops',
        width: 230,
        render: (_: unknown, r) => (
          <Space>
            <Button onClick={() => setDetailId(r.id)}>管理</Button>
            <Button onClick={() => void openNewVersion(r)}>新建版本</Button>
            {canManageAnalysis && (
              <Button danger loading={deletingId === r.id} onClick={() => confirmDeleteTemplate(r)}>
                删除
              </Button>
            )}
          </Space>
        ),
      },
    ],
    [canManageAnalysis, deletingId],
  )

  const pluginColumns = useMemo<TableColumnsType<AnalysisPluginView>>(
    () => [
      {
        title: '插件',
        dataIndex: 'pluginId',
        render: (_: unknown, p) => (
          <Space direction="vertical" size={0}>
            <Space size={4}>
              <Typography.Text strong>{p.pluginId}</Typography.Text>
              <Tag>@{p.version}</Tag>
              {p.latest && <Tag color="blue">最新</Tag>}
            </Space>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {p.description || '-'}
            </Typography.Text>
          </Space>
        ),
      },
      {
        title: '类型',
        dataIndex: 'type',
        width: 90,
        render: (v: string) => (
          <Tag color={ANALYSIS_PLUGIN_TYPE_COLOR[v] ?? 'default'}>
            {ANALYSIS_PLUGIN_TYPE_LABEL[v] ?? v}
          </Tag>
        ),
      },
      {
        title: '输入 → 产出',
        key: 'io',
        render: (_: unknown, p) => (
          <Typography.Text style={{ fontSize: 12 }}>
            {p.requiredInputs.join('/') || '-'} → {p.producedOutputs.join('/') || '-'}
          </Typography.Text>
        ),
      },
      {
        title: '依赖插件',
        dataIndex: 'requiredPlugins',
        width: 160,
        render: (v: string[]) => (v.length ? v.join('、') : '-'),
      },
      {
        title: '配置项',
        key: 'config',
        render: (_: unknown, p) => (p.configSchema.length ? p.configSchema.map((f) => f.key).join('、') : '-'),
      },
    ],
    [],
  )

  return (
    <div style={{ flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column' }}>
      <Space style={{ marginBottom: 12, justifyContent: 'space-between', display: 'flex' }}>
        <Typography.Text type="secondary">
          分析链 = 已注册插件组成的有序步骤；M2 只支持线性模板的创建、版本化与发布，
          发布时校验插件注册、步骤依赖、输入类型和 AI 模型端点。
        </Typography.Text>
        <Button size="small" onClick={() => setPluginCatalogOpen(true)}>
          插件目录（{plugins.length}）
        </Button>
      </Space>
      <FitTable<AnalysisTemplateView>
        rowKey="id"
        loading={loading}
        columns={columns}
        dataSource={rows}
        pagination={LIST_PAGINATION}
        locale={{
          emptyText: (
            <Empty description="还没有分析模板">
              <Button type="primary" onClick={openCreate}>
                新建模板
              </Button>
            </Empty>
          ),
        }}
      />

      <TemplateEditorDrawer
        open={editor.open}
        template={editor.template}
        base={editor.base}
        plugins={plugins}
        classifications={classifications}
        onClose={() => setEditor({ open: false, template: null, base: null })}
        onSaved={() => {
          setEditor({ open: false, template: null, base: null })
          void load()
        }}
      />

      <TemplateDetailDrawer
        templateId={detailId}
        onClose={() => setDetailId(null)}
        onChanged={() => void load()}
        onNewVersion={(template, base) => {
          setDetailId(null)
          setEditor({ open: true, template, base })
        }}
      />

      <BatchAnalysisDrawer open={batchOpen} onClose={() => setBatchOpen(false)} />

      <Drawer
        title="分析插件目录"
        width={DRAWER_DEFAULT}
        open={pluginCatalogOpen}
        onClose={() => setPluginCatalogOpen(false)}
      >
        <Typography.Paragraph type="secondary">
          插件随服务部署，不做热加载。模板步骤钉住具体版本；已发布模板引用的版本在服务启动时校验，
          缺失则禁止启动。
        </Typography.Paragraph>
        <Table<AnalysisPluginView>
          rowKey={(p) => pluginRef(p)}
          size="small"
          columns={pluginColumns}
          dataSource={plugins}
          pagination={false}
        />
      </Drawer>
    </div>
  )
})

export default AnalysisView

// ---------------- 模板编辑（创建 / 新版本） ----------------

function TemplateEditorDrawer({
  open,
  template,
  base,
  plugins,
  classifications,
  onClose,
  onSaved,
}: {
  open: boolean
  template: AnalysisTemplateView | null
  base: AnalysisTemplateVersionView | null
  plugins: AnalysisPluginView[]
  classifications: Classifications | null
  onClose: () => void
  onSaved: () => void
}) {
  const [form] = Form.useForm()
  const [saving, setSaving] = useState(false)
  const editing = template != null

  const pluginOptions = useMemo<PluginOption[]>(
    () =>
      plugins
        .slice()
        .sort((a, b) => a.pluginId.localeCompare(b.pluginId) || a.version.localeCompare(b.version))
        .map((p) => ({
          value: pluginRef(p),
          label: `${p.pluginId}@${p.version}（${ANALYSIS_PLUGIN_TYPE_LABEL[p.type] ?? p.type}${
            p.latest ? '，最新' : ''
          }）`,
          plugin: p,
        })),
    [plugins],
  )

  useEffect(() => {
    if (!open) return
    form.resetFields()
    if (editing) {
      form.setFieldsValue({
        businessDomains: base?.businessDomains ?? [],
        contentTypes: base?.contentTypes ?? [],
        note: undefined,
        steps:
          base?.steps.map((s) => ({
            stepKey: s.stepKey,
            name: s.name,
            pluginRef: `${s.pluginId}@${s.pluginVersion}`,
            configJson: JSON.stringify(s.config ?? {}, null, 2),
            required: s.required,
            timeoutSeconds: s.timeoutSeconds,
            maxAttempts: s.maxAttempts,
            aiRoute: s.aiRoute ?? 'MODEL',
            modelEndpointId: s.modelEndpointId,
          })) ?? [defaultStep(pluginOptions)],
      })
    } else {
      form.setFieldsValue({
        businessDomains: [],
        contentTypes: [],
        steps: [defaultStep(pluginOptions)],
      })
    }
  }, [open, editing, base, form, pluginOptions])

  const onSave = async () => {
    let values
    try {
      values = await form.validateFields()
    } catch {
      return
    }
    try {
      const stepsRaw = (values.steps ?? []) as EditorStep[]
      if (stepsRaw.length === 0) {
        message.error('至少配置一个步骤')
        return
      }
      const steps: AnalysisStepRequest[] = stepsRaw.map((s, i) => {
        const option = pluginOptions.find((o) => o.value === s.pluginRef)
        if (!option) {
          throw new Error(`第 ${i + 1} 个步骤未选择有效插件`)
        }
        const plugin = option.plugin
        const config: Record<string, string> = {}
        const text = (s.configJson ?? '').trim()
        if (text) {
          let parsed: unknown
          try {
            parsed = JSON.parse(text)
          } catch {
            throw new Error(`第 ${i + 1} 个步骤的配置不是合法 JSON`)
          }
          if (parsed == null || typeof parsed !== 'object' || Array.isArray(parsed)) {
            throw new Error(`第 ${i + 1} 个步骤的配置必须是 JSON 对象`)
          }
          Object.entries(parsed as Record<string, unknown>).forEach(([k, v]) => {
            if (v == null) return
            config[k] = typeof v === 'string' ? v : String(v)
          })
        }
        return {
          stepKey: (s.stepKey ?? '').trim(),
          name: (s.name ?? '').trim() || undefined,
          pluginId: plugin.pluginId,
          pluginVersion: plugin.version,
          config,
          required: s.required ?? true,
          timeoutSeconds: s.timeoutSeconds ?? 300,
          maxAttempts: s.maxAttempts ?? 1,
          aiRoute: plugin.type === 'AI' ? s.aiRoute ?? 'MODEL' : null,
          // RUNNER 路由不接受模型端点（后端显式校验），切换后旧值不随请求提交
          modelEndpointId:
            plugin.type === 'AI' && (s.aiRoute ?? 'MODEL') === 'MODEL'
              ? s.modelEndpointId ?? null
              : null,
        }
      })

      setSaving(true)
      if (editing) {
        await createAnalysisTemplateVersion(template.id, {
          businessDomains: values.businessDomains ?? [],
          contentTypes: values.contentTypes ?? [],
          steps,
          note: values.note,
        })
        message.success('新版本草稿已创建')
      } else {
        await createAnalysisTemplate({
          templateKey: (values.templateKey ?? '').trim(),
          name: (values.name ?? '').trim(),
          description: values.description,
          businessDomains: values.businessDomains ?? [],
          contentTypes: values.contentTypes ?? [],
          steps,
        })
        message.success('分析模板已创建，v1 为草稿')
      }
      onSaved()
    } catch (e) {
      message.error(`保存失败：${(e as Error).message}`)
    } finally {
      setSaving(false)
    }
  }

  return (
    <Drawer
      title={editing ? `新建版本：${template.name}` : '新建分析模板'}
      width={DRAWER_DEFAULT}
      open={open}
      onClose={onClose}
      destroyOnHidden
      footer={
        <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
          <Button onClick={onClose}>取消</Button>
          <Button type="primary" loading={saving} onClick={() => void onSave()}>
            保存草稿
          </Button>
        </Space>
      }
    >
      <Form form={form} layout="vertical" preserve={false}>
        {!editing && (
          <Row gutter={12}>
            <Col span={12}>
              <Form.Item
                name="templateKey"
                label="模板标识（templateKey）"
                rules={[
                  { required: true, message: '请输入模板标识' },
                  {
                    pattern: /^[a-z0-9][a-z0-9-]{1,63}$/,
                    message: '小写字母/数字开头，允许连字符，2~64 字符',
                  },
                ]}
                extra="创建后不可修改"
              >
                <Input placeholder="如 kafka-ops-analysis" />
              </Form.Item>
            </Col>
            <Col span={12}>
              <Form.Item name="name" label="名称" rules={[{ required: true, message: '请输入名称' }]}>
                <Input placeholder="如 Kafka 运维知识分析链" maxLength={200} />
              </Form.Item>
            </Col>
          </Row>
        )}
        {!editing && (
          <Form.Item name="description" label="描述">
            <Input.TextArea rows={2} maxLength={1000} placeholder="说明该分析链的适用场景" />
          </Form.Item>
        )}
        <Row gutter={12}>
          <Col span={12}>
            <Form.Item
              name="businessDomains"
              label="支持的业务领域（空=不限）"
              extra="用于录入时按分类推荐模板"
            >
              <Select
                mode="multiple"
                allowClear
                options={(classifications?.businessDomains ?? []).map((c) => ({
                  value: c.code,
                  label: `${c.name}（${c.code}）`,
                }))}
                placeholder="选择业务领域"
              />
            </Form.Item>
          </Col>
          <Col span={12}>
            <Form.Item
              name="contentTypes"
              label="支持的知识内容类型（空=不限）"
              extra="内容类型优先推荐分析链模板"
            >
              <Select
                mode="multiple"
                allowClear
                options={(classifications?.contentTypes ?? []).map((c) => ({
                  value: c.code,
                  label: `${c.name}（${c.code}）`,
                }))}
                placeholder="选择内容类型"
              />
            </Form.Item>
          </Col>
        </Row>
        {editing && (
          <Form.Item name="note" label="版本说明">
            <Input.TextArea rows={2} maxLength={1000} placeholder="本版本相对上一版的调整" />
          </Form.Item>
        )}

        <Typography.Title level={5} style={{ marginTop: 8 }}>
          步骤（按顺序执行）
        </Typography.Title>
        <Form.List name="steps">
          {(fields, { add, remove }) => (
            <>
              {fields.map((field) => (
                <StepEditor
                  key={field.key}
                  index={field.name}
                  options={pluginOptions}
                  onRemove={() => remove(field.name)}
                />
              ))}
              <Button
                block
                type="dashed"
                icon={<PlusOutlined />}
                onClick={() => add(defaultStep(pluginOptions))}
              >
                添加步骤
              </Button>
            </>
          )}
        </Form.List>
      </Form>
    </Drawer>
  )
}

function StepEditor({
  index,
  options,
  onRemove,
}: {
  index: number
  options: PluginOption[]
  onRemove: () => void
}) {
  const form = Form.useFormInstance()
  const step = Form.useWatch(['steps', index], form) as EditorStep | undefined
  const selected = options.find((o) => o.value === step?.pluginRef)?.plugin
  const isAi = selected?.type === 'AI'
  const isRunner = isAi && step?.aiRoute === 'RUNNER'

  return (
    <Card
      size="small"
      style={{ marginBottom: 12 }}
      title={`步骤 ${index + 1}`}
      extra={
        <Button danger type="text" onClick={onRemove}>
          移除
        </Button>
      }
    >
      <Row gutter={12}>
        <Col span={8}>
          <Form.Item
            name={[index, 'stepKey']}
            label="步骤标识"
            rules={[
              { required: true, message: '请输入步骤标识' },
              {
                pattern: /^[a-z0-9][a-z0-9_-]{0,63}$/,
                message: '小写字母/数字开头，允许 -_，≤64 字符',
              },
            ]}
          >
            <Input placeholder="如 structure" />
          </Form.Item>
        </Col>
        <Col span={8}>
          <Form.Item name={[index, 'name']} label="步骤名称">
            <Input placeholder="如 基础结构整理" />
          </Form.Item>
        </Col>
        <Col span={8}>
          <Form.Item
            name={[index, 'pluginRef']}
            label="分析插件"
            rules={[{ required: true, message: '请选择分析插件' }]}
          >
            <Select
              showSearch
              options={options.map((o) => ({ value: o.value, label: o.label }))}
              placeholder="选择已注册插件"
              optionFilterProp="label"
            />
          </Form.Item>
        </Col>
      </Row>
      <Row gutter={12}>
        <Col span={6}>
          <Form.Item name={[index, 'required']} label="必要步骤" valuePropName="checked">
            <Switch />
          </Form.Item>
        </Col>
        <Col span={6}>
          <Form.Item name={[index, 'timeoutSeconds']} label="超时（秒）">
            <InputNumber min={10} max={3600} style={{ width: '100%' }} placeholder="300" />
          </Form.Item>
        </Col>
        <Col span={6}>
          <Form.Item name={[index, 'maxAttempts']} label="最大尝试次数">
            <InputNumber min={1} max={5} style={{ width: '100%' }} placeholder="1" />
          </Form.Item>
        </Col>
        {isAi && !isRunner && (
          <Col span={6}>
            <Form.Item name={[index, 'modelEndpointId']} label="模型端点 ID（空=平台默认）">
              <InputNumber min={1} style={{ width: '100%' }} placeholder="默认对话端点" />
            </Form.Item>
          </Col>
        )}
      </Row>
      {isAi && (
        <Row gutter={12}>
          <Col span={6}>
            <Form.Item name={[index, 'aiRoute']} label="AI 执行路由">
              <Select
                options={[
                  { value: 'MODEL', label: '模型直连' },
                  { value: 'RUNNER', label: 'Agent Runner（只读）' },
                ]}
              />
            </Form.Item>
          </Col>
          <Col span={18}>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {isRunner
                ? '发布时要求 Runner 能力已装配且平台默认 Agent 节点在线；Runner 不可用或超时即步骤失败，不自动切回模型直连。'
                : '发布时要求默认对话端点或指定端点可用；端点缺失/停用即发布失败，不会静默降级。'}
            </Typography.Text>
          </Col>
        </Row>
      )}
      <Form.Item
        name={[index, 'configJson']}
        label="插件配置（JSON 对象）"
        extra={
          selected && selected.configSchema.length > 0
            ? `可用配置键：${selected.configSchema.map(configHint).join('、')}`
            : '该插件无需配置，保留 {} 即可'
        }
      >
        <Input.TextArea rows={2} placeholder="{}" />
      </Form.Item>
    </Card>
  )
}

function configHint(field: ConfigFieldView): string {
  return `${field.key}（${field.type}${field.required ? '，必填' : ''}）`
}

function defaultStep(options: PluginOption[]): EditorStep {
  const fallback = options.find((o) => o.plugin.type === 'STRUCTURED')?.plugin ?? options[0]?.plugin
  return {
    stepKey: 'step1',
    name: '步骤 1',
    pluginRef: fallback ? pluginRef(fallback) : undefined,
    configJson: '{}',
    required: true,
    timeoutSeconds: 300,
    maxAttempts: 1,
    aiRoute: 'MODEL',
  }
}

// ---------------- 模板详情 / 版本发布 ----------------

function TemplateDetailDrawer({
  templateId,
  onClose,
  onChanged,
  onNewVersion,
}: {
  templateId: string | null
  onClose: () => void
  onChanged: () => void
  onNewVersion: (template: AnalysisTemplateView, base: AnalysisTemplateVersionView) => void
}) {
  const [detail, setDetail] = useState<AnalysisTemplateDetail | null>(null)
  const [loading, setLoading] = useState(false)
  const [publishing, setPublishing] = useState<string | null>(null)
  /** FR-16 治理动作中：`disable:<id>` / `rollback:<id>` / `delete:<id>`。 */
  const [acting, setActing] = useState<string | null>(null)
  const [trialVersion, setTrialVersion] = useState<AnalysisTemplateVersionView | null>(null)

  const reload = useCallback(async () => {
    if (!templateId) return
    setLoading(true)
    try {
      setDetail(await getAnalysisTemplate(templateId))
    } catch (e) {
      message.error(`加载模板详情失败：${(e as Error).message}`)
    } finally {
      setLoading(false)
    }
  }, [templateId])

  useEffect(() => {
    if (!templateId) {
      setDetail(null)
      return
    }
    void reload()
  }, [templateId, reload])

  const onPublish = async (version: AnalysisTemplateVersionView) => {
    setPublishing(version.id)
    try {
      await publishAnalysisTemplateVersion(version.id)
      message.success(`v${version.version} 已发布`)
      await reload()
      onChanged()
    } catch (e) {
      message.error(`发布失败：${(e as Error).message}`)
    } finally {
      setPublishing(null)
    }
  }

  const runGovernance = async (
    action: 'disable' | 'rollback' | 'delete',
    version: AnalysisTemplateVersionView,
  ) => {
    setActing(`${action}:${version.id}`)
    try {
      if (action === 'disable') {
        await disableAnalysisTemplateVersion(version.id)
        message.success(`v${version.version} 已停用`)
      } else if (action === 'rollback') {
        const created = await rollbackAnalysisTemplateVersion(version.id)
        message.success(`已生成新的发布版本 v${created.version}`)
      } else {
        await deleteAnalysisTemplateVersion(version.id)
        message.success(`v${version.version} 已删除`)
      }
      await reload()
      onChanged()
    } catch (e) {
      const label = action === 'disable' ? '停用' : action === 'rollback' ? '回退' : '删除'
      message.error(`${label}失败：${(e as Error).message}`)
    } finally {
      setActing(null)
    }
  }

  const confirmDisable = (version: AnalysisTemplateVersionView) => {
    Modal.confirm({
      title: `停用 v${version.version}？`,
      content: '停用后该版本不可重新发布；推荐与选链会自动回落到更低版本的已发布版本。',
      okText: '停用',
      okButtonProps: { danger: true },
      onOk: () => runGovernance('disable', version),
    })
  }

  const confirmRollback = (version: AnalysisTemplateVersionView) => {
    Modal.confirm({
      title: `以 v${version.version} 为基线回退？`,
      content: '将复制该版本内容生成一个新的已发布版本，历史版本不改写。',
      okText: '回退',
      onOk: () => runGovernance('rollback', version),
    })
  }

  const confirmDelete = (version: AnalysisTemplateVersionView) => {
    Modal.confirm({
      title: `删除 v${version.version}？`,
      content: '草稿 / 已停用版本删除后不可恢复；被运行中分析任务引用的版本会被拒绝删除。',
      okText: '删除',
      okButtonProps: { danger: true },
      onOk: () => runGovernance('delete', version),
    })
  }

  const columns: TableColumnsType<AnalysisTemplateVersionView> = [
    {
      title: '版本',
      dataIndex: 'version',
      width: 70,
      render: (v: number) => `v${v}`,
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 90,
      render: (v: string) => (
        <Tag color={ANALYSIS_VERSION_STATUS_COLOR[v] ?? 'default'}>
          {ANALYSIS_VERSION_STATUS_LABEL[v] ?? v}
        </Tag>
      ),
    },
    {
      title: '步骤',
      dataIndex: 'steps',
      width: 70,
      render: (steps: AnalysisStepView[]) => `${steps.length} 步`,
    },
    {
      title: '范围',
      key: 'scope',
      render: (_: unknown, v) => (
        <Space size={4} wrap>
          {v.businessDomains.length ? (
            v.businessDomains.map((c) => <Tag key={`d-${c}`}>{c}</Tag>)
          ) : (
            <Tag color="default">领域不限</Tag>
          )}
          {v.contentTypes.map((c) => (
            <Tag key={`t-${c}`} color="blue">
              {c}
            </Tag>
          ))}
        </Space>
      ),
    },
    { title: '说明', dataIndex: 'note', render: (v: string | null) => v ?? '-' },
    {
      title: '创建',
      key: 'created',
      width: 170,
      render: (_: unknown, v) => (
        <Typography.Text style={{ fontSize: 12 }}>
          {v.createdBy ?? '-'} · {fmtTime(v.createdAt)}
        </Typography.Text>
      ),
    },
    {
      title: '发布 / 停用',
      key: 'published',
      width: 190,
      render: (_: unknown, v) => {
        if (v.publishedAt) {
          return (
            <Typography.Text style={{ fontSize: 12 }}>
              {v.publishedBy ?? '-'} · {fmtTime(v.publishedAt)}
            </Typography.Text>
          )
        }
        if (v.disabledAt) {
          return (
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              停用 {v.disabledBy ?? '-'} · {fmtTime(v.disabledAt)}
            </Typography.Text>
          )
        }
        return '-'
      },
    },
    {
      title: '操作',
      key: 'ops',
      width: 250,
      render: (_: unknown, v) => (
        <Space size={0} wrap>
          {v.status === 'DRAFT' && (
            <Button
              type="link"
              size="small"
              loading={publishing === v.id}
              onClick={() => void onPublish(v)}
            >
              发布
            </Button>
          )}
          {v.status === 'PUBLISHED' && (
            <Button
              type="link"
              size="small"
              danger
              loading={acting === `disable:${v.id}`}
              onClick={() => confirmDisable(v)}
            >
              停用
            </Button>
          )}
          {v.status !== 'DRAFT' && (
            <Button
              type="link"
              size="small"
              loading={acting === `rollback:${v.id}`}
              onClick={() => confirmRollback(v)}
            >
              回退
            </Button>
          )}
          <Button type="link" size="small" onClick={() => setTrialVersion(v)}>
            试跑
          </Button>
          {v.status !== 'PUBLISHED' && (
            <Button
              type="link"
              size="small"
              danger
              loading={acting === `delete:${v.id}`}
              onClick={() => confirmDelete(v)}
            >
              删除
            </Button>
          )}
        </Space>
      ),
    },
  ]

  return (
    <Drawer
      title={detail ? `分析模板：${detail.template.name}` : '分析模板'}
      width={DRAWER_DEFAULT}
      open={templateId != null}
      onClose={onClose}
      destroyOnHidden
      extra={
        detail && (
          <Button
            type="primary"
            onClick={() => onNewVersion(detail.template, detail.versions[0])}
          >
            新建版本
          </Button>
        )
      }
    >
      {!detail ? (
        <Empty description={loading ? '加载中…' : '暂无数据'} />
      ) : (
        <>
          <Typography.Paragraph type="secondary" style={{ marginBottom: 12 }}>
            {detail.template.description || '（无描述）'}
          </Typography.Paragraph>
          <Table<AnalysisTemplateVersionView>
            rowKey="id"
            size="small"
            loading={loading}
            columns={columns}
            dataSource={detail.versions}
            pagination={false}
            expandable={{
              expandedRowRender: (version) => <StepPreviewTable steps={version.steps} />,
            }}
          />
          <TrialDrawer version={trialVersion} onClose={() => setTrialVersion(null)} />
        </>
      )}
    </Drawer>
  )
}

function StepPreviewTable({ steps }: { steps: AnalysisStepView[] }) {
  const columns: TableColumnsType<AnalysisStepView> = [
    { title: '#', dataIndex: 'order', width: 50 },
    { title: '步骤', dataIndex: 'stepKey', width: 140 },
    {
      title: '插件',
      key: 'plugin',
      render: (_: unknown, s) => `${s.pluginId}@${s.pluginVersion}`,
    },
    {
      title: '类型',
      dataIndex: 'pluginType',
      width: 90,
      render: (v: string) => (
        <Tag color={ANALYSIS_PLUGIN_TYPE_COLOR[v] ?? 'default'}>
          {ANALYSIS_PLUGIN_TYPE_LABEL[v] ?? v}
        </Tag>
      ),
    },
    {
      title: '必要',
      dataIndex: 'required',
      width: 70,
      render: (v: boolean) => (v ? '是' : '否'),
    },
    {
      title: '超时/重试',
      key: 'budget',
      width: 110,
      render: (_: unknown, s) => `${s.timeoutSeconds}s / ${s.maxAttempts} 次`,
    },
    {
      title: '配置',
      dataIndex: 'config',
      render: (v: Record<string, string>) =>
        Object.keys(v).length ? (
          <Typography.Text style={{ fontSize: 12 }} code>
            {JSON.stringify(v)}
          </Typography.Text>
        ) : (
          '-'
        ),
    },
  ]
  return (
    <Table<AnalysisStepView>
      rowKey={(s) => `${s.order}-${s.stepKey}`}
      size="small"
      columns={columns}
      dataSource={steps}
      pagination={false}
    />
  )
}

// ---------------- FR-16 版本试跑 ----------------

const MAX_TRIAL_SAMPLES = 10

function TrialDrawer({
  version,
  onClose,
}: {
  version: AnalysisTemplateVersionView | null
  onClose: () => void
}) {
  const [materials, setMaterials] = useState<MaterialView[]>([])
  const [materialsLoading, setMaterialsLoading] = useState(false)
  const [selected, setSelected] = useState<string[]>([])
  const [revisionByMaterial, setRevisionByMaterial] = useState<Record<string, string>>({})
  const [resolving, setResolving] = useState(false)
  const [running, setRunning] = useState(false)
  const [trial, setTrial] = useState<AnalysisTrialView | null>(null)

  useEffect(() => {
    if (!version) return
    setSelected([])
    setRevisionByMaterial({})
    setTrial(null)
    setMaterialsLoading(true)
    listMaterials('ACTIVE')
      .then(setMaterials)
      .catch((e) => message.error(`加载样本资料失败：${(e as Error).message}`))
      .finally(() => setMaterialsLoading(false))
  }, [version])

  const onSelect = async (ids: string[]) => {
    setSelected(ids)
    setTrial(null)
    const missing = ids.filter((id) => !revisionByMaterial[id])
    if (missing.length === 0) return
    setResolving(true)
    try {
      const details = await Promise.all(missing.map((id) => getMaterial(id)))
      setRevisionByMaterial((prev) => {
        const next = { ...prev }
        details.forEach((d) => {
          const latest = d.revisions[0]
          if (latest) next[d.material.id] = latest.id
        })
        return next
      })
    } catch (e) {
      message.error(`读取样本资料最新修订失败：${(e as Error).message}`)
    } finally {
      setResolving(false)
    }
  }

  const onRun = async () => {
    if (!version) return
    const ids = selected.map((id) => revisionByMaterial[id]).filter((id): id is string => !!id)
    if (selected.length === 0) {
      message.error('请至少选择一份样本资料')
      return
    }
    if (ids.length !== selected.length) {
      message.error('部分资料尚未取到最新修订，请重新选择后再试跑')
      return
    }
    setRunning(true)
    try {
      const result = await trialAnalysisTemplateVersion(version.id, ids)
      setTrial(result)
      if (result.status === 'SUCCEEDED') {
        message.success('试跑完成')
      } else {
        message.warning('试跑未成功，请查看结果与步骤状态')
      }
    } catch (e) {
      message.error(`试跑失败：${(e as Error).message}`)
    } finally {
      setRunning(false)
    }
  }

  return (
    <Drawer
      title={
        version
          ? `试跑 v${version.version}（${ANALYSIS_VERSION_STATUS_LABEL[version.status] ?? version.status}）`
          : '模板试跑'
      }
      width={DRAWER_DEFAULT}
      open={version != null}
      onClose={onClose}
      destroyOnHidden
      footer={
        <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
          <Button onClick={onClose}>关闭</Button>
          <Button
            type="primary"
            loading={running}
            disabled={selected.length === 0 || resolving}
            onClick={() => void onRun()}
          >
            运行试跑
          </Button>
        </Space>
      }
    >
      <Typography.Paragraph type="secondary">
        任意状态版本均可试跑：取所选资料各自最新修订同步执行一次，产物不进入资料修订的分析历史。
        最多 {MAX_TRIAL_SAMPLES} 份样本，首项为主资料。
      </Typography.Paragraph>
      <Form layout="vertical">
        <Form.Item
          label={`样本资料（${selected.length}/${MAX_TRIAL_SAMPLES}，可读有效资料）`}
          extra={resolving ? '正在读取最新修订…' : '按选择顺序，首项为主资料'}
        >
          <Select
            mode="multiple"
            style={{ width: '100%' }}
            loading={materialsLoading}
            value={selected}
            onChange={(ids: string[]) => void onSelect(ids.slice(0, MAX_TRIAL_SAMPLES))}
            placeholder="选择一起试跑的资料"
            options={materials.map((m) => ({
              value: m.id,
              label: `${m.title}（第 ${m.latestRevisionNo} 版）`,
            }))}
          />
        </Form.Item>
      </Form>
      {trial && <TrialResult trial={trial} />}
    </Drawer>
  )
}

function TrialResult({ trial }: { trial: AnalysisTrialView }) {
  const diff = trial.diff
  const result = trial.result
  return (
    <>
      <Descriptions size="small" column={2} bordered style={{ marginBottom: 12 }}>
        <Descriptions.Item label="版本">
          v{trial.templateVersion}（{ANALYSIS_VERSION_STATUS_LABEL[trial.versionStatus] ?? trial.versionStatus}）
        </Descriptions.Item>
        <Descriptions.Item label="执行状态">
          <Tag color={ANALYSIS_RUN_STATUS_COLOR[trial.status] ?? 'default'}>
            {ANALYSIS_RUN_STATUS_LABEL[trial.status] ?? trial.status}
          </Tag>
        </Descriptions.Item>
        <Descriptions.Item label="样本输入" span={2}>
          <Space size={[4, 4]} wrap>
            {trial.inputRevisionIds.map((id) => (
              <Tag key={id}>{id}</Tag>
            ))}
          </Space>
        </Descriptions.Item>
      </Descriptions>
      {trial.error && <Alert type="error" showIcon message={trial.error} style={{ marginBottom: 12 }} />}

      <Typography.Title level={5}>与现版本差异</Typography.Title>
      {diff.baseVersion == null ? (
        <Typography.Paragraph type="secondary">
          当前模板还没有已发布版本，试跑没有可对比的基线。
        </Typography.Paragraph>
      ) : (
        <>
          <Space size={[4, 4]} wrap style={{ marginBottom: 8 }}>
            <Tag>基线 v{diff.baseVersion}</Tag>
            <Tag color={diff.businessDomainsChanged ? 'orange' : 'default'}>
              业务领域{diff.businessDomainsChanged ? '有变更' : '无变化'}
            </Tag>
            <Tag color={diff.contentTypesChanged ? 'orange' : 'default'}>
              内容类型{diff.contentTypesChanged ? '有变更' : '无变化'}
            </Tag>
          </Space>
          <Table<AnalysisTrialStepDiffView>
            rowKey="stepKey"
            size="small"
            pagination={false}
            dataSource={diff.steps}
            columns={[
              { title: '步骤', dataIndex: 'stepKey' },
              {
                title: '变化',
                dataIndex: 'change',
                width: 110,
                render: (v: string) => (
                  <Tag color={ANALYSIS_TRIAL_DIFF_COLOR[v] ?? 'default'}>
                    {ANALYSIS_TRIAL_DIFF_LABEL[v] ?? v}
                  </Tag>
                ),
              },
              {
                title: '变更字段',
                dataIndex: 'changedFields',
                render: (v: string[]) =>
                  v.length ? v.map((f) => ANALYSIS_STEP_FIELD_LABEL[f] ?? f).join('、') : '-',
              },
            ]}
          />
        </>
      )}

      <Typography.Title level={5} style={{ marginTop: 16 }}>试跑产物</Typography.Title>
      <Typography.Title level={5} style={{ fontSize: 14 }}>摘要</Typography.Title>
      <Typography.Paragraph style={{ whiteSpace: 'pre-wrap' }}>
        {summaryText(result.summary)}
      </Typography.Paragraph>
      <Typography.Title level={5} style={{ fontSize: 14 }}>分类建议</Typography.Title>
      <Space size={[4, 4]} wrap style={{ marginBottom: 12 }}>
        {stringList(result.classification.businessDomains).map((c) => (
          <Tag key={`d-${c}`}>{c}</Tag>
        ))}
        {stringList(result.classification.contentTypes).map((c) => (
          <Tag key={`t-${c}`} color="blue">
            {c}
          </Tag>
        ))}
        {stringList(result.classification.businessDomains).length === 0
          && stringList(result.classification.contentTypes).length === 0 && (
            <Typography.Text type="secondary">暂无分类建议</Typography.Text>
          )}
      </Space>
      <Typography.Title level={5} style={{ fontSize: 14 }}>候选知识</Typography.Title>
      <Table<Record<string, unknown>>
        rowKey={(_, i) => String(i)}
        size="small"
        pagination={false}
        dataSource={result.candidates}
        locale={{ emptyText: <Empty description="暂无候选知识" /> }}
        columns={[
          { title: '标题', dataIndex: 'title', render: (v: unknown) => String(v ?? '-') },
          { title: '结论', dataIndex: 'conclusion', render: (v: unknown) => String(v ?? '-') },
          {
            title: '待核实',
            dataIndex: 'needsVerification',
            width: 90,
            render: (v: unknown) => (v ? <Tag color="orange">待核实</Tag> : '-'),
          },
        ]}
      />
      {result.differences.length > 0 && (
        <>
          <Typography.Title level={5} style={{ fontSize: 14 }}>版本 / 环境差异</Typography.Title>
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
          <Typography.Title level={5} style={{ fontSize: 14 }}>同条件冲突</Typography.Title>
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
          style={{ marginTop: 12 }}
          type="warning"
          showIcon
          message="证据缺口 / 待核实"
          description={
            <>
              {result.evidenceGaps.length > 0 && <div>证据缺口：{result.evidenceGaps.join('；')}</div>}
              {result.pendingReview.length > 0 && <div>待核实：{result.pendingReview.join('；')}</div>}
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
            width: 200,
            render: (_: unknown, s) => `${s.pluginId}@${s.pluginVersion}`,
          },
          {
            title: '路由',
            dataIndex: 'aiRoute',
            width: 100,
            render: (v: string | null) =>
              v ? <Tag color={v === 'RUNNER' ? 'purple' : 'default'}>{v === 'RUNNER' ? 'Runner' : '模型直连'}</Tag> : '—',
          },
          {
            title: 'Runner 会话',
            dataIndex: 'aiSessionId',
            width: 180,
            render: (v: string | null) =>
              v ? (
                <Typography.Text copyable style={{ fontSize: 12 }} ellipsis>
                  {v}
                </Typography.Text>
              ) : (
                '—'
              ),
          },
          {
            title: '状态',
            dataIndex: 'status',
            width: 100,
            render: (v: string) => (
              <Tag color={ANALYSIS_STEP_STATUS_COLOR[v] ?? 'default'}>
                {ANALYSIS_STEP_STATUS_LABEL[v] ?? v}
              </Tag>
            ),
          },
          {
            title: '复用 / 失效',
            key: 'reuse',
            render: (_: unknown, s) =>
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
                '—'
              ),
          },
        ]}
      />
    </>
  )
}

function summaryText(summary: unknown): string {
  if (typeof summary === 'string') return summary
  if (summary == null) return '暂无摘要'
  return JSON.stringify(summary)
}

function stringList(value: unknown): string[] {
  return Array.isArray(value) ? value.map((v) => String(v)) : []
}
