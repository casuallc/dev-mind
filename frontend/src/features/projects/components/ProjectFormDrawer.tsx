// CAP-02 统一的新建/编辑项目表单：后台项目列表与项目设置页共用。
// CAP-23：仓库来源支持 本地路径 / 从 Git 克隆（GitLab/GitHub，异步克隆到服务端工作区）。
import { useEffect, useState } from 'react'
import { Button, Drawer, Form, Input, InputNumber, Radio, Select, Space, Switch, message } from 'antd'
import { createProject, listRepos, updateProject } from '../api'
import type { Project, ProjectInput } from '../types'
import { useGitIntegrations } from '../hooks/useGitIntegrations'
import CloneAuthHint from './CloneAuthHint'
import { listAgentNodes } from '../../agent/api'
import type { AgentNode } from '../../agent/types'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'
import WritableTip from '../../../shared/components/WritableTip'

const STATUS_OPTIONS = [
  { value: 'ACTIVE', label: 'ACTIVE' },
  { value: 'ARCHIVED', label: 'ARCHIVED' },
]

interface Props {
  open: boolean
  /** null 表示新建 */
  project: Project | null
  onCancel: () => void
  onSaved: () => void
}

export default function ProjectFormDrawer({ open, project, onCancel, onSaved }: Props) {
  const [form] = Form.useForm<ProjectInput>()
  const [saving, setSaving] = useState(false)
  // CAP-62 FR-05：编辑时非项目成员只读（writable 缺省 = 不判定不误锁）；新建不受限
  const writable = !project || project.writable !== false
  const sourceType = Form.useWatch('sourceType', form) ?? 'LOCAL'
  const remoteUrl = Form.useWatch('remoteUrl', form)
  const integrationId = Form.useWatch('integrationId', form)
  const { options: integrationOptions, integrations } = useGitIntegrations()
  const [agentNodes, setAgentNodes] = useState<AgentNode[]>([])

  useEffect(() => {
    if (!open) return
    listAgentNodes()
      .then(setAgentNodes)
      .catch(() => setAgentNodes([]))
  }, [open])
  // 编辑存量项目时禁用来源切换（sourceType 创建后不可变，避免目录语义混乱）
  const editing = project != null
  // CAP-41：WORKLOG 项目仅名称/标签/描述可改——path/状态/执行节点均为系统管理（亲和红线）
  const worklog = project?.kind === 'WORKLOG'

  useEffect(() => {
    if (!open) return
    form.setFieldsValue(
      project
        ? { ...project, sourceType: project.sourceType ?? 'LOCAL', integrationId: undefined }
        : {
            name: '',
            sourceType: 'LOCAL',
            path: '',
            remoteUrl: '',
            integrationId: undefined,
            defaultBranch: 'master',
            tags: [],
            description: '',
            status: 'ACTIVE',
            apiDocSource: '',
            autoRegressionOnDeploy: false,
            autoBuildOnWiDone: false,
            autoDeployTestOnBuild: false,
            autoDoneWiOnDev: false,
            verifyInDevEnabled: false,
          },
    )
  }, [open, project, form])

  // 编辑 CLONE 项目时回显主库的远端地址/集成实例（ProjectView 不含 remoteUrl，需从主库记录取）；
  // 后端对 null 字段一律"保持不变"，回显后原样保存无副作用
  useEffect(() => {
    if (!open || project?.sourceType !== 'CLONE') return
    let cancelled = false
    listRepos(project.id)
      .then((repos) => {
        if (cancelled) return
        const primary = repos.find((r) => r.primary) ?? repos[0]
        if (primary) {
          form.setFieldsValue({
            remoteUrl: primary.remoteUrl ?? '',
            integrationId: primary.integrationId ?? undefined,
          })
        }
      })
      .catch(() => undefined)
    return () => {
      cancelled = true
    }
  }, [open, project, form])

  const onSave = async (values: ProjectInput) => {
    setSaving(true)
    try {
      // CLONE 模式不带 path（服务端计算）；LOCAL 不带克隆字段
      const payload: ProjectInput = {
        ...(values.sourceType === 'CLONE'
          ? {
              ...values,
              path: undefined,
              // 编辑时已回显当前地址；清空 = 保持不变（后端 null 不动）
              remoteUrl: values.remoteUrl || undefined,
            }
          : { ...values, remoteUrl: undefined, integrationId: undefined }),
        // allowClear 清除后是 undefined（JSON 会丢弃，后端视为"保持"），显式空串才能清除默认节点
        agentNodeId: values.agentNodeId ?? '',
      }
      if (project) {
        // CAP-41：WORKLOG 项目只提交可编辑字段（path/status/agentNodeId 由系统锁定，后端守卫）
        await updateProject(project.id, worklog
          ? { name: values.name, tags: values.tags ?? [], description: values.description }
          : payload)
        message.success('已更新')
      } else {
        await createProject(payload)
        message.success(
          payload.sourceType === 'CLONE' ? '已创建，后台开始克隆（进度见项目设置-仓库）' : '已创建',
        )
      }
      onSaved()
    } catch (e) {
      showError(e, '保存失败')
    } finally {
      setSaving(false)
    }
  }

  return (
    <Drawer
      title={project ? '编辑项目' : '新建项目'}
      open={open}
      onClose={onCancel}
      width={DRAWER_DEFAULT}
      destroyOnHidden
      footer={
        <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
          <Button onClick={onCancel}>取消</Button>
          <WritableTip writable={writable}>
            <Button type="primary" loading={saving} disabled={!writable} onClick={() => form.submit()}>
              保存
            </Button>
          </WritableTip>
        </Space>
      }
    >
      <Form form={form} layout="vertical" onFinish={onSave}>
        <Form.Item label="名称" name="name" rules={[{ required: true, message: '请输入名称' }]}>
          <Input placeholder="如 在线商城后端" />
        </Form.Item>
        {!worklog && (
        <>
        <Form.Item
          label="仓库来源"
          name="sourceType"
          extra={editing ? '仓库来源创建后不可变更' : '克隆模式：服务端从 GitLab/GitHub 拉取到工作区（按项目分目录）'}
        >
          <Radio.Group disabled={editing} optionType="button" buttonStyle="solid">
            <Radio.Button value="LOCAL">本地路径</Radio.Button>
            <Radio.Button value="CLONE">从 Git 克隆</Radio.Button>
          </Radio.Group>
        </Form.Item>
        {sourceType === 'CLONE' ? (
          <>
            <Form.Item
              label="远端仓库地址"
              name="remoteUrl"
              rules={[{ required: !editing, message: '请输入 http/https 仓库地址' }]}
              extra={
                editing
                  ? '已回显当前地址；修改后请到 项目设置-仓库 触发重新克隆'
                  : '仅支持 http/https（PAT 注入认证），不支持 ssh'
              }
            >
              <Input placeholder="https://gitlab.example.com/group/my-repo.git" />
            </Form.Item>
            <Form.Item
              label="集成实例（认证）"
              name="integrationId"
              extra="私有仓库选择对应 GitLab/GitHub 实例（PAT 克隆）；公开仓库可不选 = 匿名克隆"
            >
              <Select
                allowClear
                placeholder="不选 = 公开仓库匿名克隆"
                options={integrationOptions}
              />
            </Form.Item>
            <CloneAuthHint remoteUrl={remoteUrl} integrationId={integrationId} integrations={integrations} />
          </>
        ) : (
          <Form.Item
            label="本地仓库路径"
            name="path"
            rules={[{ required: true, message: '请输入本地 git 仓库绝对路径' }]}
            extra="必须是本地 git 仓库（含 .git），如 D:/code/my-repo"
          >
            <Input placeholder="D:/code/my-repo" />
          </Form.Item>
        )}
        <Form.Item
          label="默认分支"
          name="defaultBranch"
          extra={sourceType === 'CLONE' ? '留空则克隆成功后自动探测远端默认分支' : undefined}
        >
          <Input placeholder="master / main" />
        </Form.Item>
        </>
        )}
        <Form.Item label="标签" name="tags" extra="如 java/spring/frontend，供项目私有 Skill 自动命中">
          <Select mode="tags" placeholder="输入后回车添加" open={false} suffixIcon={null} />
        </Form.Item>
        <Form.Item label="描述" name="description">
          <Input.TextArea rows={2} placeholder="项目职责、目标（可选）" />
        </Form.Item>
        {!worklog && (
        <>
        <Form.Item label="状态" name="status">
          <Select options={STATUS_OPTIONS} />
        </Form.Item>
        <Form.Item label="API 文档源" name="apiDocSource" extra="OpenAPI 文件路径，供测试套件生成（可选）">
          <Input placeholder="如 docs/openapi.yaml" />
        </Form.Item>
        <Form.Item
          label="WI 完成后自动构建"
          name="autoBuildOnWiDone"
          valuePropName="checked"
          extra="CAP-72：工作单元翻 DONE 后自动触发构建（需已配构建步骤）；生产部署与发版永远人工"
        >
          <Switch />
        </Form.Item>
        <Form.Item
          label="构建成功后自动部署测试环境"
          name="autoDeployTestOnBuild"
          valuePropName="checked"
          extra="CAP-72：构建成功且有产物时自动部署到 TEST 环境（需已配 TEST 环境与部署步骤）"
        >
          <Switch />
        </Form.Item>
        <Form.Item
          label="部署成功后自动回归"
          name="autoRegressionOnDeploy"
          valuePropName="checked"
          extra="CAP-10 FR-05：部署单成功后自动对该项目全部套件跑一次回归"
        >
          <Switch />
        </Form.Item>
        <Form.Item
          label="开发成功后自动完成工作单元"
          name="autoDoneWiOnDev"
          valuePropName="checked"
          extra="CAP-100：需求开发会话成功退出后，自动把该需求「进行中」的工作单元置为 DONE（配合「WI 完成后自动构建」时同需求只构建一次）；验收仍归人"
        >
          <Switch />
        </Form.Item>
        <Form.Item
          label="需求开发中验证"
          name="verifyInDevEnabled"
          valuePropName="checked"
          extra="CAP-73：开启后需求可绑定验证环境，AI 在开发会话 commit 后可自主触发「推送→增量构建→补丁更新→冒烟」；还需环境配补丁目录 + 构建配置产物目录"
        >
          <Switch />
        </Form.Item>
        <Form.Item
          label="验证日配额"
          name="verifyDailyQuota"
          extra="CAP-73：该项目每日已受理验证次数上限（防 AI 刷重试），0 = 不限"
        >
          <InputNumber min={0} max={10000} style={{ width: '100%' }} placeholder="默认 20" />
        </Form.Item>
        <Form.Item
          label="默认执行节点"
          name="agentNodeId"
          extra="新建会话未选节点时默认在该节点执行；留空 = 跟随平台默认节点，皆无则创建会话失败。远程节点需在 runner 配置本项目路径映射（CAP-21）"
        >
          <Select
            allowClear
            placeholder="跟随平台默认"
            options={agentNodes
              .filter((n) => n.status !== 'DISABLED')
              .map((n) => ({
                value: String(n.id),
                label: `${n.name}（${n.status === 'ONLINE' ? '在线' : '离线'}${n.os ? ` · ${n.os}` : ''}）`,
              }))}
            notFoundContent="暂无节点（后台 → Agent 节点 注册）"
          />
        </Form.Item>
        </>
        )}
      </Form>
    </Drawer>
  )
}
