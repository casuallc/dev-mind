// 需求列表卡：来源 Segmented（全部/Jira/自建）+ 文本搜索 + 服务端分页表格；状态默认「未完结」（OPEN=排除已完成/已取消，可切全部或单状态），点行进详情。
// 来源字段（externalKey/externalUrl/remoteStatus）由列表接口直接带出，不再旁路反查 external_links。
// 布局遵循 docs/core/前端内容区布局约定.md：Card 默认尺寸、title 内 Segmented、操作收 extra、表格默认密度。
import { useCallback, useEffect, useState } from 'react'
import { Button, Card, Input, Modal, Segmented, Select, Space, Tag, Tooltip, Typography, message } from 'antd'
import type { ColumnsType } from 'antd/es/table'
import { PlusOutlined, ReloadOutlined } from '@ant-design/icons'
import { useNavigate } from 'react-router-dom'
import { listRequirements, isUnfinishedWorkItemsConflict, updateRequirementStatus } from '../api'
import type { Requirement, RequirementSource, RequirementType } from '../types'
import RequirementFormDrawer from './RequirementFormDrawer'
import { fmtDuration, fmtTime } from '../../../shared/utils/format'
import { pageCardBodyFlexStyle, pageCardStyle } from '../../../shared/utils/pageLayout'
import FitTable from '../../../shared/components/FitTable'
import { showError } from '../../../shared/utils/showError'
import { usePermissions } from '../../auth/usePermissions'
import { useProjectWritable } from '../../../app/useProjectWritable'
import WritableTip from '../../../shared/components/WritableTip'
import {
  ALL_STATUSES,
  ALL_TYPES,
  STATUS_LABEL,
  TYPE_LABEL,
  priorityColor,
  requirementStatusColor,
  requirementTypeColor,
} from './requirementMeta'

type SourceView = 'ALL' | RequirementSource

