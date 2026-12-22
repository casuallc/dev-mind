// CAP-62 项目成员卡（FR-02 前端）：成员列表 + 添加/移除 + 负责人转让 + 可见性切换。
// 管理权限 = 平台 ADMIN 或项目 OWNER；非管理者只读（灰按钮 Tooltip 需套 span）。
// 确认弹窗用静态 Modal.confirm（项目未挂 antd App 上下文）。
import { useCallback, useEffect, useRef, useState } from 'react'
import { Button, Card, Modal, Segmented, Select, Space, Table, Tag, Tooltip, Typography, message } from 'antd'
import { PlusOutlined, ReloadOutlined } from '@ant-design/icons'
import type { ColumnsType } from 'antd/es/table'
import { noWrapColumns } from '../../../shared/components/FitTable'
import { getUserSnapshot, isAdmin } from '../../auth/authStore'
import { lookupUsers } from '../../auth/api'
import type { UserLookup } from '../../auth/types'
import { addMember, listMembers, removeMember, transferOwner, updateVisibility } from '../api'
import type { Project, ProjectMember } from '../types'
import { fmtTime } from '../../../shared/utils/format'

const errMsg = (e: unknown) => (e instanceof Error ? e.message : '操作失败')

export default function ProjectMembersCard({ project, onProjectReload }: {
  project: Project
  onProjectReload: () => void
}) {
  const [members, setMembers] = useState<ProjectMember[]>([])
  const [loading, setLoading] = useState(false)
  const me = getUserSnapshot()?.username
  const myRole = members.find((m) => m.username === me)?.role
  const canManage = isAdmin() || myRole === 'OWNER'
  const visibility = project.visibility === 'PRIVATE' ? 'PRIVATE' : 'PUBLIC'

  const load = useCallback(() => {
    setLoading(true)
    listMembers(project.id)
      .then(setMembers)
      .catch(() => setMembers([]))
      .finally(() => setLoading(false))
  }, [project.id])
  useEffect(load, [load])

  // ---- 添加成员 ----
  const [addOpen, setAddOpen] = useState(false)
  const [candidates, setCandidates] = useState<UserLookup[]>([])
  const [selected, setSelected] = useState<string>()
  const [searching, setSearching] = useState(false)
  const [adding, setAdding] = useState(false)
  const searchTimer = useRef<ReturnType<typeof setTimeout> | null>(null)

  const searchUsers = useCallback((kw: string) => {
    if (searchTimer.current) clearTimeout(searchTimer.current)
    searchTimer.current = setTimeout(() => {
      setSearching(true)
      lookupUsers(kw.trim())
        .then(setCandidates)
        .catch(() => setCandidates([]))
        .finally(() => setSearching(false))
    }, 300)
  }, [])

  const openAdd = () => {
    setSelected(undefined)
    setAddOpen(true)
    searchUsers('')
  }

  const submitAdd = () => {
    if (!selected) return
    setAdding(true)
    addMember(project.id, selected)
      .then(() => {
        message.success('已添加成员')
        setAddOpen(false)
        load()
      })
      .catch((e) => message.error(errMsg(e)))
      .finally(() => setAdding(false))
  }

  // ---- 移除 / 转让 / 可见性 ----
  const doRemove = (m: ProjectMember) => {
    Modal.confirm({
      title: `移除成员 ${m.displayName || m.username}？`,
      content: '移除后该用户在私有项目下立即失去访问，在公开项目下失去写权限。',
      onOk: () =>
        removeMember(project.id, m.username)
          .then(() => {
            message.success('已移除')
            load()
          })
          .catch((e) => message.error(errMsg(e))),
    })
  }

  const doTransfer = (m: ProjectMember) => {
    Modal.confirm({
      title: `把负责人转让给 ${m.displayName || m.username}？`,
      content: '转让后你将降级为普通成员，仅新负责人与平台 ADMIN 可管理成员与可见性。',
      onOk: () =>
        transferOwner(project.id, m.username)
          .then(() => {
            message.success('负责人已转让')
            load()
            onProjectReload()
          })
          .catch((e) => message.error(errMsg(e))),
    })
  }

  const switchVisibility = (next: string | number) => {
    if (next === visibility) return
    Modal.confirm({
      title: next === 'PRIVATE' ? '切换为私有项目？' : '切换为公开项目？',
      content:
        next === 'PRIVATE'
          ? '私有项目仅成员可见可写，非成员将立即失去访问。'
          : '公开项目所有登录用户可读，仅成员可写。',
      onOk: () =>
        updateVisibility(project.id, String(next))
          .then(() => {
            message.success('可见性已更新')
            onProjectReload()
          })
          .catch((e) => message.error(errMsg(e))),
    })
  }

  const memberNames = new Set(members.map((m) => m.username))
  const options = candidates
    .filter((u) => !memberNames.has(u.username))
    .map((u) => ({
      value: u.username,
      label: u.displayName ? `${u.displayName}（${u.username}）` : u.username,
    }))

  const columns: ColumnsType<ProjectMember> = [
    {
      title: '成员',
      dataIndex: 'username',
      render: (username: string, m) => (
        <Space size={6}>
          <Typography.Text strong={m.role === 'OWNER'}>{m.displayName || username}</Typography.Text>
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>{username}</Typography.Text>
        </Space>
      ),
    },
    {
      title: '角色',
      dataIndex: 'role',
      width: 90,
      render: (role: string) =>
        role === 'OWNER' ? <Tag color="gold">负责人</Tag> : <Tag>成员</Tag>,
    },
    { title: '加入时间', dataIndex: 'createdAt', width: 160, render: (t?: string) => fmtTime(t) || '-' },
    { title: '添加人', dataIndex: 'createdBy', width: 110, render: (v?: string) => v || '-' },
    {
      title: '操作',
      key: 'actions',
      width: 170,
      render: (_, m) => {
        if (m.role === 'OWNER') return <Typography.Text type="secondary">-</Typography.Text>
        const btns = (
          <Space size={4}>
            <Button size="small" disabled={!canManage} onClick={() => doTransfer(m)}>转让负责人</Button>
            <Button size="small" danger disabled={!canManage} onClick={() => doRemove(m)}>移除</Button>
          </Space>
        )
        return canManage ? btns : <Tooltip title="仅项目负责人或平台 ADMIN 可管理成员"><span>{btns}</span></Tooltip>
      },
    },
  ]

  return (
    <Card
      size="small"
      title={`成员（${members.length}）`}
      extra={
        <Space size={8}>
          {canManage ? (
            <Segmented
              size="small"
              value={visibility}
              onChange={switchVisibility}
              options={[
                { label: '公开', value: 'PUBLIC' },
                { label: '私有', value: 'PRIVATE' },
              ]}
            />
          ) : (
            <Tag color={visibility === 'PRIVATE' ? 'orange' : 'green'}>
              {visibility === 'PRIVATE' ? '私有' : '公开'}
            </Tag>
          )}
          <Button size="small" icon={<ReloadOutlined />} onClick={load}>刷新</Button>
          <Tooltip title={canManage ? '' : '仅项目负责人或平台 ADMIN 可添加成员'}>
            <span>
              <Button size="small" type="primary" icon={<PlusOutlined />} disabled={!canManage} onClick={openAdd}>
                添加成员
              </Button>
            </span>
          </Tooltip>
        </Space>
      }
    >
      <Table
        rowKey="username"
        size="small"
        loading={loading}
        columns={noWrapColumns(columns)}
        dataSource={members}
        pagination={false}
        locale={{ emptyText: '暂无成员' }}
      />
      <Modal
        title="添加成员"
        open={addOpen}
        onOk={submitAdd}
        onCancel={() => setAddOpen(false)}
        okText="添加"
        cancelText="取消"
        okButtonProps={{ disabled: !selected, loading: adding }}
        destroyOnHidden
      >
        <Select
          style={{ width: '100%' }}
          showSearch
          filterOption={false}
          placeholder="输入用户名或姓名检索"
          value={selected}
          options={options}
          loading={searching}
          onSearch={searchUsers}
          onChange={(v) => setSelected(v)}
          notFoundContent={searching ? '检索中…' : '无匹配用户'}
        />
      </Modal>
    </Card>
  )
}
