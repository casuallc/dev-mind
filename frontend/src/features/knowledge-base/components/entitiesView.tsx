// CAP-117 知识库·实体与版本视图：实体列表 + 版本管理抽屉。
import { useCallback, useEffect, useState } from 'react'
import {
  Button,
  Drawer,
  Flex,
  Form,
  Input,
  message,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
} from 'antd'
import {
  DeleteOutlined,
  EditOutlined,
  PlusOutlined,
  ReloadOutlined,
  SearchOutlined,
  TagsOutlined,
} from '@ant-design/icons'
import type { ColumnsType } from 'antd/es/table'
import { usePermissions } from '../../auth/usePermissions'
import {
  createEntity,
  createVersion,
  deleteEntity,
  deleteVersion,
  listEntities,
  listVersions,
  updateEntity,
} from '../api'
import type { EntityInput } from '../api'
import type { EntityView, VersionView } from '../types'
import { ENTITY_TYPE_LABEL } from '../types'
import { fmtTime } from '../../../shared/utils/format'
import FitTable from '../../../shared/components/FitTable'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'
import type { ViewHandle } from './documentsView'

interface EntityFormValues {
  entityType: string
  name: string
  code?: string
  description?: string
}

/** 版本管理抽屉：查看/新增/删除版本。 */
function VersionsDrawer({
  entity,
  canManage,
  onClose,
  onChanged,
}: {
  entity: EntityView | null
  canManage: boolean
  onClose: () => void
  onChanged: () => void
}) {
  const open = entity != null
  const [versions, setVersions] = useState<VersionView[]>([])
  const [form] = Form.useForm<{ versionLabel: string; description?: string }>()

  const load = useCallback(async (id: number) => {
    try {
      setVersions(await listVersions(id))
    } catch (e) {
      showError(e, '加载版本失败')
    }
  }, [])

  useEffect(() => {
    if (entity != null) load(entity.id)
  }, [entity, load])

  const onAdd = async () => {
    if (!entity) return
    const v = await form.validateFields()
    try {
      await createVersion(entity.id, v.versionLabel.trim(), v.description?.trim() || undefined)
      message.success(`版本 ${v.versionLabel.trim()} 已新增`)
      form.resetFields()
      load(entity.id)
      onChanged()
    } catch (e) {
      showError(e, '新增版本失败')
    }
  }

  const onDelete = (v: VersionView) => {
    Modal.confirm({
      centered: true,
      title: `删除版本 ${v.versionLabel}？`,
      content: '删除后引用该版本的适用性条目将失效（存量适用性行不会被自动清理）。',
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '返回',
      onOk: async () => {
        try {
          await deleteVersion(v.id)
          message.success('版本已删除')
          if (entity) load(entity.id)
          onChanged()
        } catch (e) {
          showError(e, '删除失败')
        }
      },
    })
  }

  return (
    <Drawer
      title={entity ? `版本管理 · ${entity.name}` : '版本管理'}
      open={open}
      onClose={onClose}
      width={DRAWER_DEFAULT}
      destroyOnHidden
    >
      {canManage && (
        <Form form={form} layout="vertical">
          <Flex align="flex-start" gap={8}>
            <Form.Item
              name="versionLabel"
              label="版本号"
              rules={[{ required: true, message: '请填写版本号' }]}
              style={{ width: 200 }}
            >
              <Input maxLength={64} placeholder="如 3.9.1" />
            </Form.Item>
            <Form.Item name="description" label="说明" style={{ flex: 1 }}>
              <Input maxLength={512} placeholder="可选" />
            </Form.Item>
            <Form.Item label=" " colon={false}>
              <Button type="primary" icon={<PlusOutlined />} onClick={onAdd}>新增</Button>
            </Form.Item>
          </Flex>
        </Form>
      )}
      <Table
        rowKey="id"
        size="small"
        dataSource={versions}
        pagination={false}
        columns={[
          { title: '版本号', dataIndex: 'versionLabel' },
          { title: '说明', dataIndex: 'description' },
          { title: '创建时间', dataIndex: 'createdAt', width: 170, render: (v) => fmtTime(v) },
          ...(canManage
            ? [{
                title: '操作',
                width: 90,
                render: (_: unknown, v: VersionView) => (
                  <Button danger icon={<DeleteOutlined />} onClick={() => onDelete(v)} />
                ),
              }]
            : []),
        ]}
        locale={{ emptyText: '暂无版本' }}
      />
    </Drawer>
  )
}

