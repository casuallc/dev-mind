// CAP-119 FR-05 知识草稿编辑器：标题/结论/适用性摘要 + 双维分类（主分类）+ 原文证据 + 结构化适用性。
// 创建走 POST /items；编辑既有草稿走 PUT /item-revisions/{id}/draft（已提交/已发布修订不可改写）。
import { useEffect, useState } from 'react'
import {
  Button,
  Checkbox,
  Drawer,
  Empty,
  Form,
  Input,
  Select,
  Space,
  Typography,
  message,
} from 'antd'
import {
  createItem,
  getClassifications,
  saveItemDraft,
  searchMaterialRevisions,
} from '../api'
import {
  DIMENSION_OPTIONS,
  LOCATOR_TYPE_OPTIONS,
  OPERATOR_OPTIONS,
  type Classifications,
  type ItemDraftRequest,
  type ItemRevisionView,
} from '../types'
import { showError } from '../../../shared/utils/showError'
import { DRAWER_SCREEN } from '../../../shared/utils/overlay'

interface EvidenceForm {
  materialRevisionId: string
  locatorType: string
  locator: string
  quote?: string
}

interface ApplicabilityForm {
  dimension: string
  operator: string
  value?: string
  startValue?: string
  endValue?: string
  unit?: string
  confirmed?: boolean
}

interface FormValues {
  title: string
  conclusion: string
  applicabilitySummary?: string
  businessDomains?: string[]
  primaryBusinessDomain?: string
  contentTypes?: string[]
  primaryContentType?: string
  evidence?: EvidenceForm[]
  applicability?: ApplicabilityForm[]
  upstreamAnalysisRunId?: string
}

interface Props {
  open: boolean
  /** 编辑既有草稿时传入；为空表示新建 */
  revision?: ItemRevisionView | null
  onClose: () => void
  onSaved?: (detail: ItemRevisionView | null) => void
}