export default function RequirementListCard({ projectId }: { projectId: string }) {
  const navigate = useNavigate()
  const { canAction } = usePermissions()
  const canCreate = canAction('project.requirements.action.create')
  const canManage = canAction('project.requirements.action.manage')
  // CAP-62 FR-05：非项目成员只读——新建入口保留但禁用并给引导提示
  const writable = useProjectWritable()
  const [items, setItems] = useState<Requirement[]>([])
  const [total, setTotal] = useState(0)
  const [loading, setLoading] = useState(false)
  const [sourceView, setSourceView] = useState<SourceView>('ALL')
  const [keyword, setKeyword] = useState('')
  const [statusFilter, setStatusFilter] = useState<string>('OPEN')
  const [typeFilter, setTypeFilter] = useState<string>('')
  const [page, setPage] = useState(0)
  const [size, setSize] = useState(20)
  // 服务端排序：undefined = 默认 seq 倒序（新建在前）；点「更新」列头切 updatedAt 升降序
  const [sort, setSort] = useState<{ by: 'updatedAt'; dir: 'asc' | 'desc' } | undefined>()
  const [createOpen, setCreateOpen] = useState(false)

  const load = useCallback(async (
    p: number, s: number, source: string, kw: string, status: string, type: string,
    so: { by: 'updatedAt'; dir: 'asc' | 'desc' } | undefined,
  ) => {
    setLoading(true)
    try {
      const data = await listRequirements(projectId, {
        status, type, source, keyword: kw, page: p, size: s,
        sortBy: so?.by, sortDir: so?.dir,
      })
      setItems(data.items)
      setTotal(data.total)
    } catch (e) {
      showError(e, '加载需求失败')
    } finally {
      setLoading(false)
    }
  }, [projectId])

  useEffect(() => {
    load(page, size, sourceView, keyword, statusFilter, typeFilter, sort)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [load, page, size, sourceView, keyword, statusFilter, typeFilter, sort])

  const reload = () => load(page, size, sourceView, keyword, statusFilter, typeFilter, sort)

  // 伪需求/无需工作单元的条目行内直接翻 DONE（不经工作单元 rollup 路径）
  const confirmDirectDone = (r: Requirement) => {
    Modal.confirm({
      centered: true,
      title: '直接完成需求？',
      content: `「${r.code} ${r.title}」将不经过工作单元直接标记为 DONE，适用于伪需求/无需开发处理的条目。`,
      okText: '直接完成',
      cancelText: '返回',
      onOk: async () => {
        try {
          await updateRequirementStatus(projectId, r.id, 'DONE')
          message.success(`${r.code} → DONE`)
          reload()
        } catch (e) {
          // 存在未完结工作单元被后端拦下（409）→ 二次确认强制完成
          if (isUnfinishedWorkItemsConflict(e)) {
            Modal.confirm({
              centered: true,
              title: '仍有工作单元未完结',
              content: `「${r.code} ${r.title}」下还有工作单元未完结。强制完成后，若工作单元再次活跃，需求会被自动顶回进行中。`,
              okText: '强制完成',
              okButtonProps: { danger: true },
              cancelText: '返回',
              onOk: async () => {
                try {
                  await updateRequirementStatus(projectId, r.id, 'DONE', true)
                  message.success(`${r.code} → DONE（强制）`)
                  reload()
                } catch (e2) {
                  showError(e2)
                }
              },
            })
            return
          }
          showError(e)
        }
      },
    })
  }

  // 来源相关列仅「全部」「Jira」视图显示（自建没有这些字段）
  const jiraColumns: ColumnsType<Requirement> = sourceView === 'LOCAL' ? [] : [
    {
      title: 'Jira Key',
      dataIndex: 'externalKey',
      width: 110,
      render: (k: string | undefined, r) => k ? (
        <Tag
          color="blue"
          style={{ fontSize: 11, lineHeight: '16px', marginInlineEnd: 0, cursor: r.externalUrl ? 'pointer' : 'default' }}
          onClick={(e) => {
            e.stopPropagation()
            if (r.externalUrl) window.open(r.externalUrl, '_blank')
          }}
        >
          {k}
        </Tag>
      ) : '-',
    },
    {
      title: '优先级',
      dataIndex: 'priority',
      width: 90,
      render: (p: string | undefined) => p ? <Tag color={priorityColor(p)}>{p}</Tag> : '-',
    },
    {
      title: '经办人',
      dataIndex: 'assignee',
      width: 100,
      ellipsis: true,
      render: (a: string | undefined) => a ?? '-',
    },
    {
      title: 'Jira 状态',
      dataIndex: 'remoteStatus',
      width: 110,
      render: (s: string | undefined) => s ? (
        <Tooltip title="Jira 远端状态，随同步刷新">
          <Tag style={{ fontSize: 11, lineHeight: '16px', marginInlineEnd: 0 }}>{s}</Tag>
        </Tooltip>
      ) : '-',
    },
    {
      title: 'Jira 工时',
      dataIndex: 'spentSeconds',
      width: 110,
      render: (_: number | undefined, r) => (
        <Tooltip title="已用 / 预估（Jira time tracking，随同步刷新）">
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {fmtDuration(r.spentSeconds)} / {fmtDuration(r.estimatedSeconds)}
          </Typography.Text>
        </Tooltip>
      ),
    },
  ]

  const columns: ColumnsType<Requirement> = [
    {
      title: '编号',
      dataIndex: 'code',
      width: 100,
      render: (c: string) => <Typography.Text code style={{ fontSize: 12 }}>{c}</Typography.Text>,
    },
    {
      title: '标题',
      dataIndex: 'title',
      ellipsis: true,
      render: (t: string) => (
        <Typography.Text style={{ fontSize: 13 }} ellipsis={{ tooltip: t }}>{t}</Typography.Text>
      ),
    },
    {
      title: '类型',
      dataIndex: 'type',
      width: 90,
      render: (t: RequirementType | undefined) => (
        <Tag color={requirementTypeColor(t ?? 'FEATURE')}>{TYPE_LABEL[t ?? 'FEATURE']}</Tag>
      ),
    },
    ...jiraColumns,
    {
      title: 'AI 耗时',
      dataIndex: 'agentSeconds',
      width: 90,
      render: (s: number | undefined) => (
        <Tooltip title="需求下所有 agent 会话时长汇总（活跃会话算到当前）">
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {fmtDuration(s)}
          </Typography.Text>
        </Tooltip>
      ),
    },
    {
      title: '状态',
      dataIndex: 'status',
      width: 110,
      render: (s: Requirement['status']) => <Tag color={requirementStatusColor(s)}>{STATUS_LABEL[s]}</Tag>,
    },
    {
      title: '更新',
      dataIndex: 'updatedAt',
      width: 150,
      sorter: true, // 服务端排序（分页在服务端，不能本地排）
      sortOrder: sort ? (sort.dir === 'asc' ? 'ascend' : 'descend') : null,
      render: (t: string) => (
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          {fmtTime(t)}
        </Typography.Text>
      ),
    },
    ...(canManage ? [{
      title: '操作',
      key: 'actions',
      width: 60,
      render: (_: unknown, r: Requirement) =>
        r.status === 'DONE' || r.status === 'CANCELLED' ? null : (
          <Button
            type="link"
            size="small"
            style={{ padding: 0 }}
            onClick={(e) => {
              e.stopPropagation()
              confirmDirectDone(r)
            }}
          >
            完成
          </Button>
        ),
    } satisfies ColumnsType<Requirement>[number]] : []),
  ]

  return (
    <>
      <Card
        style={pageCardStyle}
        styles={{ body: pageCardBodyFlexStyle }}
        title={
          <Space size={12}>
            <span>需求</span>
            <Segmented<SourceView>
              value={sourceView}
              onChange={(v) => { setSourceView(v); setPage(0) }}
              options={[
                { value: 'ALL', label: '全部' },
                { value: 'JIRA', label: 'Jira 同步' },
                { value: 'LOCAL', label: '自建' },
              ]}
            />
          </Space>
        }
        extra={
          <Space wrap>
            <Input.Search
              allowClear
              placeholder="搜索标题 / Jira Key"
              style={{ width: 200 }}
              onSearch={(v) => { setKeyword(v.trim()); setPage(0) }}
            />
            <Select
              style={{ minWidth: 110 }}
              value={statusFilter}
              onChange={(v) => { setStatusFilter(v); setPage(0) }}
              options={[
                { value: 'OPEN', label: '未完结' },
                { value: 'ALL', label: '全部状态' },
                ...ALL_STATUSES.map((s) => ({ value: s, label: STATUS_LABEL[s] })),
              ]}
            />
            <Select
              allowClear
              placeholder="类型（默认全部）"
              style={{ minWidth: 130 }}
              value={typeFilter || undefined}
              onChange={(v) => { setTypeFilter(v ?? ''); setPage(0) }}
              options={ALL_TYPES.map((t) => ({ value: t, label: TYPE_LABEL[t] }))}
            />
            <Button icon={<ReloadOutlined />} onClick={reload}>
              刷新
            </Button>
            {canCreate && (
              <WritableTip writable={writable}>
                <Button type="primary" icon={<PlusOutlined />} disabled={!writable} onClick={() => setCreateOpen(true)}>
                  新建需求
                </Button>
              </WritableTip>
            )}
          </Space>
        }
      >
        <Typography.Paragraph type="secondary" style={{ marginBottom: 12 }}>
          需求 = 研发主线的顶层条目：可来自 Jira 同步或本地自建，点行进详情管理设计与工作单元。
        </Typography.Paragraph>
        {/* FitTable：表头吸顶、分页条常驻，只表体滚动（整页不出现纵向滚动条） */}
        <FitTable
          rowKey="id"
          loading={loading}
          columns={columns}
          dataSource={items}
          onRow={(r) => ({
            onClick: () => navigate(`/projects/${projectId}/requirements/${r.id}`),
            style: { cursor: 'pointer' },
          })}
          onChange={(_pg, _filters, sorter) => {
            // 分页仍走 pagination.onChange；这里只接管排序（取消排序回退默认 seq 倒序）
            const so = Array.isArray(sorter) ? sorter[0] : sorter
            if (so?.column?.dataIndex !== 'updatedAt') return
            setPage(0)
            setSort(so.order ? { by: 'updatedAt', dir: so.order === 'ascend' ? 'asc' : 'desc' } : undefined)
          }}
          pagination={{
            current: page + 1,
            pageSize: size,
            total,
            showSizeChanger: true,
            showTotal: (t) => `共 ${t} 条`,
            onChange: (p, s) => {
              setPage(s !== size ? 0 : p - 1)
              setSize(s)
            },
          }}
          locale={{ emptyText: canCreate ? '暂无需求，点击「新建需求」开始一条研发主线' : '暂无需求' }}
        />
      </Card>

      <RequirementFormDrawer
        projectId={projectId}
        editing={null}
        open={createOpen}
        onClose={() => setCreateOpen(false)}
        onSaved={() => reload()}
      />
    </>
  )
}
