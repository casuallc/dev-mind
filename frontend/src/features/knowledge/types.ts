// CAP-119 知识收集与分析（M0）：与后端 devmind-knowledge 视图/命令 DTO 对齐的类型定义。
// 时间字段由后端全局 JacksonConfig 序列化为 'yyyy-MM-dd HH:mm:ss'，前端一律 fmtTime 渲染。

export interface ClassificationOption {
  code: string
  name: string
}

export interface Classifications {
  businessDomains: ClassificationOption[]
  contentTypes: ClassificationOption[]
}

/** 分类值来源与是否主分类（接收修订/条目修订共用） */
export interface ClassificationSelection {
  code: string
  valueSource: string
  primary: boolean
}

// ---------------- 接收 / 资料 ----------------

export interface Receipt {
  submissionId: string
  sourceInstanceId: string
  sourceRecordId: string
  materialId: string | null
  revisionId: string | null
  revisionNo: number
  sourceRevision: string | null
  status: string
  parseStatus: string | null
  replay: boolean
  analysisMode: string | null
  analysisTemplateKey: string | null
  analysisTemplateVersion: number | null
  analysisRunId: string | null
}

export interface SubmissionView {
  id: string
  sourceInstanceId: string
  submissionKey: string
  protocolVersion: string
  sourceRecordId: string
  sourceRevision: string | null
  contentDigest: string | null
  submittedBy: string
  status: string
  materialId: string | null
  revisionId: string | null
  error: string | null
  receivedAt: string
  decidedAt: string | null
  analysisMode: string | null
  analysisTemplateKey: string | null
  analysisTemplateVersion: number | null
  analysisRunId: string | null
}

export interface RevisionView {
  id: string
  materialId: string
  revisionNo: number
  sourceRevision: string | null
  contentDigest: string | null
  title: string
  format: string
  sourceLocation: string | null
  parseStatus: string
  businessDomainPending: boolean
  contentTypePending: boolean
  attachmentId: string | null
  sourceFieldsJson: string | null
  collectedAt: string
  createdAt: string
  businessDomains: ClassificationSelection[]
  contentTypes: ClassificationSelection[]
  analysisMode: string | null
  analysisTemplateId: string | null
  analysisTemplateKey: string | null
  analysisTemplateVersion: number | null
  analysisTemplateVersionId: string | null
  analysisRunId: string | null
}

export interface MaterialView {
  id: string
  sourceInstanceId: string
  sourceRecordId: string
  maintainer: string
  accessMode: string
  sensitivity: string
  projectId: string | null
  status: string
  title: string
  latestRevisionNo: number
  parseStatus: string
  businessDomains: ClassificationSelection[]
  contentTypes: ClassificationSelection[]
  createdAt: string
  updatedAt: string
}

export interface MaterialDetail {
  material: MaterialView
  revisions: RevisionView[]
}

export interface ArtifactView {
  id: string
  revisionId: string
  artifactType: string
  status: string
  attemptCount: number
  error: string | null
  body: string | null
  createdAt: string
  updatedAt: string
}

export interface SectionRef {
  ref: string
  label: string
  kind: string
  start: number
  end: number
}

export interface OutlineView {
  revisionId: string
  artifactId: string
  status: string
  sections: SectionRef[]
}

export interface SectionView {
  revisionId: string
  artifactId: string
  ref: string
  label: string
  kind: string
  start: number
  end: number
  offset: number
  body: string
  returnedChars: number
  totalChars: number
  truncated: boolean
  nextOffset: number | null
}

export interface ParseRunView {
  receipt: Receipt
  artifact: ArtifactView
}

export interface AnomalyView {
  id: number
  sourceInstanceId: string
  sourceRecordId: string
  sourceRevision: string | null
  existingRevisionId: string | null
  incomingDigest: string | null
  details: string
  status: string
  createdAt: string
  resolvedAt: string | null
  resolvedBy: string | null
}

export interface MaterialGrant {
  id: number
  materialId: string
  subjectType: string
  subjectId: string
  permission: string
  grantedBy: string
  createdAt: string
}

export interface RevokeGrantRequest {
  reason?: string
}