/** 实体与版本视图 hook。 */
export function useEntitiesView(active: boolean): ViewHandle {
  const { canAction } = usePermissions()
  const canManage = canAction('admin.knowledge.action.manage-entity')
  const [rows, setRows] = useState<EntityView[]>([])
  const [loading, setLoading] = useState(false)
  const [typeFilter, setTypeFilter] = useState<string>('')
  const [keyword, setKeyword] = useState('')
  const [editEntity, setEditEntity] = useState<EntityView | null>(null)
  const [createOpen, setCreateOpen] = useState(false)
  const [versionEntity, setVersionEntity] = useState<EntityView | null>(null)
  const [form] = Form.useForm<EntityFormValues>()

  const load = useCallback(async (type = typeFilter, kw = keyword) => {
    setLoading(true)
    try {
      setRows(await listEntities(type || undefined, kw || undefined))
    } catch (e) {
      showError(e, '加载实体失败')
    } finally {
      setLoading(false)
    }
  }, [typeFilter, keyword])

  useEffect(() => {
    if (active) load()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [active])

  const reload = () => load()

  const onSave = async () => {
    const v = await form.validateFields()
    const input: EntityInput = {
      entityType: v.entityType,
      name: v.name.trim(),
      code: v.code?.trim() || undefined,
      description: v.description?.trim() || undefined,
    }
    try {
      if (editEntity) {
        await updateEntity(editEntity.id, input)
        message.success('实体已更新')
      } else {
        await createEntity(input)
        message.success('实体已创建')
      }
      setEditEntity(null)
      setCreateOpen(false)
      reload()
    } catch (e) {
      showError(e, editEntity ? '更新失败' : '创建失败')
    }
  }

  const openEdit = (entity: EntityView) => {
    setEditEntity(entity)
    form.setFieldsValue({
      entityType: entity.entityType,
      name: entity.name,
      code: entity.code,
      description: entity.description,
    })
  }

  const onDelete = (entity: EntityView) => {
    Modal.confirm({
      centered: true,
      title: `删除实体「${entity.name}」？`,
      content: '实体下的版本将一并删除；引用该实体版本的适用性条目将失效。',
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '返回',
      onOk: async () => {
        try {
          await deleteEntity(entity.id)
          message.success('实体已删除')
          reload()
        } catch (e) {
          showError(e, '删除失败')
        }
      },
    })
  }

  const columns: ColumnsType<EntityView> = [
    { title: '名称', dataIndex: 'name' },
    {
      title: '类型', dataIndex: 'entityType', width: 90,
      render: (v: string) => <Tag>{ENTITY_TYPE_LABEL[v] ?? v}</Tag>,
    },
    { title: '编码', dataIndex: 'code', width: 130 },
    { title: '版本数', dataIndex: 'versionCount', width: 80 },
    { title: '说明', dataIndex: 'description' },
    { title: '创建时间', dataIndex: 'createdAt', width: 170, render: (v) => fmtTime(v) },
    {
      title: '操作', width: 220,
      render: (_: unknown, r: EntityView) => (
        <Space>
          <Button icon={<TagsOutlined />} onClick={() => setVersionEntity(r)}>版本</Button>
          {canManage && (
            <>
              <Button icon={<EditOutlined />} onClick={() => openEdit(r)} />
              <Button danger icon={<DeleteOutlined />} onClick={() => onDelete(r)} />
            </>
          )}
        </Space>
      ),
    },
  ]

  return {
    extra: (
      <Space wrap>
        <Input
          allowClear
          prefix={<SearchOutlined />}
          placeholder="检索名称/编码"
          style={{ width: 180 }}
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
          onPressEnter={() => load(typeFilter, keyword)}
        />
        <Select
          allowClear
          placeholder="类型"
          style={{ width: 110 }}
          value={typeFilter || undefined}
          onChange={(v) => { setTypeFilter(v ?? ''); load(v ?? '', keyword) }}
          options={Object.entries(ENTITY_TYPE_LABEL).map(([value, label]) => ({ value, label }))}
        />
        <Button icon={<ReloadOutlined />} onClick={reload}>刷新</Button>
        {canManage && (
          <Button type="primary" icon={<PlusOutlined />} onClick={() => { setEditEntity(null); form.resetFields(); setCreateOpen(true) }}>
            新建实体
          </Button>
        )}
      </Space>
    ),
    body: (
      <>
        <Typography.Paragraph type="secondary" style={{ marginBottom: 12 }}>
          知识实体（产品/软件/项目）及其版本字典，文档修订的「适用性」按实体与版本声明。
        </Typography.Paragraph>
        <FitTable
          rowKey="id"
          loading={loading}
          columns={columns}
          dataSource={rows}
          pagination={false}
          locale={{ emptyText: '暂无实体' }}
        />
        <Modal
          title={editEntity ? '编辑实体' : '新建实体'}
          open={createOpen || editEntity != null}
          onCancel={() => { setCreateOpen(false); setEditEntity(null) }}
          onOk={onSave}
          okText="保存"
          cancelText="取消"
          destroyOnHidden
          centered
        >
          <Form form={form} layout="vertical">
            <Form.Item name="entityType" label="类型" rules={[{ required: true, message: '请选择类型' }]}>
              <Select
                disabled={editEntity != null}
                options={Object.entries(ENTITY_TYPE_LABEL).map(([value, label]) => ({ value, label }))}
              />
            </Form.Item>
            <Form.Item name="name" label="名称" rules={[{ required: true, message: '请填写名称' }]}>
              <Input maxLength={128} placeholder="如 Redis / APusic Gateway / 某客户项目" />
            </Form.Item>
            <Form.Item name="code" label="编码">
              <Input maxLength={64} placeholder="可选，如 redis / apusic-gateway" />
            </Form.Item>
            <Form.Item name="description" label="说明">
              <Input.TextArea rows={2} maxLength={512} />
            </Form.Item>
          </Form>
        </Modal>
        <VersionsDrawer
          entity={versionEntity}
          canManage={canManage}
          onClose={() => setVersionEntity(null)}
          onChanged={reload}
        />
      </>
    ),
  }
}
