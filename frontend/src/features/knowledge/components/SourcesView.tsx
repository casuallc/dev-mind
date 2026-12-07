// CAP-119 M1 来源实例接入（占位）：M0 仅提供手工提交（sourceType=MANUAL），
// 平台来源（文档库/项目/需求/会话/Skill/文件/URL 等）与来源策略在 M1 落地。
import { Empty, Typography } from 'antd'
import { pagePaneScrollStyle } from '../../../shared/utils/pageLayout'

export default function SourcesView() {
  return (
    <div style={pagePaneScrollStyle}>
      <Typography.Paragraph type="secondary">
        来源实例 = 知识进入平台的通道（文档库、项目、需求、研发会话、Skill、文件、URL 等），
        带来源策略（敏感级、访问范围、维护人、采集方式）与同步游标；M0 仅开放手工提交（MANUAL）。
      </Typography.Paragraph>
      <Empty
        image={Empty.PRESENTED_IMAGE_SIMPLE}
        description="来源实例接入与策略配置将在 M1 提供；当前请通过「资料与提交」手工提交文件或文本"
      />
    </div>
  )
}