// ---------------- 检索 ----------------

export interface SearchHit {
  kind: 'MATERIAL' | 'ITEM'
  materialId: string | null
  revisionId: string | null
  itemId: string | null
  itemRevisionId: string | null
  title: string
  materialTitle: string | null
  snippet: string | null
  sourceLocation: string | null
  parseStatus: string | null
  businessDomains: ClassificationSelection[]
  contentTypes: ClassificationSelection[]
  /** FR-21：条目命中携带的适用性摘要（资料命中为 null）。 */
  applicabilitySummary: string | null
}

/** FR-21 组合检索筛选：与关键字 AND 组合，全部可选。 */
export interface SearchFilters {
  kind?: 'MATERIAL' | 'ITEM'
  domain?: string
  contentType?: string
  product?: string
  version?: string
  env?: string
  sourceId?: string
  status?: string
}

export interface SearchResult {
  keyword: string
  hits: SearchHit[]
  total: number
  limited: boolean
}

// ---------------- 知识条目（FR-05） ----------------

export interface ItemView {
  id: string
  title: string
  status: string
  sensitivity: string
  latestRevisionNo: number
  currentPublishedRevisionId: string | null
  primaryBusinessDomain: string | null
  primaryContentType: string | null
  needsVerification: boolean
  evidenceStale: boolean
  createdBy: string
  createdAt: string
  updatedAt: string
}

export interface EvidenceView {
  id: number
  materialRevisionId: string
  artifactId: string | null
  locatorType: string
  locator: string
  quote: string | null
  createdBy: string
  createdAt: string
}

export interface ApplicabilityView {
  id: number
  dimension: string
  operator: string
  value: string | null
  startValue: string | null
  endValue: string | null
  unit: string | null
  evidenceId: number | null
  confirmed: boolean
  confirmedBy: string | null
  confirmedAt: string | null
}

export interface ItemRevisionView {
  id: string
  itemId: string
  revisionNo: number
  title: string
  conclusion: string
  applicabilitySummary: string | null
  status: string
  sensitivity: string
  needsVerification: boolean
  effectiveScopeSnapshot: string | null
  evidenceStale: boolean
  evidenceVisible: boolean
  evidence: EvidenceView[]
  applicability: ApplicabilityView[]
  businessDomains: ClassificationSelection[]
  contentTypes: ClassificationSelection[]
  primaryBusinessDomain: string | null
  primaryContentType: string | null
  createdBy: string
  createdAt: string
  submittedAt: string | null
  reviewedBy: string | null
  reviewedAt: string | null
  reviewComment: string | null
  publishedAt: string | null
  upstreamAnalysisRunId: string | null
  upstreamInputRevisionIds: string[]
  /** FR-20：对话转草稿溯源——来源问答会话 ID（回溯原消息用） */
  upstreamChatId: string | null
  /** FR-20：所选消息 seq 清单 */
  upstreamChatSeqs: number[]
}

export interface ItemDetail {
  item: ItemView
  revisions: ItemRevisionView[]
}

export interface ItemGrantView {
  id: number
  itemRevisionId: string
  subjectType: string
  subjectId: string
  status: string
  grantedBy: string
  createdAt: string
  revokedBy: string | null
  revokedAt: string | null
  revokeReason: string | null
}

export interface RelationView {
  id: number
  sourceItemRevisionId: string
  targetItemRevisionId: string
  relationType: string
  status: string
  sourceEvidenceId: number | null
  targetEvidenceId: number | null
  proposedBy: string
  createdAt: string
  confirmedBy: string | null
  confirmedAt: string | null
  comment: string | null
}

// ---------------- 写入命令 ----------------

export interface EvidenceInput {
  materialRevisionId: string
  locatorType: string
  locator: string
  quote?: string
}

export interface ApplicabilityInput {
  dimension: string
  operator: string
  value?: string
  startValue?: string
  endValue?: string
  unit?: string
  confirmed?: boolean
}

