// CAP-62 FR-05 非项目成员只读体验：writable=false 时用 Tooltip+span 包住写操作按钮
//（antd 禁用按钮不触发 Tooltip，必须套 span），给出「联系 OWNER 加成员」的引导提示。
// writable=true 时零包裹直出，不改变既有交互。
import { Tooltip } from 'antd'
import type { ReactNode } from 'react'

export const READONLY_TIP = '仅项目成员可写，请联系项目 OWNER 添加成员'

export default function WritableTip({ writable, children }: { writable: boolean; children: ReactNode }) {
  if (writable) {
    return <>{children}</>
  }
  return (
    <Tooltip title={READONLY_TIP}>
      <span>{children}</span>
    </Tooltip>
  )
}
