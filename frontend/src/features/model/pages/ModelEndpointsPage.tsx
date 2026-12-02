// CAP-48 模型接入管理页（仅 ADMIN）：端点登记 + 连接测试 + 平台默认 + 启停/删除。
// 可新建类型两种：通用模型（CHAT，问答执行体用）、决策（DECISION，CAP-55 laya 决策边车，
// 提案分诊等 System 1 判断用）。EMBEDDING 自 CAP-116 随知识库去向量化下线：不可新建、
// 不可测试/设默认，存量记录保留展示并标「已停用」。
import { useCallback, useEffect, useState } from 'react'
import {
  Alert,
  Badge,
  Button,
  Card,
  Descriptions,
  Divider,
  Drawer,
  Form,
  Input,
  InputNumber,
  Popconfirm,
  Select,
  Space,
  Tag,
  Tooltip,
  Typography,
  message,
} from 'antd'
import { ApiOutlined, EditOutlined, PlusOutlined, ReloadOutlined } from '@ant-design/icons'
import {
  changeEndpointStatus,
  createModelEndpoint,
  deleteModelEndpoint,
  listModelEndpoints,
  setDefaultEndpoint,
  testModelEndpoint,
  testModelEndpointDraft,
  updateModelEndpoint,
} from '../api'
import type { EndpointTestResult, ModelEndpoint, ModelEndpointInput } from '../types'
import { usePermissions } from '../../auth/usePermissions'
import { pageCardStyle, pageCardBodyFlexStyle } from '../../../shared/utils/pageLayout'
import FitTable from '../../../shared/components/FitTable'
import { showError } from '../../../shared/utils/showError'
import { LIST_PAGINATION } from '../../../shared/utils/table'
import { fmtTime } from '../../../shared/utils/format'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'

// 可新建类型只有 CHAT / DECISION；EMBEDDING 自 CAP-116 下线，存量记录只在列表/抽屉里展示
const KIND_OPTIONS = [
  { value: 'CHAT', label: '通用模型（对话，Chat Completions）' },
  { value: 'DECISION', label: '决策（laya 决策边车，System 1 类型化判断）' },
]

/** 提供方选项按类型走：对话端点打 /chat/completions；决策端点走 laya 边车自己的 /healthz + /v1/predict */
const PROVIDER_OPTIONS: Record<string, { value: string; label: string }[]> = {
  CHAT: [
    { value: 'openai-compatible', label: 'OpenAI 兼容 /chat/completions' },
    { value: 'mock', label: 'Mock（假回复，测试用）' },
  ],
  DECISION: [
    { value: 'laya', label: 'laya 决策边车（/healthz + /v1/predict）' },
    { value: 'mock', label: 'Mock（假决策，测试用）' },
  ],
}

const KIND_META: Record<string, { label: string; color: string }> = {
  EMBEDDING: { label: '向量化（已停用）', color: 'default' },
  CHAT: { label: '通用模型', color: 'purple' },
  DECISION: { label: '决策', color: 'cyan' },
}

const kindMeta = (kind: string) => KIND_META[kind] ?? { label: kind, color: 'default' }

const PROVIDER_COLOR: Record<string, string> = {
  'openai-compatible': 'blue',
  mock: 'default',
}

const isDecisionKind = (kind?: string | null) => kind === 'DECISION'
/** 存量 EMBEDDING（CAP-116 已停用）：不可测试/设默认，仅供展示与删除 */
const isLegacyEmbeddingKind = (kind?: string | null) => kind === 'EMBEDDING'

/** 测试成功 toast */
const okToast = (r: EndpointTestResult) => `连接成功（${r.latencyMs} ms）`

/** 测试结果提示条：成功展示延迟与实测模型名 */
function TestResultAlert({ result }: { result: EndpointTestResult }) {
  return (
    <Alert
      type={result.ok ? 'success' : 'error'}
      showIcon
      message={`${result.ok ? '连接成功' : '连接失败'}：${result.message}`}
      description={
        result.ok ? (
          <Space size={16} wrap>
            <span>耗时 {result.latencyMs} ms</span>
            {result.model && <span>模型 {result.model}</span>}
          </Space>
        ) : undefined
      }
    />
  )
}