export interface ItemDraftRequest {
  title: string
  conclusion: string
  applicabilitySummary?: string
  businessDomains: string[]
  primaryBusinessDomain?: string
  contentTypes: string[]
  primaryContentType?: string
  evidence: EvidenceInput[]
  applicability: ApplicabilityInput[]
  upstreamAnalysisRunId?: string
  /** FR-15：AI 分析建议分类，只存 SUGGESTED，不覆盖人工确认值 */
  suggestedBusinessDomains?: string[]
  suggestedContentTypes?: string[]
  /** FR-15：上游分析任务授权输入修订清单（留痕） */
  upstreamInputRevisionIds?: string[]
  /** FR-15：显式待核实标记（空=按证据是否为空推导） */
  needsVerification?: boolean
  /** FR-20：对话转草稿溯源——来源问答会话 ID */
  upstreamChatId?: string
  /** FR-20：所选消息 seq 清单 */
  upstreamChatSeqs?: number[]
}

// ---------------- 对话转草稿（FR-20） ----------------

/** 问答会话摘要（按创建时间倒序） */
export interface ChatTranscriptSummary {
  id: string
  title: string
  status: string
  owner: string
  createdAt: string
  updatedAt: string
}

/** 可读消息（user/assistant 非空正文）；seq 为会话内单调递增序号 */
export interface ChatTranscriptMessage {
  seq: number
  type: string
  content: string
  createdAt: string
}

/** 完整流水（会话头 + 按 seq 升序消息） */
export interface ChatTranscript {
  id: string
  title: string
  status: string
  owner: string
  messages: ChatTranscriptMessage[]
}

export interface ChatDraftRequest {
  chatId: string
  seqs: number[]
  title: string
  conclusion: string
  applicabilitySummary?: string
  businessDomains: string[]
  primaryBusinessDomain?: string
  contentTypes: string[]
  primaryContentType?: string
}

export interface MaterialSubmitRequest {
  protocolVersion: string
  sourceType: string
  submissionKey: string
  title: string
  format?: string
  content?: string
  sourceRecordId?: string
  sourceRevision?: string
  sourceUrl?: string
  sourceLocation?: string
  businessDomains?: string[]
  contentTypes?: string[]
  tags?: string[]
  accessMode?: string
  sensitivity?: string
  projectId?: string
  maintainer?: string
  /** FR-11 显式选链；不传时手工提交默认 BASIC、自动收集按分类唯一最佳自动选链。 */
  analysisTemplateVersionId?: string
}

// ---------------- 枚举与中文标签 ----------------

export const SENSITIVITY_OPTIONS = [
  { value: 'NORMAL', label: '普通' },
  { value: 'INTERNAL', label: '内部' },
  { value: 'CONFIDENTIAL', label: '机密' },
  { value: 'RESTRICTED', label: '严格受限' },
]

export const ACCESS_MODE_OPTIONS = [
  { value: 'PRIVATE', label: '私有（仅维护人/授权）' },
  { value: 'PROJECT', label: '项目可见' },
]

export const SENSITIVITY_LABEL: Record<string, string> = Object.fromEntries(
  SENSITIVITY_OPTIONS.map((o) => [o.value, o.label]),
)
export const SENSITIVITY_COLOR: Record<string, string> = {
  NORMAL: 'default',
  INTERNAL: 'blue',
  CONFIDENTIAL: 'orange',
  RESTRICTED: 'red',
}

export const PARSE_STATUS_LABEL: Record<string, string> = {
  PENDING: '待解析',
  PARSED: '已解析',
  PARTIAL: '部分解析',
  FAILED: '解析失败',
}
export const PARSE_STATUS_COLOR: Record<string, string> = {
  PENDING: 'default',
  PARSED: 'green',
  PARTIAL: 'orange',
  FAILED: 'red',
}

export const ITEM_STATUS_LABEL: Record<string, string> = {
  DRAFT: '草稿',
  PENDING_REVIEW: '待审核',
  PUBLISHED: '已发布',
  ARCHIVED: '已归档',
}
export const ITEM_STATUS_COLOR: Record<string, string> = {
  DRAFT: 'default',
  PENDING_REVIEW: 'gold',
  PUBLISHED: 'green',
  ARCHIVED: 'default',
}
export const ITEM_STATUS_OPTIONS = Object.entries(ITEM_STATUS_LABEL).map(([value, label]) => ({
  value,
  label,
}))

