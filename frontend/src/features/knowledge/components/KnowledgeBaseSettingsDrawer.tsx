// CAP-86 v3 库设置抽屉：名称 / 描述 / 状态 + 危险区删除（CAP-116 起去向量化，无向量端点配置）。
// 设置已从库详情页移出，统一从库列表「设置」打开；保存与删除均居中 Modal.confirm。
import { useEffect, useState } from 'react'
import { Button, Divider, Drawer, Form, Input, message, Modal, Select, Space, Typography } from 'antd'
import { DeleteOutlined } from '@ant-design/icons'
import { deleteBase, updateBase } from '../api'
import type { KnowledgeBase, KnowledgeBaseInput } from '../types'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_DEFAULT } from '../../../shared/utils/overlay'
import { usePermissions } from '../../auth/usePermissions'

export default function KnowledgeBaseSettingsDrawer({
  open,
  base,
  onClose,
  onSaved,
  onDeleted,
}: {
  open: boolean
  base: KnowledgeBase | null
  onClose: () => void
  onSaved: (base: KnowledgeBase) => void
  onDeleted: (base: KnowledgeBase) => void
}) {
  const [form] = Form.useForm<KnowledgeBaseInput>()
  const [current, setCurrent] = useState<KnowledgeBase | null>(base)
  const [saving, setSaving] = useState(false)
  const [deleting, setDeleting] = useState(false)
  const { canAction } = usePermissions()
  const canEditBase = canAction('admin.knowledge.action.edit-base')
  const canDeleteBase = canAction('admin.knowledge.action.delete-base')

  useEffect(() => {
    if (!open) return
    setCurrent(base)
    form.resetFields()
    if (base) {
      form.setFieldsValue({
        name: base.name,
        description: base.description ?? undefined,
        status: base.status,
      })
    }
  }, [open, base, form])

  const onSave = async () => {
    if (!current) return
    const values = await form.validateFields()
    const archiving = values.status === 'archived' && current.status !== 'archived'
    Modal.confirm({
      centered: true,
      title: `保存知识库「${current.name}」的设置？`,
      content: archiving
        ? '状态将改为「归档停用」：该库会退出检索，已入库文档保留。'
        : '保存后立即生效。',
      okText: '保存',
      cancelText: '取消',
      onOk: async () => {
        setSaving(true)
        try {
          const updated = await updateBase(current.id, values)
          message.success('已更新')
          onSaved(updated)
          onClose()
        } catch (e) {
          showError(e, '保存失败')
        } finally {
          setSaving(false)
        }
      },
    })
  }

  const onDelete = () => {
    if (!current) return
    Modal.confirm({
      centered: true,
      title: `删除知识库「${current.name}」？`,
      content:
        current.entryCount > 0
          ? `库内还有 ${current.entryCount} 个文档，确认后将连同条目与索引一并删除，无法恢复。`
          : '删除后无法恢复。',
      okText: '删除',
      okButtonProps: { danger: true },
      cancelText: '取消',
      onOk: async () => {
        setDeleting(true)
        try {
          await deleteBase(current.id, current.entryCount > 0)
          message.success('已删除')
          onDeleted(current)
        } catch (e) {
          showError(e, '删除失败')
        } finally {
          setDeleting(false)
        }
      },
    })
  }

  return (
    <>
      <Drawer
        title={current ? '编辑知识库' : '知识库设置'}
        open={open}
        onClose={onClose}
        width={DRAWER_DEFAULT}
        destroyOnHidden
        footer={
          <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
            <Button onClick={onClose}>取消</Button>
            {canEditBase && (
              <Button type="primary" loading={saving} onClick={onSave} disabled={!current}>
                保存
              </Button>
            )}
          </Space>
        }
      >
        {!current ? (
          <Typography.Text type="secondary">加载中…</Typography.Text>
        ) : (
          <>
            <Form form={form} layout="vertical">
              <Form.Item name="name" label="名称" rules={[{ required: true, message: '请填写名称' }]}>
                <Input placeholder="如 在线商城后端经验库" />
              </Form.Item>
              <Form.Item name="description" label="描述">
                <Input.TextArea rows={2} placeholder="库的用途、覆盖范围（可选）" />
              </Form.Item>
              <Form.Item name="status" label="状态">
                <Select
                  options={[
                    { value: 'active', label: '启用' },
                    { value: 'archived', label: '归档停用（退出检索）' },
                  ]}
                />
              </Form.Item>
            </Form>

            {canDeleteBase && (
              <>
                <Divider style={{ margin: '8px 0 16px' }} />
                <Typography.Text type="danger" strong>
                  危险区
                </Typography.Text>
                <div style={{ marginTop: 8 }}>
                  <Space wrap>
                    <Typography.Text type="secondary">
                      删除知识库会连同 {current.entryCount} 个文档与索引一并移除，无法恢复。
                    </Typography.Text>
                    <Button danger icon={<DeleteOutlined />} loading={deleting} onClick={onDelete}>
                      删除知识库
                    </Button>
                  </Space>
                </div>
              </>
            )}
          </>
        )}
      </Drawer>
    </>
  )
}