export default function ModelEndpointsPage() {
  const [items, setItems] = useState<ModelEndpoint[]>([])
  const [loading, setLoading] = useState(false)
  const [editOpen, setEditOpen] = useState(false)
  const [editing, setEditing] = useState<ModelEndpoint | null>(null)
  const [managing, setManaging] = useState<ModelEndpoint | null>(null)
  const [saving, setSaving] = useState(false)
  const [testingForm, setTestingForm] = useState(false)
  const [formResult, setFormResult] = useState<EndpointTestResult | null>(null)
  const [testingId, setTestingId] = useState<number | null>(null)
  const [manageResult, setManageResult] = useState<EndpointTestResult | null>(null)
  const [form] = Form.useForm<ModelEndpointInput>()
  const formProvider = Form.useWatch('provider', form)
  const formKind = Form.useWatch('kind', form)
  const isMock = formProvider === 'mock'
  const isDecision = isDecisionKind(formKind)
  const { canAction } = usePermissions()
  const canManage = canAction('admin.models.action.manage')
  const canTest = canAction('admin.models.action.test')

  const reload = useCallback(async () => {
    setLoading(true)
    try {
      setItems(await listModelEndpoints())
    } catch (e) {
      showError(e, '加载模型端点失败')
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    reload()
  }, [reload])

  useEffect(() => {
    if (!editOpen) return
    setFormResult(null)
    form.setFieldsValue(
      editing
        ? {
            kind: editing.kind,
            name: editing.name,
            provider: editing.provider,
            baseUrl: editing.baseUrl ?? '',
            apiKey: '',
            model: editing.model ?? '',
            timeoutSeconds: editing.timeoutSeconds,
          }
        : {
            kind: 'CHAT',
            name: '',
            provider: 'openai-compatible',
            baseUrl: '',
            apiKey: '',
            model: '',
            timeoutSeconds: 30,
          },
    )
  }, [editOpen, editing, form])

  const onSave = async (values: ModelEndpointInput) => {
    setSaving(true)
    try {
      const payload: ModelEndpointInput = {
        ...values,
        // mock 端点不需要地址/模型/凭据，留空串会被服务端当"已填"（校验只判 blank，两者等价，这里清干净）
        baseUrl: isMock ? undefined : values.baseUrl,
        model: isMock ? undefined : values.model,
        apiKey: values.apiKey || undefined,
      }
      if (editing) {
        // apiKey 留空 = 保持现有凭据不变
        await updateModelEndpoint(editing.id, payload)
        message.success('已更新')
      } else {
        await createModelEndpoint(payload)
        message.success(
          isDecision
            ? '已创建，建议先点「测试」跑一次样例决策（会实调 /healthz 与 /v1/predict）'
            : '已创建，建议先点「测试」发一条探针消息',
        )
      }
      setEditOpen(false)
      reload()
    } catch (e) {
      showError(e, '保存失败')
    } finally {
      setSaving(false)
    }
  }

  /** 表单内「测试连接」：新建/改了凭据走未保存预检；编辑且凭据未改时测已保存实例（探测结果会落库） */
  const onTestForm = async () => {
    // 决策端点的模型名是 checkpoint 别名、可空（空 = 边车自己路由），故不参与必填校验
    const probeRequired = isDecisionKind(form.getFieldValue('kind'))
      ? ['kind', 'provider', 'baseUrl']
      : ['kind', 'provider', 'baseUrl', 'model']
    try {
      // 只校验探针非填不可的几项：名称之类的留给「保存」，不该挡住试连
      await form.validateFields(probeRequired)
    } catch {
      return // 校验未过，错误已标红
    }
    // 取值必须取整个表单：validateFields(nameList) 只回 nameList 那几个字段
    //（rc-field-form：`getFieldsValue(namePathList)`），拿它的返回值当表单值用，
    // apiKey 与 timeoutSeconds 会被静默丢掉——表现是服务端不发 Authorization、上游回 401。
    const values = form.getFieldsValue()
    setTestingForm(true)
    try {
      const base: ModelEndpointInput = {
        ...values,
        kind: values.kind ?? editing?.kind,
        name: values.name || editing?.name || '（未命名端点）',
        baseUrl: isMock ? undefined : values.baseUrl,
        model: isMock ? undefined : values.model,
      }
      const r =
        editing && !values.apiKey
          ? await testModelEndpoint(editing.id)
          : await testModelEndpointDraft(base)
      setFormResult(r)
      if (r.ok) {
        message.success(okToast(r))
      } else {
        message.error(`连接失败：${r.message}`)
      }
    } catch (e) {
      showError(e, '测试失败')
    } finally {
      setTestingForm(false)
    }
  }

  /** 管理抽屉内「测试连接」：已存端点，回写 last_test_* */
  const onTest = async (row: ModelEndpoint) => {
    setTestingId(row.id)
    setManageResult(null)
    try {
      const r = await testModelEndpoint(row.id)
      setManageResult(r)
      if (r.ok) {
        message.success(okToast(r))
      } else {
        message.error(`连接失败：${r.message}`)
      }
      reload()
    } catch (e) {
      showError(e, '测试失败')
    } finally {
      setTestingId(null)
    }
  }

  const onSetDefault = async (row: ModelEndpoint) => {
    try {
      await setDefaultEndpoint(row.id)
      message.success(`「${row.name}」已设为该类型的平台默认端点`)
      reload()
    } catch (e) {
      showError(e, '设置默认失败')
    }
  }

  const onToggle = async (row: ModelEndpoint) => {
    try {
      await changeEndpointStatus(row.id, row.status === 'active' ? 'disabled' : 'active')
      message.success(
        row.status === 'active'
          ? isDecisionKind(row.kind)
            ? '已停用（决策类能力降级为人工路径，不再出建议）'
            : '已停用'
          : '已启用',
      )
      reload()
    } catch (e) {
      showError(e, '操作失败')
    }
  }

  const onDelete = async (row: ModelEndpoint) => {
    try {
      await deleteModelEndpoint(row.id)
      message.success('已删除')
      setManaging(null)
      reload()
    } catch (e) {
      showError(e, '删除失败')
    }
  }

  return (
    <Card
      style={pageCardStyle}
      styles={{ body: pageCardBodyFlexStyle }}
      title="模型接入"
      extra={
        <Space>
          <Button icon={<ReloadOutlined />} onClick={reload}>刷新</Button>
          {canManage && (
            <Button
              type="primary"
              icon={<PlusOutlined />}
              onClick={() => {
                setEditing(null)
                setEditOpen(true)
              }}
            >
              新建端点
            </Button>
          )}
        </Space>
      }
    >
      <Typography.Paragraph type="secondary">
        登记模型服务端点。<b>通用模型（对话）</b>端点供模型问答执行体使用。<b>决策（DECISION）</b>端点指向
        laya 决策边车（<code>tools/laya-sidecar</code>），供提案分诊这类高频低风险的判断使用；连接测试会实调
        <code>/healthz</code> 与一条固定样例 <code>/v1/predict</code>，探不过或端点未配置时相关能力整体降级为人工路径。
        向量化（EMBEDDING）端点已随知识库去向量化下线（CAP-116），存量记录保留展示并标「已停用」，不可新建。
        密钥加密存储，不回显。
      </Typography.Paragraph>
      <FitTable<ModelEndpoint>
        rowKey="id"
        loading={loading}
        dataSource={items}
        pagination={LIST_PAGINATION}
        locale={{
          emptyText: canManage
            ? '还没有端点，点右上角「新建端点」接入对话 / 决策模型服务'
            : '还没有端点',
        }}
        columns={[
          {
            title: '名称',
            dataIndex: 'name',
            render: (name: string, row) => (
              <Space size={6}>
                <span>{name}</span>
                {row.isDefault && <Tag color="gold">默认</Tag>}
              </Space>
            ),
          },
          {
            title: '类型',
            dataIndex: 'kind',
            width: 110,
            render: (k: string) => <Tag color={kindMeta(k).color}>{kindMeta(k).label}</Tag>,
          },
          {
            title: '模型',
            key: 'model',
            render: (_, row) => (
              <Space size={6}>
                <Tag color={PROVIDER_COLOR[row.provider] ?? 'default'}>{row.provider}</Tag>
                <Typography.Text style={{ fontSize: 12 }}>{row.model ?? '—'}</Typography.Text>
              </Space>
            ),
          },
          {
            title: '超时',
            dataIndex: 'timeoutSeconds',
            width: 80,
            render: (t: number) => `${t}s`,
          },
          {
            title: '状态',
            dataIndex: 'status',
            width: 90,
            render: (s: string) => (
              <Tag color={s === 'active' ? 'green' : 'default'}>{s === 'active' ? '启用' : '停用'}</Tag>
            ),
          },
          {
            title: '最近测试',
            key: 'lastTest',
            width: 170,
            render: (_, row) => {
              if (!row.lastTestAt) {
                return <Typography.Text type="secondary">未测试</Typography.Text>
              }
              return (
                <Tooltip title={row.lastTestMessage ?? ''}>
                  <Space size={6}>
                    <Badge status={row.lastTestOk ? 'success' : 'error'} />
                    <span style={{ fontSize: 12 }}>{fmtTime(row.lastTestAt)}</span>
                  </Space>
                </Tooltip>
              )
            },
          },
          {
            title: '操作',
            width: 140,
            render: (_, row) => (
              <Space>
                {canTest && !isLegacyEmbeddingKind(row.kind) && (
                  <Button
                    size="small"
                    loading={testingId === row.id}
                    onClick={() => onTest(row)}
                  >
                    测试
                  </Button>
                )}
                <Button
                  size="small"
                  onClick={() => {
                    setManaging(row)
                    setManageResult(null)
                  }}
                >
                  管理
                </Button>
              </Space>
            ),
          },
        ]}
      />

      {/* 新建/编辑抽屉 */}
      <Drawer
        title={editing ? `编辑端点「${editing.name}」` : '新建端点'}
        open={editOpen}
        onClose={() => setEditOpen(false)}
        width={DRAWER_DEFAULT}
        destroyOnHidden
        footer={
          <Space style={{ display: 'flex', justifyContent: 'space-between', width: '100%' }}>
            {canTest && (
              <Tooltip
                title={
                  editing && !form.getFieldValue('apiKey')
                    ? '凭据未修改，将测试已保存的端点'
                    : '按当前表单内容试连一次，凭据不会保存'
                }
              >
                <Button icon={<ApiOutlined />} loading={testingForm} onClick={onTestForm}>
                  测试连接
                </Button>
              </Tooltip>
            )}
            <Space>
              <Button onClick={() => setEditOpen(false)}>取消</Button>
              {canManage && (
                <Button type="primary" loading={saving} onClick={() => form.submit()}>
                  保存
                </Button>
              )}
            </Space>
          </Space>
        }
      >
        <Form form={form} layout="vertical" onFinish={onSave}>
          {formResult && (
            <>
              <TestResultAlert result={formResult} />
              <Divider />
            </>
          )}
          <Form.Item
            label="类型"
            name="kind"
            rules={[{ required: true, message: '请选择类型' }]}
            extra={
              editing
                ? '类型创建后不可变更，需要另一种类型请新建端点'
                : '通用模型端点用于问答执行体；决策端点用于提案分诊等类型化判断'
            }
          >
            <Select
              options={KIND_OPTIONS}
              disabled={!!editing}
              // 换类型时把提供方归位到该类型的默认值：否则切到「决策」会留着 openai-compatible，保存必被 400
              onChange={(k: string) => form.setFieldValue('provider', PROVIDER_OPTIONS[k]?.[0]?.value)}
            />
          </Form.Item>
          <Form.Item label="提供方" name="provider" rules={[{ required: true, message: '请选择提供方' }]}>
            <Select options={PROVIDER_OPTIONS[formKind ?? 'CHAT'] ?? PROVIDER_OPTIONS.CHAT} />
          </Form.Item>
          <Form.Item label="名称" name="name" rules={[{ required: true, message: '请输入名称' }]}>
            <Input
              placeholder={isDecision ? '如 laya 决策边车（GPU 机 8377）' : '如 公司通用模型 / 阿里云 qwen-plus'}
            />
          </Form.Item>
          {!isMock && (
            <>
              <Form.Item
                label="服务地址"
                name="baseUrl"
                rules={[{ required: true, message: '请输入服务地址' }]}
                extra={
                  isDecision
                    ? 'laya 边车根地址，调用时自动拼 /healthz 与 /v1/predict，如 http://127.0.0.1:8377（注意不带 /v1）'
                    : 'OpenAI 兼容服务根地址，调用时自动拼 /chat/completions，如 https://api.openai.com/v1'
                }
              >
                <Input placeholder={isDecision ? 'http://127.0.0.1:8377' : 'https://api.openai.com/v1'} />
              </Form.Item>
              <Form.Item
                label="API Key"
                name="apiKey"
                extra={
                  isDecision
                    ? '边车协议本无鉴权；边车放在网关后面时才需要填'
                    : editing
                      ? '留空表示保持现有密钥不变'
                      : '加密存储，不回显；本地服务无需鉴权时可留空'
                }
              >
                <Input.Password placeholder={editing ? '（不修改请留空）' : '粘贴 API Key（可留空）'} autoComplete="off" />
              </Form.Item>
              <Form.Item
                label={isDecision ? 'Checkpoint（可空）' : '模型名'}
                name="model"
                // 决策端点的 checkpoint 别名可空（空 = 边车按语言自己路由），不该逼用户填
                rules={isDecision ? [] : [{ required: true, message: '请输入模型名' }]}
                extra={
                  isDecision
                    ? '留空 = 由边车按语言/脚本自动选（english / multilingual / typed-decisions）；填了就钉死它'
                    : '传给 /chat/completions 的 model 字段，如 gpt-4o-mini / qwen-plus'
                }
              >
                <Input placeholder={isDecision ? '（留空即自动路由）' : 'gpt-4o-mini'} />
              </Form.Item>
            </>
          )}
          <Form.Item label="超时（秒）" name="timeoutSeconds" extra="单次请求超时 1~600">
            <InputNumber min={1} max={600} style={{ width: 200 }} />
          </Form.Item>
        </Form>
      </Drawer>

      {/* 管理抽屉：测试/设为默认/启停/删除（行内只留最常用的「测试」） */}
      <Drawer
        title={managing ? `端点「${managing.name}」` : ''}
        open={!!managing}
        onClose={() => setManaging(null)}
        width={DRAWER_DEFAULT}
        destroyOnHidden
      >
        {managing && (
          <>
            <Descriptions column={1} size="small" bordered>
              <Descriptions.Item label="类型">
                <Tag color={kindMeta(managing.kind).color}>{kindMeta(managing.kind).label}</Tag>
              </Descriptions.Item>
              <Descriptions.Item label="提供方">{managing.provider}</Descriptions.Item>
              <Descriptions.Item label="服务地址">{managing.baseUrl ?? '—'}</Descriptions.Item>
              <Descriptions.Item label={isDecisionKind(managing.kind) ? 'Checkpoint' : '模型'}>
                {managing.model ?? (isDecisionKind(managing.kind) ? '自动路由' : '—')}
              </Descriptions.Item>
              <Descriptions.Item label="凭据">
                {managing.hasApiKey ? <Tag color="green">已配置</Tag> : <Tag>未配置</Tag>}
              </Descriptions.Item>
              <Descriptions.Item label="超时">{managing.timeoutSeconds}s</Descriptions.Item>
              <Descriptions.Item label="状态">
                <Tag color={managing.status === 'active' ? 'green' : 'default'}>
                  {managing.status === 'active' ? '启用' : '停用'}
                </Tag>
                {managing.isDefault && <Tag color="gold">平台默认</Tag>}
              </Descriptions.Item>
              <Descriptions.Item label="最近测试">
                {managing.lastTestAt ? (
                  // 时间与结果消息分上下两行：同行 Space 里长消息会把时间挤成竖排折行
                  <Space direction="vertical" size={2} style={{ width: '100%' }}>
                    <Space size={6}>
                      <Badge status={managing.lastTestOk ? 'success' : 'error'} />
                      <span style={{ whiteSpace: 'nowrap' }}>{fmtTime(managing.lastTestAt)}</span>
                    </Space>
                    {managing.lastTestMessage && (
                      <Typography.Paragraph
                        type="secondary"
                        style={{ fontSize: 12, marginBottom: 0, wordBreak: 'break-all' }}
                        ellipsis={{ rows: 3, expandable: true, symbol: '展开' }}
                      >
                        {managing.lastTestMessage}
                      </Typography.Paragraph>
                    )}
                  </Space>
                ) : (
                  '未测试'
                )}
              </Descriptions.Item>
            </Descriptions>

            {manageResult && (
              <div style={{ marginTop: 12 }}>
                <TestResultAlert result={manageResult} />
              </div>
            )}

            {isLegacyEmbeddingKind(managing.kind) && (
              <Alert
                style={{ marginTop: 12 }}
                type="info"
                showIcon
                message="EMBEDDING 端点已随知识库去向量化下线（CAP-116）"
                description="该记录仅供查看，不再参与任何调用链，也不可测试/设默认；确认无用后可删除。"
              />
            )}

            <Divider />
            <Space wrap>
              {canTest && !isLegacyEmbeddingKind(managing.kind) && (
                <Button
                  icon={<ApiOutlined />}
                  loading={testingId === managing.id}
                  onClick={() => onTest(managing)}
                >
                  测试连接
                </Button>
              )}
              {canManage && (
                <>
                  {!isLegacyEmbeddingKind(managing.kind) && (
                    <>
                      <Button
                        icon={<EditOutlined />}
                        onClick={() => {
                          setEditing(managing)
                          setManageResult(null)
                          setEditOpen(true)
                        }}
                      >
                        编辑
                      </Button>
                      <Tooltip
                        title={
                          isDecisionKind(managing.kind)
                            ? '设为默认后，未指定端点的决策类能力（如提案分诊）回落到它；不设则相关能力整体降级为人工路径'
                            : '设为默认后，未指定端点的模型问答回落到它'
                        }
                      >
                        <Button disabled={managing.isDefault} onClick={() => onSetDefault(managing)}>
                          设为平台默认
                        </Button>
                      </Tooltip>
                    </>
                  )}
                  <Button onClick={() => onToggle(managing)}>
                    {managing.status === 'active' ? '停用' : '启用'}
                  </Button>
                  <Popconfirm
                    title="删除该端点？"
                    description={
                      isDecisionKind(managing.kind)
                        ? '被决策类能力引用时会被拒绝并列出引用方；删掉后相关能力降级为人工路径。'
                        : '被模型问答等资源引用时会被拒绝并列出引用方。'
                    }
                    okText="删除"
                    okButtonProps={{ danger: true }}
                    onConfirm={() => onDelete(managing)}
                  >
                    <Button danger>删除</Button>
                  </Popconfirm>
                </>
              )}
            </Space>
          </>
        )}
      </Drawer>
    </Card>
  )
}