export const LOCATOR_TYPE_OPTIONS = [
  { value: 'SECTION', label: '章节' },
  { value: 'PAGE', label: '页码' },
  { value: 'CELL', label: '单元格' },
  { value: 'LINE', label: '行' },
]

export const DIMENSION_OPTIONS = [
  { value: 'PRODUCT', label: '产品' },
  { value: 'VERSION', label: '版本' },
  { value: 'OS', label: '操作系统' },
  { value: 'ARCH', label: '架构' },
  { value: 'DEPLOY', label: '部署形态' },
  { value: 'PROJECT', label: '项目' },
  { value: 'ENV', label: '环境' },
  { value: 'SOURCE_VERSION', label: '源版本' },
  { value: 'TARGET_VERSION', label: '目标版本' },
  { value: 'TEST_CONDITION', label: '测试条件' },
  { value: 'SPEC', label: '规格' },
  { value: 'LICENSE', label: '许可' },
  { value: 'AUDIENCE', label: '受众' },
  { value: 'DEPENDENCY', label: '依赖' },
]

export const OPERATOR_OPTIONS = [
  { value: 'EQ', label: '等于' },
  { value: 'IN', label: '属于（逗号分隔）' },
  { value: 'RANGE', label: '区间' },
  { value: 'ALL', label: '全部' },
  { value: 'UNKNOWN', label: '未知' },
]

export const RELATION_TYPE_OPTIONS = [
  { value: 'DUPLICATE', label: '重复' },
  { value: 'SUPPLEMENT', label: '补充' },
  { value: 'PARALLEL', label: '并行' },
  { value: 'SUPERSEDE', label: '取代' },
  { value: 'CONFLICT', label: '冲突' },
]

export const RELATION_TYPE_LABEL: Record<string, string> = Object.fromEntries(
  RELATION_TYPE_OPTIONS.map((o) => [o.value, o.label]),
)
export const RELATION_STATUS_LABEL: Record<string, string> = {
  PROPOSED: '待确认',
  CONFIRMED: '已确认',
  REJECTED: '已驳回',
}

export const MATERIAL_SUBJECT_TYPE_OPTIONS = [
  { value: 'USER', label: '用户' },
  { value: 'ROLE', label: '角色' },
  { value: 'DEPT', label: '部门' },
  { value: 'PROJECT', label: '项目' },
]

export const ITEM_SUBJECT_TYPE_OPTIONS = [
  { value: 'USER', label: '用户' },
  { value: 'ROLE', label: '角色' },
]

export const MATERIAL_PERMISSION_OPTIONS = [
  { value: 'READ', label: '阅读' },
  { value: 'REVIEW', label: '审核' },
  { value: 'MANAGE', label: '管理' },
]

