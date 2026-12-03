// CAP-117 FR-08 适用性编辑抽屉（嵌套在详情抽屉内）：通用/未知/指定三模式 + 实体版本级联明细。
import { useEffect, useState } from 'react'
import {
  Button,
  Drawer,
  message,
  Radio,
  Select,
  Space,
  Typography,
} from 'antd'
import { DeleteOutlined, PlusOutlined } from '@ant-design/icons'
import { listEntities, listVersions, setApplicability } from '../api'
import type { ApplicabilityView, EntityView } from '../types'
import { APP_MODE_LABEL } from '../types'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_NESTED } from '../../../shared/utils/overlay'

interface Row {
  entityId?: number
  versionId?: number | null
  versions: { value: number | null; label: string }[]
}

interface Props {
  revisionId: number | null
  applicability: ApplicabilityView | null
  onClose: () => void
  onSaved: () => void
}

export default function ApplicabilityEditor({ revisionId, applicability, onClose, onSaved }: Props) {
  const open = revisionId != null
  const [mode, setMode] = useState('GENERAL')
  const [rows, setRows] = useState<Row[]>([])
  const [entities, setEntities] = useState<EntityView[]>([])
  const [saving, setSaving] = useState(false)

  useEffect(() => {
    if (!open) return
    setMode(applicability?.mode ?? 'GENERAL')
    setRows((applicability?.items ?? []).map((it) => ({
      entityId: it.entityId,
      versionId: it.versionId ?? null,
      versions: [],
    })))
    listEntities().then(setEntities).catch(() => setEntities([]))
  }, [open, applicability])

  const loadVersionsFor = async (index: number, entityId?: number) => {
    if (!entityId) {
      setRows((rs) => rs.map((r, i) => (i === index ? { ...r, entityId: undefined, versionId: null, versions: [] } : r)))
      return
    }
    try {
      const vs = await listVersions(entityId)
      const options = [
        { value: null as number | null, label: '全版本' },
        ...vs.map((v) => ({ value: v.id as number | null, label: v.versionLabel })),
      ]
      setRows((rs) => rs.map((r, i) => (i === index ? { ...r, entityId, versionId: null, versions: options } : r)))
    } catch (e) {
      showError(e, '加载版本失败')
    }
  }

  const onSave = async () => {
    if (revisionId == null) return
    if (mode === 'SPECIFIED') {
      if (rows.length === 0 || rows.some((r) => r.entityId == null)) {
        message.warning('指定模式需至少一行有效实体')
        return
      }
    }
    setSaving(true)
    try {
      await setApplicability(
        revisionId,
        mode,
        mode === 'SPECIFIED'
          ? rows.map((r) => ({ entityId: r.entityId!, versionId: r.versionId ?? null }))
          : undefined,
      )
      message.success('适用性已保存')
      onSaved()
      onClose()
    } catch (e) {
      showError(e, '保存失败')
    } finally {
      setSaving(false)
    }
  }

  return (
    <Drawer
      title="编辑适用性"
      open={open}
      onClose={onClose}
      width={DRAWER_NESTED}
      destroyOnHidden
      footer={
        <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
          <Button onClick={onClose}>取消</Button>
          <Button type="primary" loading={saving} onClick={onSave}>保存</Button>
        </Space>
      }
    >
      <Typography.Paragraph type="secondary">
        通用 = 不区分实体；未知 = 适用性待补；指定 = 逐条声明适用实体与版本（版本留空 = 该实体全版本）。
      </Typography.Paragraph>
      <Radio.Group
        value={mode}
        onChange={(e) => setMode(e.target.value as string)}
        options={Object.entries(APP_MODE_LABEL).map(([value, label]) => ({ value, label }))}
        optionType="button"
      />
      {mode === 'SPECIFIED' && (
        <Space direction="vertical" size={8} style={{ display: 'flex', marginTop: 16 }}>
          {rows.map((row, i) => (
            <Space key={i}>
              <Select
                showSearch
                optionFilterProp="label"
                placeholder="选择实体"
                style={{ width: 260 }}
                value={row.entityId}
                onChange={(v) => loadVersionsFor(i, v)}
                options={entities.map((e) => ({ value: e.id, label: `${e.name}` }))}
              />
              <Select
                placeholder="版本"
                style={{ width: 160 }}
                value={row.versionId}
                disabled={row.entityId == null}
                onChange={(v) => setRows((rs) => rs.map((r, idx) => (idx === i ? { ...r, versionId: v } : r)))}
                options={row.versions}
              />
              <Button icon={<DeleteOutlined />} onClick={() => setRows((rs) => rs.filter((_, idx) => idx !== i))} />
            </Space>
          ))}
          <Button
            type="dashed"
            icon={<PlusOutlined />}
            onClick={() => setRows((rs) => [...rs, { entityId: undefined, versionId: null, versions: [] }])}
          >
            添加适用项
          </Button>
        </Space>
      )}
    </Drawer>
  )
}