export default function ItemEditorDrawer({ open, revision, onClose, onSaved }: Props) {
  const [form] = Form.useForm<FormValues>()
  const [classifications, setClassifications] = useState<Classifications>({
    businessDomains: [],
    contentTypes: [],
  })
  const [revisionOptions, setRevisionOptions] = useState<{ value: string; label: string }[]>([])
  const [searching, setSearching] = useState(false)
  const [saving, setSaving] = useState(false)

  const businessDomains = Form.useWatch('businessDomains', form) ?? []
  const contentTypes = Form.useWatch('contentTypes', form) ?? []

  useEffect(() => {
    if (!open) return
    getClassifications()
      .then(setClassifications)
      .catch((e) => showError(e, '加载分类字典失败'))
    if (revision) {
      const ev = revision.evidence.map((e) => ({
        value: e.materialRevisionId,
        label: `资料修订 ${e.materialRevisionId}`,
      }))
      setRevisionOptions(ev)
      form.setFieldsValue({
        title: revision.title,
        conclusion: revision.conclusion,
        applicabilitySummary: revision.applicabilitySummary ?? undefined,
        // FR-15：AI 建议（SUGGESTED）不预填为人工确认值，只在保存时原样回传建议
        businessDomains: revision.businessDomains
          .filter((d) => d.valueSource === 'CONFIRMED')
          .map((d) => d.code),
        primaryBusinessDomain: revision.primaryBusinessDomain ?? undefined,
        contentTypes: revision.contentTypes
          .filter((c) => c.valueSource === 'CONFIRMED')
          .map((c) => c.code),
        primaryContentType: revision.primaryContentType ?? undefined,
        evidence: revision.evidence.map((e) => ({
          materialRevisionId: e.materialRevisionId,
          locatorType: e.locatorType,
          locator: e.locator,
          quote: e.quote ?? undefined,
        })),
        applicability: revision.applicability.map((a) => ({
          dimension: a.dimension,
          operator: a.operator,
          value: a.value ?? undefined,
          startValue: a.startValue ?? undefined,
          endValue: a.endValue ?? undefined,
          unit: a.unit ?? undefined,
          confirmed: a.confirmed,
        })),
        upstreamAnalysisRunId: revision.upstreamAnalysisRunId ?? undefined,
      })
    } else {
      form.resetFields()
      setRevisionOptions([])
    }
  }, [open, revision, form])

  const searchRevisions = (keyword: string) => {
    if (!keyword.trim()) return
    setSearching(true)
    searchMaterialRevisions(keyword)
      .then((list) => {
        const opts = list.map((r) => ({
          value: r.revisionId,
          label: `${r.title}${r.materialTitle ? ` · ${r.materialTitle}` : ''}（${r.revisionId}）`,
        }))
        setRevisionOptions((prev) => {
          const seen = new Set(opts.map((o) => o.value))
          return [...opts, ...prev.filter((p) => !seen.has(p.value))]
        })
      })
      .catch((e) => showError(e, '检索资料修订失败'))
      .finally(() => setSearching(false))
  }

  const save = async () => {
    let v: FormValues
    try {
      v = await form.validateFields()
    } catch {
      return
    }
    const body: ItemDraftRequest = {
      title: v.title.trim(),
      conclusion: v.conclusion ?? '',
      applicabilitySummary: v.applicabilitySummary,
      businessDomains: v.businessDomains ?? [],
      primaryBusinessDomain: v.primaryBusinessDomain,
      contentTypes: v.contentTypes ?? [],
      primaryContentType: v.primaryContentType,
      evidence: (v.evidence ?? []).map((e) => ({
        materialRevisionId: e.materialRevisionId,
        locatorType: e.locatorType,
        locator: e.locator,
        quote: e.quote,
      })),
      applicability: (v.applicability ?? []).map((a) => ({
        dimension: a.dimension,
        operator: a.operator,
        value: a.value,
        startValue: a.startValue,
        endValue: a.endValue,
        unit: a.unit,
        confirmed: a.confirmed,
      })),
      upstreamAnalysisRunId: v.upstreamAnalysisRunId,
      suggestedBusinessDomains: revision?.businessDomains
        .filter((d) => d.valueSource === 'SUGGESTED')
        .map((d) => d.code),
      suggestedContentTypes: revision?.contentTypes
        .filter((c) => c.valueSource === 'SUGGESTED')
        .map((c) => c.code),
      upstreamInputRevisionIds: revision?.upstreamInputRevisionIds?.length
        ? revision.upstreamInputRevisionIds
        : undefined,
      needsVerification: revision?.needsVerification ? true : undefined,
    }
    setSaving(true)
    try {
      if (revision) {
        const saved = await saveItemDraft(revision.id, body)
        message.success('草稿已保存')
        onSaved?.(saved)
      } else {
        const detail = await createItem(body)
        const created = detail.revisions.find((r) => r.revisionNo === detail.item.latestRevisionNo) ?? null
        message.success(
          created?.needsVerification
            ? '草稿已创建：缺原文证据，标记待核实（不可直接发布）'
            : '草稿已创建',
        )
        onSaved?.(created)
      }
      onClose()
    } catch (e) {
      showError(e, '保存草稿失败')
    } finally {
      setSaving(false)
    }
  }

  return (
    <Drawer
      title={revision ? `编辑草稿（第 ${revision.revisionNo} 版）` : '新建知识草稿'}
      width={DRAWER_SCREEN}
      open={open}
      destroyOnHidden
      onClose={onClose}
      footer={
        <Space style={{ display: 'flex', justifyContent: 'flex-end' }}>
          <Button onClick={onClose} disabled={saving}>
            取消
          </Button>
          <Button type="primary" loading={saving} onClick={save}>
            保存草稿
          </Button>
        </Space>
      }
    >
      <Typography.Paragraph type="secondary">
        知识条目必须绑定原文证据（资料修订 + 定位 + 引文）才能发布；无证据的草稿标记「待核实」。
        操作指南/参数配置/故障案例类条目须确认适用版本（RANGE/EQ 的 VERSION 维度）。
      </Typography.Paragraph>
      <Form form={form} layout="vertical">
        <Form.Item
          name="title"
          label="条目标题"
          rules={[{ required: true, message: '请填写条目标题' }, { max: 500 }]}
        >
          <Input placeholder="如：Runner 升级后需重启服务" />
        </Form.Item>
        <Form.Item
          name="conclusion"
          label="结构化结论"
          rules={[{ required: true, message: '请填写结论' }]}
          extra="可复核、可执行的知识结论；引用原文时把原文放进证据引文。"
        >
          <Input.TextArea rows={5} placeholder="结论正文" />
        </Form.Item>
        <Form.Item name="applicabilitySummary" label="适用性摘要">
          <Input.TextArea rows={2} placeholder="一句话说明适用范围（可选，结构化适用性填在下方）" />
        </Form.Item>

        <div style={{ display: 'flex', gap: 12 }}>
          <Form.Item name="businessDomains" label="业务领域" style={{ flex: 1 }}>
            <Select
              mode="multiple"
              allowClear
              options={classifications.businessDomains.map((c) => ({ value: c.code, label: `${c.name}（${c.code}）` }))}
            />
          </Form.Item>
          <Form.Item name="primaryBusinessDomain" label="主业务领域" style={{ flex: 1 }}>
            <Select
              allowClear
              placeholder="发布必填"
              options={businessDomains.map((c) => ({ value: c, label: c }))}
            />
          </Form.Item>
        </div>
        <div style={{ display: 'flex', gap: 12 }}>
          <Form.Item name="contentTypes" label="知识内容类型" style={{ flex: 1 }}>
            <Select
              mode="multiple"
              allowClear
              options={classifications.contentTypes.map((c) => ({ value: c.code, label: `${c.name}（${c.code}）` }))}
            />
          </Form.Item>
          <Form.Item name="primaryContentType" label="主内容类型" style={{ flex: 1 }}>
            <Select
              allowClear
              placeholder="发布必填"
              options={contentTypes.map((c) => ({ value: c, label: c }))}
            />
          </Form.Item>
        </div>

        <Typography.Title level={5}>原文证据</Typography.Title>
        <Typography.Paragraph type="secondary" style={{ marginTop: -8 }}>
          证据必须指向当前账号可读的资料修订；发布时会再次校验资料权限。
        </Typography.Paragraph>
        <Form.List name="evidence">
          {(fields, { add, remove }) => (
            <>
              {fields.map((field) => (
                <div
                  key={field.key}
                  style={{ border: '1px solid #f0f0f0', borderRadius: 6, padding: 12, marginBottom: 12 }}
                >
                  <Form.Item
                    name={[field.name, 'materialRevisionId']}
                    label="资料修订"
                    rules={[{ required: true, message: '选择资料修订（输入标题关键字检索）' }]}
                  >
                    <Select
                      showSearch
                      filterOption={false}
                      loading={searching}
                      onSearch={searchRevisions}
                      options={revisionOptions}
                      placeholder="输入标题关键字检索可读资料修订"
                      notFoundContent={<Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="输入关键字检索" />}
                    />
                  </Form.Item>
                  <div style={{ display: 'flex', gap: 12 }}>
                    <Form.Item
                      name={[field.name, 'locatorType']}
                      label="定位类型"
                      rules={[{ required: true, message: '选择定位类型' }]}
                      style={{ width: 140 }}
                    >
                      <Select options={LOCATOR_TYPE_OPTIONS} />
                    </Form.Item>
                    <Form.Item
                      name={[field.name, 'locator']}
                      label="定位值"
                      rules={[{ required: true, message: '填写定位值' }]}
                      extra="章节 ref / 页码 / 单元格坐标 / 行号"
                      style={{ flex: 1 }}
                    >
                      <Input placeholder="如 sec-3 / p.12 / B4 / L20" />
                    </Form.Item>
                  </div>
                  <Form.Item name={[field.name, 'quote']} label="证据引文" style={{ marginBottom: 8 }}>
                    <Input.TextArea rows={2} placeholder="粘贴原文片段（可选，建议保留）" />
                  </Form.Item>
                  <Button size="small" danger onClick={() => remove(field.name)}>
                    删除该证据
                  </Button>
                </div>
              ))}
              <Button block onClick={() => add({ locatorType: 'SECTION' })}>
                添加原文证据
              </Button>
            </>
          )}
        </Form.List>

        <Typography.Title level={5} style={{ marginTop: 24 }}>
          结构化适用性
        </Typography.Title>
        <Form.List name="applicability">
          {(fields, { add, remove }) => (
            <>
              {fields.map((field) => (
                <Space key={field.key} align="start" size={8} style={{ display: 'flex', marginBottom: 8 }}>
                  <Form.Item
                    name={[field.name, 'dimension']}
                    rules={[{ required: true, message: '维度' }]}
                    style={{ width: 150 }}
                  >
                    <Select placeholder="维度" options={DIMENSION_OPTIONS} />
                  </Form.Item>
                  <Form.Item
                    name={[field.name, 'operator']}
                    rules={[{ required: true, message: '操作符' }]}
                    style={{ width: 170 }}
                  >
                    <Select placeholder="操作符" options={OPERATOR_OPTIONS} />
                  </Form.Item>
                  <Form.Item name={[field.name, 'value']} style={{ width: 180 }}>
                    <Input placeholder="取值（EQ/IN）" />
                  </Form.Item>
                  <Form.Item name={[field.name, 'startValue']} style={{ width: 120 }}>
                    <Input placeholder="起始（RANGE）" />
                  </Form.Item>
                  <Form.Item name={[field.name, 'endValue']} style={{ width: 120 }}>
                    <Input placeholder="结束（RANGE）" />
                  </Form.Item>
                  <Form.Item name={[field.name, 'unit']} style={{ width: 80 }}>
                    <Input placeholder="单位" />
                  </Form.Item>
                  <Form.Item name={[field.name, 'confirmed']} valuePropName="checked" style={{ marginTop: 4 }}>
                    <Checkbox>已确认</Checkbox>
                  </Form.Item>
                  <Button size="small" danger onClick={() => remove(field.name)}>
                    删
                  </Button>
                </Space>
              ))}
              <Button block onClick={() => add({ operator: 'EQ', confirmed: true })}>
                添加适用性
              </Button>
            </>
          )}
        </Form.List>

        <Form.Item name="upstreamAnalysisRunId" label="上游分析运行 ID" extra="M2 起由分析任务带入，手工草稿可留空。" style={{ marginTop: 16 }}>
          <Input placeholder="可选" />
        </Form.Item>
      </Form>
    </Drawer>
  )
}