/** 生成手工提交幂等键（一次表单会话内稳定；重试复用同键由后端重放/冲突判定） */
export function newSubmissionKey(): string {
  return `manual-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

// ---------------- M1 采集插件 / 来源实例 / 同步运行 ----------------

export interface ConfigFieldView {
  key: string
  label: string
  type: string // STRING / TEXT / SECRET / NUMBER / BOOLEAN / SELECT
  required: boolean
  defaultValue: string | null
  placeholder: string | null
  options: string[] | null
}

export interface PluginView {
  pluginId: string
  version: string
  supportsCollect: boolean
  configSchema: ConfigFieldView[]
}

export interface SourceInstanceView {
  id: string
  pluginId: string
  pluginVersion: string
  sourceKey: string
  name: string
  status: string // ACTIVE / DISABLED
  triggerMode: string // MANUAL / SCHEDULED
  maintainer: string | null
  configVersion: number
  syncCursor: string | null
  defaultAccessMode: string | null
  defaultSensitivity: string | null
  projectId: string | null
  mappingJson: string | null
  configJson: string | null
  hasSecrets: boolean
  createdAt: string
  updatedAt: string
}

export interface SourceUpsertRequest {
  pluginId: string
  pluginVersion?: string
  sourceKey: string
  name: string
  status?: string
  triggerMode?: string
  maintainer?: string
  defaultAccessMode?: string
  defaultSensitivity?: string
  projectId?: string
  mapping?: { businessDomains: string[]; contentTypes: string[]; valueSource?: string }
  /** null = 不改动（仅更新时有意义）；secret 字段传 ****** 或空 = 保留已存密文 */
  config?: Record<string, string> | null
  cursorPolicy?: 'KEEP' | 'RESET'
}

export interface SourceTestView {
  ok: boolean
  message: string
}

export interface SourcePreviewItemView {
  sourceRecordId: string
  sourceRevision: string | null
  title: string
  format: string | null
  sourceUpdatedAt: string | null
}

export interface SourcePreviewView {
  items: SourcePreviewItemView[]
  limited: boolean
  message: string | null
}

export interface SourceRunItemView {
  sourceRecordId: string
  title: string | null
  status: string // RECEIVED / REPLAY / FAILED
  submissionId: string | null
  revisionId: string | null
  error: string | null
}

export interface SourceRunView {
  id: string
  sourceInstanceId: string
  triggerMode: string // MANUAL / SCHEDULED / RETRY
  status: string // RUNNING / SUCCESS / PARTIAL / FAILED
  cursorBefore: string | null
  cursorAfter: string | null
  totalCount: number
  receivedCount: number
  replayCount: number
  failedCount: number
  error: string | null
  taskId: string | null
  createdBy: string | null
  startedAt: string | null
  finishedAt: string | null
  items: SourceRunItemView[]
}

export const SOURCE_STATUS_LABEL: Record<string, string> = {
  ACTIVE: '启用',
  DISABLED: '停用',
}
export const SOURCE_STATUS_COLOR: Record<string, string> = {
  ACTIVE: 'green',
  DISABLED: 'default',
}

export const TRIGGER_MODE_LABEL: Record<string, string> = {
  MANUAL: '手动',
  SCHEDULED: '周期',
  RETRY: '重试',
}

export const RUN_STATUS_LABEL: Record<string, string> = {
  RUNNING: '进行中',
  SUCCESS: '成功',
  PARTIAL: '部分失败',
  FAILED: '失败',
}
export const RUN_STATUS_COLOR: Record<string, string> = {
  RUNNING: 'processing',
  SUCCESS: 'green',
  PARTIAL: 'orange',
  FAILED: 'red',
}

export const RUN_ITEM_STATUS_LABEL: Record<string, string> = {
  RECEIVED: '已接收',
  REPLAY: '重放',
  FAILED: '失败',
}
export const RUN_ITEM_STATUS_COLOR: Record<string, string> = {
  RECEIVED: 'green',
  REPLAY: 'blue',
  FAILED: 'red',
}

// ---------------- M2 分析插件 / 分析模板（FR-10） ----------------

export interface AnalysisPluginView {
  pluginId: string
  version: string
  type: string // STRUCTURED / AI
  latest: boolean
  description: string
  configSchema: ConfigFieldView[]
  requiredInputs: string[]
  producedOutputs: string[]
  requiredPlugins: string[]
  outputSchema: string
}

export interface AnalysisStepView {
  stepKey: string
  name: string
  order: number
  pluginId: string
  pluginVersion: string
  pluginType: string // STRUCTURED / AI / MISSING
  config: Record<string, string>
  required: boolean
  timeoutSeconds: number
  maxAttempts: number
  aiRoute: string | null // MODEL / RUNNER（FR-17）
  modelEndpointId: number | null
}

export interface AnalysisTemplateView {
  id: string
  templateKey: string
  name: string
  description: string | null
  createdBy: string | null
  createdAt: string
  updatedAt: string
  latestVersion: number
  publishedVersion: number | null
}

export interface AnalysisTemplateVersionView {
  id: string
  templateId: string
  templateKey: string
  version: number
  status: string // DRAFT / PUBLISHED / DISABLED
  businessDomains: string[]
  contentTypes: string[]
  steps: AnalysisStepView[]
  note: string | null
  createdBy: string | null
  createdAt: string
  publishedBy: string | null
  publishedAt: string | null
  /** FR-16 停用人与时间（未停用为空） */
  disabledBy: string | null
  disabledAt: string | null
}

export interface AnalysisTemplateDetail {
  template: AnalysisTemplateView
  versions: AnalysisTemplateVersionView[]
}

export interface AnalysisStepRequest {
  stepKey: string
  name?: string
  pluginId: string
  pluginVersion?: string
  config?: Record<string, string>
  required?: boolean
  timeoutSeconds?: number
  maxAttempts?: number
  aiRoute?: string | null
  modelEndpointId?: number | null
}

export interface AnalysisTemplateCreateRequest {
  templateKey: string
  name: string
  description?: string
  businessDomains: string[]
  contentTypes: string[]
  steps: AnalysisStepRequest[]
}

export interface AnalysisTemplateVersionRequest {
  businessDomains: string[]
  contentTypes: string[]
  steps: AnalysisStepRequest[]
  note?: string
}

export const ANALYSIS_PLUGIN_TYPE_LABEL: Record<string, string> = {
  STRUCTURED: '结构化',
  AI: 'AI',
  MISSING: '插件缺失',
}
export const ANALYSIS_PLUGIN_TYPE_COLOR: Record<string, string> = {
  STRUCTURED: 'blue',
  AI: 'purple',
  MISSING: 'red',
}

export const ANALYSIS_VERSION_STATUS_LABEL: Record<string, string> = {
  DRAFT: '草稿',
  PUBLISHED: '已发布',
  DISABLED: '已停用',
}
export const ANALYSIS_VERSION_STATUS_COLOR: Record<string, string> = {
  DRAFT: 'default',
  PUBLISHED: 'green',
  DISABLED: 'red',
}

// ---------------- M2 录入选链与任务固化（FR-11） ----------------

export interface AnalysisRecommendationView {
  templateId: string
  templateKey: string
  templateName: string
  description: string | null
  templateVersionId: string
  templateVersion: number
  businessDomains: string[]
  contentTypes: string[]
  matchedContentTypes: string[]
  matchedBusinessDomains: string[]
  contentTypeMatches: number
  businessDomainMatches: number
  publishedAt: string | null
}

export interface AnalysisStepRunView {
  id: string
  stepKey: string
  name: string
  order: number
  pluginId: string
  pluginVersion: string
  pluginType: string // STRUCTURED / AI / MISSING
  config: Record<string, string>
  required: boolean
  timeoutSeconds: number
  maxAttempts: number
  aiRoute: string | null
  modelEndpointId: number | null
  /** FR-13 实际调用的端点/模型/参数（结构化步骤为空） */
  aiEndpointId: number | null
  aiModel: string | null
  aiParams: string | null
  /** FR-17 Runner 后端 one-shot 会话 ID（模型直连/结构化步骤为空） */
  aiSessionId: string | null
  status: string // PENDING / RUNNING / SUCCEEDED / FAILED / SKIPPED
  attempts: number
  /** FR-18 失效原因：输入指纹分项变化导致重新执行时记录 */
  invalidatedReason: string | null
  /** FR-18 跨任务复用来源步骤（本次未执行、直接复用历史产物） */
  reuseSourceStepRunId: string | null
  error: string | null
  startedAt: string | null
  finishedAt: string | null
}

export interface AnalysisRunView {
  id: string
  materialId: string
  revisionId: string
  submissionId: string | null
  mode: string // TEMPLATE / BASIC
  templateId: string | null
  templateKey: string | null
  templateVersion: number | null
  templateVersionId: string | null
  businessDomains: string[]
  contentTypes: string[]
  inputRevisionIds: string[]
  selectionSource: string // MANUAL / AUTO / RESELECT
  status: string // QUEUED / RUNNING / SUCCEEDED / FAILED / SKIPPED
  createdBy: string | null
  createdAt: string
  startedAt: string | null
  finishedAt: string | null
  error: string | null
  steps: AnalysisStepRunView[]
}

/** FR-14 单个成功步骤的结构化产物（按步骤顺序聚合到分析结果）。 */
export interface AnalysisStepResultView {
  stepRunId: string
  stepKey: string
  name: string
  order: number
  pluginId: string
  pluginVersion: string
  status: string
  /** FR-17 步骤实际执行路由（MODEL / RUNNER；结构化步骤为空） */
  aiRoute: string | null
  /** FR-17 Runner 后端的 one-shot 会话 ID */
  aiSessionId: string | null
  /** FR-18 失效原因（输入指纹变化导致重新执行） */
  invalidatedReason: string | null
  /** FR-18 跨任务复用的来源步骤 */
  reuseSourceStepRunId: string | null
  result: Record<string, unknown> | null
}

/** FR-14 分析结果聚合：摘要/分类建议/候选知识/差异/冲突/证据缺口/待核实项。 */
export interface AnalysisResultView {
  runId: string
  revisionId: string
  materialId: string
  inputRevisionIds: string[]
  status: string
  templateKey: string | null
  templateVersion: number | null
  summary: unknown
  classification: Record<string, unknown>
  candidates: Record<string, unknown>[]
  differences: Record<string, unknown>[]
  conflicts: Record<string, unknown>[]
  evidenceGaps: string[]
  pendingReview: string[]
  error: string | null
  steps: AnalysisStepResultView[]
}

export const ANALYSIS_MODE_LABEL: Record<string, string> = {
  TEMPLATE: '模板分析',
  BASIC: '基础解析',
}
export const ANALYSIS_MODE_COLOR: Record<string, string> = {
  TEMPLATE: 'blue',
  BASIC: 'default',
}

export const ANALYSIS_RUN_STATUS_LABEL: Record<string, string> = {
  QUEUED: '排队中',
  RUNNING: '执行中',
  SUCCEEDED: '成功',
  FAILED: '失败',
  SKIPPED: '已跳过',
}
export const ANALYSIS_RUN_STATUS_COLOR: Record<string, string> = {
  QUEUED: 'default',
  RUNNING: 'processing',
  SUCCEEDED: 'green',
  FAILED: 'red',
  SKIPPED: 'orange',
}

export const ANALYSIS_STEP_STATUS_LABEL: Record<string, string> = {
  PENDING: '待执行',
  RUNNING: '执行中',
  SUCCEEDED: '成功',
  FAILED: '失败',
  SKIPPED: '已跳过',
}
export const ANALYSIS_STEP_STATUS_COLOR: Record<string, string> = {
  PENDING: 'default',
  RUNNING: 'processing',
  SUCCEEDED: 'green',
  FAILED: 'red',
  SKIPPED: 'orange',
}

export const ANALYSIS_SELECTION_SOURCE_LABEL: Record<string, string> = {
  MANUAL: '录入选定',
  AUTO: '自动匹配',
  RESELECT: '重新选链',
  TRIAL: '模板试跑',
}

// ---------------- M3 模板版本治理（FR-16） ----------------

/** 试跑单步骤差异：change ∈ ADDED / REMOVED / CHANGED / UNCHANGED。 */
export interface AnalysisTrialStepDiffView {
  stepKey: string
  change: string
  changedFields: string[]
}

/** 试跑相对当前启用版本（最高已发布版本）的差异；无已发布版本时 baseVersion 为空。 */
export interface AnalysisTrialDiffView {
  baseVersionId: string | null
  baseVersion: number | null
  baseStatus: string | null
  businessDomainsChanged: boolean
  contentTypesChanged: boolean
  steps: AnalysisTrialStepDiffView[]
}

/** 试跑结果：样本输入、执行状态、产物聚合与相对现版本的差异。 */
export interface AnalysisTrialView {
  runId: string
  templateVersionId: string
  templateVersion: number
  versionStatus: string
  status: string // QUEUED / RUNNING / SUCCEEDED / FAILED / SKIPPED
  error: string | null
  inputRevisionIds: string[]
  result: AnalysisResultView
  diff: AnalysisTrialDiffView
}

export const ANALYSIS_TRIAL_DIFF_LABEL: Record<string, string> = {
  ADDED: '新增步骤',
  REMOVED: '删除步骤',
  CHANGED: '有变更',
  UNCHANGED: '无变化',
}
export const ANALYSIS_TRIAL_DIFF_COLOR: Record<string, string> = {
  ADDED: 'green',
  REMOVED: 'red',
  CHANGED: 'orange',
  UNCHANGED: 'default',
}
// ---------------- M3 批量与多资料任务（FR-19） ----------------

/** 批次汇总：进度计数 + 可重试状态；PARTIAL=部分失败，绝不代表全量成功。 */
export interface AnalysisBatchSummaryView {
  id: string
  name: string
  templateId: string
  templateKey: string
  templateVersion: number
  templateVersionId: string
  status: string // QUEUED / RUNNING / SUCCEEDED / PARTIAL / FAILED
  concurrency: number
  total: number
  pending: number
  running: number
  succeeded: number
  failed: number
  skipped: number
  retryable: boolean
  createdBy: string | null
  createdAt: string
  startedAt: string | null
  finishedAt: string | null
  error: string | null
}

/** 批次逐项记录：读取/执行结果、失败或跳过原因、对应分析运行。 */
export interface AnalysisBatchItemView {
  id: string
  position: number
  revisionId: string | null
  materialId: string | null
  title: string | null
  status: string // PENDING / RUNNING / SUCCEEDED / FAILED / SKIPPED
  reason: string | null
  runId: string | null
  runStatus: string | null
  attempts: number
  startedAt: string | null
  finishedAt: string | null
}

export interface AnalysisBatchDetailView {
  batch: AnalysisBatchSummaryView
  items: AnalysisBatchItemView[]
}

export interface AnalysisBatchCreateRequest {
  templateVersionId: string
  revisionIds?: string[]
  materialIds?: string[]
  name?: string
  concurrency?: number
}

export const ANALYSIS_BATCH_STATUS_LABEL: Record<string, string> = {
  QUEUED: '排队中',
  RUNNING: '执行中',
  SUCCEEDED: '全部成功',
  PARTIAL: '部分失败',
  FAILED: '失败',
}
export const ANALYSIS_BATCH_STATUS_COLOR: Record<string, string> = {
  QUEUED: 'default',
  RUNNING: 'processing',
  SUCCEEDED: 'green',
  PARTIAL: 'orange',
  FAILED: 'red',
}

export const ANALYSIS_STEP_FIELD_LABEL: Record<string, string> = {
  name: '名称',
  order: '顺序',
  pluginId: '插件',
  pluginVersion: '插件版本',
  config: '配置',
  required: '是否必要',
  timeoutSeconds: '超时',
  maxAttempts: '尝试次数',
  aiRoute: 'AI 路由',
  modelEndpointId: '模型端点',
}

// ---------------- CAP-122 知识问答 ----------------

/** 注入清单中一条被召回的已发布知识（编号与回答里的 [n] 对应）。 */
export interface QaCitationItem {
  n: number
  itemId: string
  itemRevisionId: string
  title: string
}

export interface QaCitations {
  items: QaCitationItem[]
  cited: number[]
}

export interface QaMessageView {
  id: string
  sessionId: string
  seq: number
  role: 'USER' | 'ASSISTANT'
  status: 'RUNNING' | 'SUCCEEDED' | 'FAILED'
  content: string | null
  citations: QaCitations | null
  aiRoute: string | null
  aiSessionId: string | null
  aiModel: string | null
  error: string | null
  createdAt: string
  finishedAt: string | null
}

export interface QaSummaryDraft {
  title: string
  contentMd: string
  businessDomains?: string[]
  contentTypes?: string[]
}

export interface QaSessionView {
  id: string
  title: string | null
  status: 'ACTIVE' | 'ARCHIVED'
  summaryStatus: 'NONE' | 'RUNNING' | 'SUCCEEDED' | 'FAILED'
  summaryError: string | null
  summaryDraft: QaSummaryDraft | null
  collectedMaterialId: string | null
  lastMessageAt: string | null
  createdAt: string
  updatedAt: string
}

export interface QaPostedMessages {
  assistant: QaMessageView
  user: QaMessageView
}

export interface QaCollectRequest {
  title: string
  contentMd: string
  businessDomains?: string[]
  contentTypes?: string[]
}
