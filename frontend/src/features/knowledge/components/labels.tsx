// CAP-119 视图共用标签渲染：分类 / 敏感级 / 解析状态 / 条目状态 / 主分类推导。
import { Space, Tag, Tooltip, Typography } from 'antd'
import type { ClassificationSelection } from '../types'
import {
  ITEM_STATUS_COLOR,
  ITEM_STATUS_LABEL,
  PARSE_STATUS_COLOR,
  PARSE_STATUS_LABEL,
  SENSITIVITY_COLOR,
  SENSITIVITY_LABEL,
} from '../types'

export function ClassificationTags({
  values,
  empty = '待确认',
}: {
  values: ClassificationSelection[] | null | undefined
  empty?: string
}) {
  if (!values || values.length === 0) {
    return <Typography.Text type="secondary">{empty}</Typography.Text>
  }
  return (
    <Space size={[4, 4]} wrap>
      {values.map((v) => (
        <Tag key={`${v.code}-${v.valueSource}`} color={v.primary ? 'blue' : undefined} bordered={v.primary}>
          {v.code}
        </Tag>
      ))}
    </Space>
  )
}

export function SensitivityTag({ value }: { value: string | null | undefined }) {
  if (!value) return <>-</>
  return <Tag color={SENSITIVITY_COLOR[value] ?? 'default'}>{SENSITIVITY_LABEL[value] ?? value}</Tag>
}

export function ParseStatusTag({ value }: { value: string | null | undefined }) {
  if (!value) return <>-</>
  return <Tag color={PARSE_STATUS_COLOR[value] ?? 'default'}>{PARSE_STATUS_LABEL[value] ?? value}</Tag>
}

export function ItemStatusTag({ value }: { value: string | null | undefined }) {
  if (!value) return <>-</>
  return <Tag color={ITEM_STATUS_COLOR[value] ?? 'default'}>{ITEM_STATUS_LABEL[value] ?? value}</Tag>
}

/** 分类选择列表 → 单选下拉选项（主分类选择用） */
export function primaryOptions(values: ClassificationSelection[] | null | undefined) {
  return (values ?? []).map((v) => ({ value: v.code, label: v.code }))
}

/** 悬停展示全文（引文/详情类长文本用） */
export function ClipText({ text, max = 60 }: { text: string | null | undefined; max?: number }) {
  if (!text) return <>-</>
  const short = text.length > max ? `${text.slice(0, max)}…` : text
  return <Tooltip title={text}>{short}</Tooltip>
}
