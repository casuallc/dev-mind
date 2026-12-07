// CAP-119 M2 分析任务（占位）：分析模板 + 分析任务（分类、摘要、结论候选、证据定位）。
// M0 只做静态解析、双维分类与草稿→审核→发布的主链路。
import { Empty, Typography } from 'antd'
import { pagePaneScrollStyle } from '../../../shared/utils/pageLayout'

export default function AnalysisView() {
  return (
    <div style={pagePaneScrollStyle}>
      <Typography.Paragraph type="secondary">
        分析任务按模板对资料修订抽取摘要、结论候选与证据定位，产出待审核的知识草稿；
        上游分析运行 ID 会写入草稿用于追溯。M0 暂以人工草稿替代。
      </Typography.Paragraph>
      <Empty
        image={Empty.PRESENTED_IMAGE_SIMPLE}
        description="分析模板与分析任务将在 M2 提供；当前可在「审核发布」页手工新建知识草稿"
      />
    </div>
  )
}
