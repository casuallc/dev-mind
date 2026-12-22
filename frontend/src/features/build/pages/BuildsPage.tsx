// 构建记录页（/builds）：当前项目的构建配置、触发与历史。
// CAP-08 构建中心：配置（执行位置/执行节点/并发）→ 触发构建 → 历史表格 → 日志 Drawer（WS 实时流）。
// CAP-36：AGENT 执行由 runner 节点承接（exec 帧），配置 GitLab 仓库时凭证随帧下发。
// 布局遵循 docs/core/前端内容区布局约定.md：单 Card 默认尺寸，配置/触发表单收进 extra 按钮打开的 Modal。
import { Alert, Button, Card, Drawer, Form, Input, InputNumber, Modal, Select, Space, Tag, Typography, message } from 'antd'
import { useEffect, useRef, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { ReloadOutlined, RocketOutlined, SettingOutlined } from '@ant-design/icons'
import type { ColumnsType } from 'antd/es/table'
import { getBuild, getBuildConfig, getBuildLogs, listBuilds, saveBuildConfig, triggerBuild } from '../api'
import type { BuildConfig, BuildExecutor, BuildRecord, BuildStatus } from '../types'
import { listAgentNodes } from '../../agent/api'
import type { AgentNode } from '../../agent/types'
import { useCurrentProjectId } from '../../../app/useCurrentProject'
import { durationMs, fmtTime } from '../../../shared/utils/format'
import { pageCardStyle, pageCardBodyFlexStyle } from '../../../shared/utils/pageLayout'
import FitTable from '../../../shared/components/FitTable'
import { showError } from '../../../shared/utils/showError'
import LogView from '../../../shared/components/LogView'
import { workItemColumn } from '../../../shared/components/WorkItemCell'
import WorkItemSelect from '../../../shared/components/WorkItemSelect'
import { LIST_PAGINATION } from '../../../shared/utils/table'
import { DRAWER_SCREEN } from '../../../shared/utils/overlay'
import { usePermissions } from '../../auth/usePermissions'
import { useProjectWritable } from '../../../app/useProjectWritable'
import WritableTip from '../../../shared/components/WritableTip'

const STATUS_COLOR: Record<BuildStatus, string> = {
  QUEUED: 'blue',
  RUNNING: 'processing',
  SUCCESS: 'green',
  FAILED: 'red',
}


export default function BuildsPage() {
  const projectId = useCurrentProjectId()
  if (!projectId) return null // ProjectContextGate 已保证非空，这里只为过 TS
  return <BuildCenter id={projectId} />
}

function BuildCenter({ id }: { id: string }) {
  const [searchParams, setSearchParams] = useSearchParams()
  const { canAction } = usePermissions()
  const canTrigger = canAction('project.builds.action.trigger')
  const canManage = canAction('project.builds.action.manage')
  // CAP-62 FR-05：非项目成员只读——触发构建禁用并给引导提示
  const writable = useProjectWritable()
  const [cfg, setCfg] = useState<BuildConfig | null>(null)
  const [nodes, setNodes] = useState<AgentNode[]>([])
  const [builds, setBuilds] = useState<BuildRecord[]>([])
  const [loading, setLoading] = useState(false)
  const [commit, setCommit] = useState('')
  const [branch, setBranch] = useState('')
  const [triggerWorkItemId, setTriggerWorkItemId] = useState<string | undefined>()
  const [triggerExecutor, setTriggerExecutor] = useState<'' | BuildExecutor>('')
  const [saving, setSaving] = useState(false)
  const [building, setBuilding] = useState(false)
  const [logBuild, setLogBuild] = useState<BuildRecord | null>(null)
  const [configOpen, setConfigOpen] = useState(false)
  const [triggerOpen, setTriggerOpen] = useState(false)

  const refresh = () => {
    setLoading(true)
    listBuilds(id)
      .then(setBuilds)
      .catch(() => {})
      .finally(() => setLoading(false))
  }

  useEffect(() => {
    getBuildConfig(id).then(setCfg).catch(() => {})
    listAgentNodes().then(setNodes).catch(() => {})
    refresh()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [id])

  // 深链（需求详情「触发构建」直达）：/builds?trigger=1&workItemId=<wi>&branch=<分支> 预填并开弹窗，读后清参数
  useEffect(() => {
    if (searchParams.get('trigger') !== '1') return
    const wi = searchParams.get('workItemId')
    const br = searchParams.get('branch')
    if (wi) setTriggerWorkItemId(wi)
    if (br) setBranch(br)
    if (canTrigger) setTriggerOpen(true)
    setSearchParams({}, { replace: true })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [searchParams])

  // 深链（需求详情关联记录直达）：/builds?id=<构建id> 直接开日志抽屉，读后清参数
  useEffect(() => {
    const bid = Number(searchParams.get('id'))
    if (!bid) return
    setSearchParams({}, { replace: true })
    getBuild(bid).then(setLogBuild).catch(() => message.warning(`构建 #${bid} 不存在或已删除`))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [searchParams])

  const onlineNodes = nodes.filter((n) => n.status === 'ONLINE')
  const nodeOptions = (list: AgentNode[]) =>
    list.map((n) => ({ value: String(n.id), label: `${n.name}${n.isDefault ? ' · 平台默认' : ''}` }))

  const onSave = async () => {
    if (!cfg) return
    setSaving(true)
    try {
      const saved = await saveBuildConfig(id, {
        executor: cfg.executor,
        agentNodeId: cfg.agentNodeId,
        concurrencyLimit: cfg.concurrencyLimit,
        outputDir: cfg.outputDir?.trim() || null,
      })
      setCfg(saved)
      setConfigOpen(false)
      message.success('构建配置已保存')
    } catch (e) {
      showError(e)
    } finally {
      setSaving(false)
    }
  }

  const onTrigger = async () => {
    setBuilding(true)
    try {
      const b = await triggerBuild(id, {
        commit: commit || undefined,
        branch: branch || undefined,
        executor: triggerExecutor || undefined,
        agentNodeId: triggerExecutor === 'AGENT' ? cfg?.agentNodeId ?? undefined : undefined,
        workItemId: triggerWorkItemId,
      })
      message.success(`构建 #${b.id} 已触发（${b.executor}）`)
      setCommit('')
      setBranch('')
      setTriggerWorkItemId(undefined)
      setTriggerOpen(false)
      refresh()
    } catch (e) {
      showError(e)
    } finally {
      setBuilding(false)
    }
  }

  const columns: ColumnsType<BuildRecord> = [
    {
      title: 'ID', dataIndex: 'id', width: 70,
      render: (v: number) => `#${v}`,
    },
    {
      title: '状态', dataIndex: 'status', width: 100,
      render: (v: BuildStatus) => <Tag color={STATUS_COLOR[v]}>{v}</Tag>,
    },
    {
      title: '分支 / 提交', key: 'ref', width: 220,
      render: (_, r) => (
        <Space size={4}>
          {r.branch && <Tag>{r.branch}</Tag>}
          {r.commit ? <Typography.Text code>{r.commit.slice(0, 10)}</Typography.Text> : <span>-</span>}
        </Space>
      ),
    },
    workItemColumn<BuildRecord>(id),
    {
      title: '执行位置', dataIndex: 'executor', width: 100,
      render: (v: BuildExecutor) => <Tag color={v === 'AGENT' ? 'purple' : 'default'}>{v}</Tag>,
    },
    {
      title: '产物', dataIndex: 'artifactRef', width: 200,
      render: (v: string | null) => (v ? <Typography.Text copyable code>{v}</Typography.Text> : <span>-</span>),
    },
    {
      title: '创建时间', dataIndex: 'createdAt', width: 160,
      render: (v: string) => fmtTime(v),
    },
    {
      title: '耗时', key: 'dur', width: 100,
      render: (_, r) => durationMs(r.startedAt, r.finishedAt),
    },
    {
      title: '', key: 'act', width: 80,
      render: (_, r) => <Button size="small" onClick={() => setLogBuild(r)}>日志</Button>,
    },
  ]

  return (
    <Card
      style={pageCardStyle}
      styles={{ body: pageCardBodyFlexStyle }}
      title="构建记录"
      extra={
        <Space>
          <Button icon={<ReloadOutlined />} onClick={refresh}>刷新</Button>
          {canManage && (
            <Button icon={<SettingOutlined />} onClick={() => setConfigOpen(true)}>构建配置</Button>
          )}
          {canTrigger && (
            <WritableTip writable={writable}>
              <Button type="primary" icon={<RocketOutlined />} disabled={!writable} onClick={() => setTriggerOpen(true)}>触发构建</Button>
            </WritableTip>
          )}
        </Space>
      }
    >
      <Typography.Paragraph type="secondary" style={{ marginBottom: 12 }}>
        当前项目的构建历史：触发一次构建并查看状态与日志，执行位置/并发等在「构建配置」中调整。
      </Typography.Paragraph>
      <FitTable<BuildRecord>
        rowKey="id"
        loading={loading}
        dataSource={builds}
        columns={columns}
        pagination={LIST_PAGINATION}
        locale={{
          emptyText: (
            <Space direction="vertical" size={8} style={{ padding: '24px 0' }}>
              <Typography.Text type="secondary">
                {canTrigger
                  ? '还没有构建记录——点「触发构建」发起第一次构建，执行位置先到「构建配置」里确认。'
                  : '还没有构建记录。'}
              </Typography.Text>
              {canTrigger && (
                <div>
                  <WritableTip writable={writable}>
                    <Button type="primary" icon={<RocketOutlined />} disabled={!writable} onClick={() => setTriggerOpen(true)}>
                      触发构建
                    </Button>
                  </WritableTip>
                </div>
              )}
            </Space>
          ),
        }}
      />

      <Modal
        title="构建配置"
        open={configOpen}
        onCancel={() => setConfigOpen(false)}
        onOk={onSave}
        okText="保存配置"
        confirmLoading={saving}
        width={560}
      >
        {cfg && (
          <Form layout="vertical" initialValues={{ executor: cfg.executor, concurrencyLimit: cfg.concurrencyLimit }}>
            <Form.Item label="执行位置" extra="AGENT = 下发 runner 节点执行（exec 帧），节点在线且支持 exec 才会被选中">
              <Select<BuildExecutor>
                value={cfg.executor}
                onChange={(v) => setCfg({ ...cfg, executor: v })}
                options={[
                  { value: 'LOCAL', label: '本机' },
                  { value: 'AGENT', label: 'Agent 节点' },
                ]}
              />
            </Form.Item>
            <Form.Item label="执行节点">
              <Select<string>
                placeholder={onlineNodes.length ? '留空 = 默认路由（项目默认 → 平台默认）' : '无在线节点'}
                value={cfg.agentNodeId ?? undefined}
                disabled={cfg.executor !== 'AGENT'}
                allowClear
                onChange={(v) => setCfg({ ...cfg, agentNodeId: v ?? null })}
                options={nodeOptions(onlineNodes)}
              />
            </Form.Item>
            <Form.Item label="并发上限">
              <InputNumber min={1} max={10} value={cfg.concurrencyLimit} onChange={(v) => setCfg({ ...cfg, concurrencyLimit: v ?? 1 })} />
            </Form.Item>
            <Form.Item
              label="验证产物目录"
              extra="CAP-73 开发中验证：构建脚本把产物组装成与验证环境补丁目录同构的完整部署物树（相对工作区根，须 gitignore），如 build/verify-out；前端项目直接填 dist。空 = 验证链不可用"
            >
              <Input
                placeholder="如 build/verify-out 或 dist"
                value={cfg.outputDir ?? ''}
                onChange={(e) => setCfg({ ...cfg, outputDir: e.target.value })}
              />
            </Form.Item>
          </Form>
        )}
      </Modal>

      <Modal
        title="触发构建"
        open={triggerOpen}
        onCancel={() => setTriggerOpen(false)}
        onOk={onTrigger}
        okText="触发构建"
        confirmLoading={building}
        width={520}
      >
        <Space direction="vertical" style={{ width: '100%' }} size={12}>
          <Input placeholder="分支（留空=当前分支）" value={branch} onChange={(e) => setBranch(e.target.value)} />
          <Input placeholder="commit（留空=当前 HEAD）" value={commit} onChange={(e) => setCommit(e.target.value)} />
          <WorkItemSelect projectId={id} value={triggerWorkItemId} onChange={(v) => setTriggerWorkItemId(v)} />
          <Select<'' | BuildExecutor>
            style={{ width: '100%' }}
            value={triggerExecutor}
            onChange={setTriggerExecutor}
            options={[
              { value: '', label: '执行位置：继承配置' },
              { value: 'LOCAL', label: '执行位置：本机' },
              { value: 'AGENT', label: '执行位置：Agent 节点' },
            ]}
          />
        </Space>
      </Modal>

      <LogDrawer build={logBuild} onClose={() => setLogBuild(null)} />
    </Card>
  )
}

// ---------------- 日志 Drawer（WS 实时流，查看能力走 shared LogView） ----------------

function LogDrawer({ build, onClose }: { build: BuildRecord | null; onClose: () => void }) {
  const [text, setText] = useState('')
  const [connected, setConnected] = useState(false)
  // 标题状态/产物随构建结束刷新（本地态，不换 build 引用——避免 [build] 效应重跑清空日志/重连 WS）
  const [latest, setLatest] = useState<BuildRecord | null>(build)
  const wsRef = useRef<WebSocket | null>(null)

  useEffect(() => {
    if (!build) {
      setText('')
      setConnected(false)
      setLatest(null)
      return
    }
    setText('')
    setConnected(false)
    setLatest(build)
    getBuildLogs(build.id)
      .then(setText)
      .catch(() => setText(''))

    // RUNNING/QUEUED 实时流
    if (build.status === 'QUEUED' || build.status === 'RUNNING') {
      const proto = location.protocol === 'https:' ? 'wss' : 'ws'
      const ws = new WebSocket(`${proto}://${location.host}/ws/builds/${build.id}/logs`)
      wsRef.current = ws
      ws.onopen = () => setConnected(true)
      ws.onmessage = (msg) => {
        try {
          const f = JSON.parse(msg.data)
          if (f.type === 'snapshot') {
            setText(f.logs ?? '')
          } else if (f.type === 'log') {
            setText((t) => (t ? `${t}\n${f.line}` : f.line))
          } else if (f.type === 'done') {
            setConnected(false)
            // 终态落定：刷新标题状态/产物（抽屉保持打开，用户可能正读日志）
            getBuild(build.id).then(setLatest).catch(() => {})
            ws.close()
          }
        } catch {
          /* 忽略坏帧 */
        }
      }
      ws.onclose = () => setConnected(false)
      return () => ws.close()
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [build])

  // 构建可能中途结束，周期性刷新标题状态/产物——只更新展示，不关抽屉（用户可能正读日志）
  useEffect(() => {
    if (!build) return
    const timer = setInterval(() => {
      getBuild(build.id)
        .then((b) => setLatest((cur) => (JSON.stringify(b) !== JSON.stringify(cur) ? b : cur)))
        .catch(() => {})
    }, 5000)
    return () => clearInterval(timer)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [build])

  const shown = latest ?? build

  return (
    <Drawer
      title={
        shown ? (
          <Space>
            <span>构建 #{shown.id} 日志</span>
            <Tag color={STATUS_COLOR[shown.status]}>{shown.status}</Tag>
            {connected && <Tag color="cyan">实时</Tag>}
            {shown.artifactRef && <Tag color="gold">产物: {shown.artifactRef}</Tag>}
          </Space>
        ) : '构建日志'
      }
      width={DRAWER_SCREEN}
      open={!!build}
      onClose={onClose}
    >
      {shown?.errorSummary && (
        <Alert type="error" showIcon style={{ marginBottom: 12 }} message={shown.errorSummary} />
      )}
      {/* key 保证切换构建时搜索/滚动状态重置 */}
      {build && <LogView key={build.id} text={text} downloadName={`build-${build.id}`} />}
    </Drawer>
  )
}
