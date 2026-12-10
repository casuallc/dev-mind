import { useEffect, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import {
  Button,
  Card,
  Checkbox,
  Form,
  Input,
  Modal,
  Segmented,
  Space,
  Tag,
  Tooltip,
  Typography,
  message,
} from 'antd'
import { PlusOutlined, ReloadOutlined, RocketOutlined } from '@ant-design/icons'
import {
  createAgentNode,
  listRunnerPackages,
  listAgentNodes,
  upgradeAgentNode,
} from '../api'
import type { AgentNode, IssuedNode, RunnerPackage } from '../types'
import RunnerPackagePanel from '../components/RunnerPackagePanel'
import { packageForNode } from '../utils/runnerPackages'
import AuditLogsPanel from '../components/AuditLogsPanel'
import EgressRulesPanel from '../components/EgressRulesPanel'
import NodeFilesPanel from '../components/NodeFilesPanel'
import NodeCreatedModal from '../components/NodeCreatedModal'
import { fmtTime, fmtBytes } from '../../../shared/utils/format'
import { pageCardStyle, pageCardBodyFlexStyle } from '../../../shared/utils/pageLayout'
import FitTable from '../../../shared/components/FitTable'
import { showError } from '../../../shared/utils/showError'
import { LIST_PAGINATION } from '../../../shared/utils/table'
import { usePermittedView, usePermissions } from '../../auth/usePermissions'

const statusColor: Record<string, string> = {
  ONLINE: 'green',
  OFFLINE: 'default',
  DISABLED: 'red',
}

/**
 * CAP-21 后台页：Agent 节点（仅 ADMIN）。页内 Segmented 五视图——「节点列表」「Runner 包」（CAP-121 Go 六平台托管包）、
 * 「出口规则」（CAP-70）、「审计日志」（CAP-71）与「文件浏览」（CAP-65，?view=files&nodeId= 直达），
 * 原独立菜单均已并入此页（旧路径 /admin/agent/package、/admin/agent/audit-logs、/admin/agent/egress-rules、
 * /admin/agent/files 重定向 ?view=…）；单节点的观测/配置/运维操作收在详情页（/admin/agent/nodes/:id）。
 */
type NodesView = 'nodes' | 'package' | 'audit' | 'egress' | 'files'
const VIEWS: NodesView[] = ['nodes', 'package', 'audit', 'egress', 'files']
/** CAP-103 页签权限节点（与后端权限目录一致） */
const VIEW_PERMISSIONS: Record<NodesView, string> = {
  nodes: 'admin.agent-nodes.tab.nodes',
  package: 'admin.agent-nodes.tab.package',
  audit: 'admin.agent-nodes.tab.audit',
  egress: 'admin.agent-nodes.tab.egress',
  files: 'admin.agent-nodes.tab.files',
}
const VIEW_LABELS: Record<NodesView, string> = {
  nodes: '节点列表',
  package: 'Runner 包',
  audit: '审计日志',
  egress: '出口规则',
  files: '文件浏览',
}

export default function AgentNodesPage() {
  const navigate = useNavigate()
  const { canAction } = usePermissions()
  const canManageNode = canAction('admin.agent-nodes.action.manage-node')
  const canUpgradeNode = canAction('admin.agent-nodes.action.upgrade-node')
  // 视图随 URL（?view=…）走：旧链接重定向/刷新后仍停在原页签
  const [searchParams, setSearchParams] = useSearchParams()
  const rawView = searchParams.get('view') as NodesView | null
  const view: NodesView = rawView && VIEWS.includes(rawView) ? rawView : 'nodes'
  const switchView = (v: string | number) =>
    setSearchParams(v === 'nodes' ? {} : { view: String(v) }, { replace: true })
  const permittedViews = usePermittedView(
    VIEWS,
    (v) => VIEW_PERMISSIONS[v],
    view,
    switchView,
  )
  const [nodes, setNodes] = useState<AgentNode[]>([])
  const [packages, setPackages] = useState<RunnerPackage[]>([])
  const [loading, setLoading] = useState(false)
  const [createOpen, setCreateOpen] = useState(false)
  const [issued, setIssued] = useState<IssuedNode | null>(null)
  const [auditTick, setAuditTick] = useState(0) // 审计日志页签刷新信号（分页语义下面板不轮询）
  const [form] = Form.useForm<{ name: string; labels?: string }>()

  const reload = () => {
    setLoading(true)
    listAgentNodes()
      .then(setNodes)
      .catch((e) => showError(e, '加载节点失败'))
      .finally(() => setLoading(false))
    listRunnerPackages().then(setPackages).catch(() => setPackages([]))
  }

  useEffect(() => {
    if (view !== 'nodes') return // 其余页签各有加载逻辑，不重复轮询
    reload()
    const timer = window.setInterval(reload, 5000) // 在线状态随心跳变化，轻轮询
    return () => window.clearInterval(timer)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [view])

  const onCreate = async () => {
    const v = await form.validateFields()
    try {
      const res = await createAgentNode({ name: v.name, labels: v.labels || undefined })
      setCreateOpen(false)
      form.resetFields()
      // token 仅此一次可见——弹窗展示，关闭后无法再查
      setIssued(res)
      reload()
    } catch (e) {
      showError(e, '创建失败')
    }
  }

  // CAP-121：逐节点按 Go + OS/架构选包；Java、未识别类型或缺包的平台不进入升级流程。
  const outdatedNodes = nodes.filter((n) => {
    const pkg = packageForNode(packages, n)
    return !!(pkg && n.runnerVersion && n.runnerVersion !== pkg.version)
  })
  const upgradableNodes = outdatedNodes.filter((n) => n.status === 'ONLINE')
  const [batchBusy, setBatchBusy] = useState(false)

  // 批量升级：逐个下发现有单节点升级接口，汇总 ACCEPTED/BUSY/失败；force=终止活跃会话后升级
  const doUpgradeAll = async (force: boolean) => {
    setBatchBusy(true)
    try {
      const results = await Promise.all(
        upgradableNodes.map(async (n) => {
          try {
            return await upgradeAgentNode(n.id, force)
          } catch {
            return { status: 'REJECTED' as const, message: '请求失败' }
          }
        }),
      )
      const accepted = results.filter((r) => r.status === 'ACCEPTED').length
      const busy = results.filter((r) => r.status === 'BUSY').length
      const failed = results.length - accepted - busy
      if (failed > 0) message.warning(`已下发 ${accepted} 个升级，${busy} 个忙推迟，${failed} 个失败`)
      else if (busy > 0) message.info(`已下发 ${accepted} 个升级，${busy} 个忙推迟（有活跃会话，可在节点详情页强制升级）`)
      else message.success(`已下发 ${accepted} 个升级`)
      reload()
    } finally {
      setBatchBusy(false)
    }
  }

  // 确认弹窗统一走平台通用的居中 Modal.confirm，不用贴按钮的 Popconfirm
  const onUpgradeAll = () => {
    let force = false
    Modal.confirm({
      centered: true,
      title: `升级全部在线旧 Go 节点（${upgradableNodes.length} 个）？`,
      content: (
        <Space direction="vertical" size={8}>
          <span>将按各节点 OS/架构选择对应托管包；有活跃会话的节点会推迟执行。</span>
          <Checkbox onChange={(e) => { force = e.target.checked }}>
            强制升级（先终止各节点的活跃会话；未推送的工作区改动 runner 会尝试 push）
          </Checkbox>
        </Space>
      ),
      okText: '升级',
      cancelText: '取消',
      onOk: () => doUpgradeAll(force),
    })
  }

  const columns = [
    { title: 'ID', dataIndex: 'id', width: 70 },
    {
      title: '名称',
      dataIndex: 'name',
      width: 200,
      // 名称即详情入口（操作列已去，列表只留观测）
      render: (s: string, r: AgentNode) => (
        <Space size={4}>
          <a onClick={() => navigate(`/admin/agent/nodes/${r.id}`)}>{s}</a>
          {r.isDefault && (
            <Tooltip title="平台默认执行节点：会话/项目未指定节点时调度到此">
              <Tag color="blue">默认</Tag>
            </Tooltip>
          )}
        </Space>
      ),
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 100,
      render: (s: string) => <Tag color={statusColor[s] ?? 'default'}>{s}</Tag>,
    },
    { title: '系统', dataIndex: 'os', width: 180, render: (s?: string) => s || '-' },
    {
      title: '运行身份',
      dataIndex: 'runUser',
      width: 190,
      render: (s: string | undefined, r: AgentNode) => {
        if (!s) return '-'
        const modeLabel =
          r.serviceMode === 'windows-service' ? 'Windows 服务' : r.serviceMode === 'systemd' ? 'systemd' : '进程'
        return (
          <Tooltip title={`${modeLabel}${r.serviceName ? ` · ${r.serviceName}` : ''}（详情页可查看修改执行用户引导）`}>
            <Space size={4}>
              <Typography.Text code style={{ fontSize: 12 }}>{s}</Typography.Text>
              <Tag style={{ marginInlineEnd: 0 }}>{modeLabel}</Tag>
            </Space>
          </Tooltip>
        )
      },
    },
    {
      title: '来源地址',
      dataIndex: 'remoteAddr',
      width: 150,
      render: (s?: string) => (s ? <Typography.Text code>{s}</Typography.Text> : '-'),
    },
    {
      title: 'runner 版本',
      dataIndex: 'runnerVersion',
      width: 280,
      render: (s: string | undefined, r: AgentNode) => {
        if (!s) return '-'
        const target = packageForNode(packages, r)
        const outdated = target && s !== target.version
        const label = r.runnerKind?.toLowerCase() === 'go'
          ? `${s} · Go${r.runnerArch ? `/${r.runnerArch}` : ''}`
          : s
        if (!outdated) return <Tag>{label}</Tag>
        const tip = r.status === 'ONLINE'
          ? `可升级 → ${target.version}`
          : `可升级 → ${target.version}（节点离线，上线后再升级）`
        return (
          <Tooltip title={tip}>
            <Tag color="orange">{label} · 可升级</Tag>
          </Tooltip>
        )
      },
    },
    {
      title: '工作区',
      dataIndex: 'workspaceBytes',
      width: 100,
      render: (n?: number) => fmtBytes(n),
    },
    {
      title: '活跃会话',
      dataIndex: 'activeSessionCount',
      width: 100,
      // 有会话时数字可点进详情页看清单；null = 无会话模块装配（不显示 0 误导）
      render: (n: number | undefined, r: AgentNode) =>
        n == null ? (
          '-'
        ) : n > 0 ? (
          <Button type="link" size="small" style={{ padding: 0 }} onClick={() => navigate(`/admin/agent/nodes/${r.id}`)}>
            {n} 个
          </Button>
        ) : (
          '0'
        ),
    },
    {
      title: '最近心跳',
      dataIndex: 'lastHeartbeatAt',
      width: 170,
      render: (t?: string) => fmtTime(t),
    },
  ]

  return (
    <Card
      style={pageCardStyle}
      styles={{ body: pageCardBodyFlexStyle }}
      title={
        <Space size={12}>
          <span>节点</span>
          <Segmented
            value={view}
            onChange={switchView}
            options={permittedViews.map((v) => ({ label: VIEW_LABELS[v], value: v }))}
          />
        </Space>
      }
      extra={
        // 操作随视图切换：Runner 包/出口规则的操作收在各自面板内，此处只放节点与审计视图操作
        view === 'audit' ? (
          <Button icon={<ReloadOutlined />} onClick={() => setAuditTick((t) => t + 1)}>
            刷新
          </Button>
        ) : (
          view === 'nodes' && (
          <Space>
            {canUpgradeNode && outdatedNodes.length > 0 && (
              <>
                <Tag color="orange">{outdatedNodes.length} 个 Go 节点可升级</Tag>
                <Button
                  icon={<RocketOutlined />}
                  loading={batchBusy}
                  disabled={upgradableNodes.length === 0}
                  onClick={onUpgradeAll}
                >
                  全部升级
                </Button>
              </>
            )}
            <Button icon={<ReloadOutlined />} onClick={reload}>
              刷新
            </Button>
            {canManageNode && (
              <Button type="primary" icon={<PlusOutlined />} onClick={() => setCreateOpen(true)}>
                新建节点
              </Button>
            )}
          </Space>
          )
        )
      }
    >
      {view === 'package' ? (
        <RunnerPackagePanel />
      ) : view === 'egress' ? (
        <EgressRulesPanel />
      ) : view === 'files' ? (
        <NodeFilesPanel />
      ) : view === 'audit' ? (
        <>
          <Typography.Paragraph type="secondary" style={{ marginBottom: 12 }}>
            节点全量交互审计（连接/隧道/指令/代理/上下文/文件中转/规则/包/节点运维）；代理转发逐条记录目标、字节数与耗时。
            默认保留 180 天（devmind.agent.audit-retention-days 可配）。
          </Typography.Paragraph>
          <AuditLogsPanel refreshTick={auditTick} />
        </>
      ) : (
        <>
          <Typography.Paragraph type="secondary" style={{ marginBottom: 12 }}>
            节点 = 运行 devmind-agent-runner-go 的远程机器。服务端不执行会话（零执行，CAP-34），务必注册节点并「设为默认」，未指定节点的会话即自动调度过去；无任何默认节点时创建会话会失败。
          </Typography.Paragraph>
          <FitTable<AgentNode>
            rowKey="id"
            loading={loading}
            columns={columns}
            dataSource={nodes}
            pagination={LIST_PAGINATION}
            locale={{
              emptyText: (
                <Space direction="vertical" size={8} style={{ padding: '24px 0' }}>
                  <Typography.Text type="secondary">
                    {canManageNode
                      ? '还没有 Agent 节点——先「新建节点」拿到 token，再在目标机执行一键安装脚本即可上线。'
                      : '还没有 Agent 节点'}
                  </Typography.Text>
                  {canManageNode && (
                    <div>
                      <Button type="primary" icon={<PlusOutlined />} onClick={() => setCreateOpen(true)}>
                        新建节点
                      </Button>
                    </div>
                  )}
                </Space>
              ),
            }}
          />
        </>
      )}

      <Modal
        title="新建 Agent 节点"
        open={createOpen}
        onCancel={() => setCreateOpen(false)}
        onOk={onCreate}
        okText="创建"
        destroyOnHidden
      >
        <Form form={form} layout="vertical">
          <Form.Item label="名称" name="name" rules={[{ required: true, message: '请输入名称' }]}>
            <Input placeholder="如 zhangsan-win11 / build-win-01" />
          </Form.Item>
          <Form.Item label="标签（逗号分隔，调度预留）" name="labels">
            <Input placeholder="如 windows,office" />
          </Form.Item>
        </Form>
      </Modal>

      <NodeCreatedModal issued={issued} pkgMissing={packages.length === 0} onClose={() => setIssued(null)} />
    </Card>
  )
}
