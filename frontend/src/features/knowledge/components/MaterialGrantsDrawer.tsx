// CAP-119 资料授权独立抽屉：从资料列表/授权管理视图直达，不再嵌在资料详情抽屉里。
// 授权在来源策略与项目可见性基础上追加主体读写权限；维护人与 ADMIN 恒可管理。
import { useCallback, useEffect, useState } from 'react'
import {
  Button,
  Drawer,
  Empty,
  Form,
  Input,
  Modal,
  Select,
  Table,
  Typography,
  message,
} from 'antd'
import type { ColumnsType } from 'antd/es/table'
import { addMaterialGrant, listMaterialGrants, removeMaterialGrant } from '../api'
import type { MaterialGrant } from '../types'
import { MATERIAL_PERMISSION_OPTIONS, MATERIAL_SUBJECT_TYPE_OPTIONS } from '../types'
import { fmtTime } from '../../../shared/utils/format'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'
import { usePermissions } from '../../auth/usePermissions'

interface Props {
  materialId: string | null
  /** 列表行已带标题，传入避免重复拉详情 */
  materialTitle?: string
  open: boolean
  onClose: () => void
}

export default function MaterialGrantsDrawer({ materialId, materialTitle, open, onClose }: Props) {
  const { canAction } = usePermissions()
  const canManageGrant = canAction('admin.knowledge.action.manage-grant')

  const [grants, setGrants] = useState<MaterialGrant[]>([])
  const [grantsLoading, setGrantsLoading] = useState(false)
  const [grantForm] = Form.useForm<{ subjectType: string; subjectId: string; permission: string }>()
  const [granting, setGranting] = useState(false)

  const loadGrants = useCallback(() => {
    if (!materialId) return
    setGrantsLoading(true)
    listMaterialGrants(materialId)
      .then(setGrants)
      .catch((e) => showError(e, '加载资料授权失败'))
      .finally(() => setGrantsLoading(false))
  }, [materialId])

  useEffect(() => {
    if (!open) {
      setGrants([])
      grantForm.resetFields()
      return
    }
    if (materialId && canManageGrant) loadGrants()
  }, [open, materialId, canManageGrant, loadGrants, grantForm])

  const onAddGrant = async () => {
    if (!materialId) return
    let v: { subjectType: string; subjectId: string; permission: string }
    try {
      v = await grantForm.validateFields()
    } catch {
      return
    }
    setGranting(true)
    try {
      await addMaterialGrant(materialId, v)
      message.success('已授权')
      grantForm.resetFields()
      loadGrants()
    } catch (e) {
      showError(e, '授权失败')
    } finally {
      setGranting(false)
    }
  }

  const onRemoveGrant = (grant: MaterialGrant) => {
    Modal.confirm({
      title: '撤销授权？',
      content: `${grant.subjectType} ${grant.subjectId} 的 ${grant.permission} 权限将立即失效。`,
      onOk: () =>
        removeMaterialGrant(grant.materialId, grant.id)
          .then(() => {
            message.success('已撤销')
            loadGrants()
          })
          .catch((e) => showError(e, '撤销授权失败')),
    })
  }

  const grantColumns: ColumnsType<MaterialGrant> = [
    { title: '主体类型', dataIndex: 'subjectType', width: 100 },
    { title: '主体 ID', dataIndex: 'subjectId' },
    { title: '权限', dataIndex: 'permission', width: 100 },
    { title: '授权人', dataIndex: 'grantedBy', width: 140 },
    { title: '时间', dataIndex: 'createdAt', width: 170, render: (v: string) => fmtTime(v) },
    {
      title: '操作',
      key: 'op',
      width: 90,
      render: (_, g) => (
        <Button danger type="link" style={{ padding: 0 }} onClick={() => onRemoveGrant(g)}>
          撤销
        </Button>
      ),
    },
  ]

  return (
    <Drawer
      title={materialTitle ? `资料授权：${materialTitle}` : '资料授权'}
      width={DRAWER_DEFAULT}
      open={open}
      onClose={onClose}
      destroyOnHidden
    >
      <Typography.Paragraph type="secondary">
        资料授权在来源策略与项目可见性基础上追加主体读写权限；维护人与 ADMIN 恒可管理。
      </Typography.Paragraph>
      {canManageGrant && (
        <Form
          form={grantForm}
          layout="inline"
          style={{ marginBottom: 12 }}
          initialValues={{ subjectType: 'USER', permission: 'READ' }}
        >
          <Form.Item name="subjectType" label="主体">
            <Select style={{ width: 110 }} options={MATERIAL_SUBJECT_TYPE_OPTIONS} />
          </Form.Item>
          <Form.Item
            name="subjectId"
            label="主体 ID"
            rules={[{ required: true, message: '填写主体 ID' }]}
          >
            <Input placeholder="用户/角色/部门/项目 ID" style={{ width: 220 }} />
          </Form.Item>
          <Form.Item name="permission" label="权限">
            <Select style={{ width: 110 }} options={MATERIAL_PERMISSION_OPTIONS} />
          </Form.Item>
          <Form.Item>
            <Button type="primary" loading={granting} onClick={onAddGrant}>
              授权
            </Button>
          </Form.Item>
        </Form>
      )}
      {canManageGrant ? (
        <Table<MaterialGrant>
          rowKey="id"
          size="small"
          pagination={false}
          loading={grantsLoading}
          columns={grantColumns}
          dataSource={grants}
          locale={{ emptyText: <Empty description="暂无独立授权（维护人/ADMIN 可直接访问）" /> }}
        />
      ) : (
        <Empty description="无权管理资料授权（仅维护人/授权管理人或管理员）" />
      )}
    </Drawer>
  )
}
