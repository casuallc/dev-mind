// CAP-117 知识库 M1 前端类型：与后端 DTO 对齐。

export interface DomainView {
  id: number
  code: string
  name: string
  sortNo: number
  description?: string
}

export interface VersionView {
  id: number
  entityId: number
  versionLabel: string
  sortKey: string
  description?: string
  createdAt?: string
}

export interface EntityView {
  id: number
  entityType: string
  name: string
  code?: string
  description?: string
  versionCount?: number
  createdBy?: string
  createdAt?: string
}

export interface DocumentView {
  id: number
  domainId: number
  title: string
  summary?: string
  docType: string
  status: string
  qualityStatus: string
  author?: string
  currentRevisionId?: number
  publishedAt?: string
  createdAt?: string
  updatedAt?: string
}

export interface RevisionView {
  id: number
  documentId: number
  revisionSeq: number
  revisionLabel: string
  parseStatus: string
  parseError?: string
  applicabilityMode: string
  changeNote?: string
  sourceFileName?: string
  sourceSha256?: string
  contentChars?: number
  createdBy?: string
  createdAt?: string
}

export interface RevisionContentView {
  revisionId: number
  contentMarkdown?: string
}

export interface ApplicabilityView {
  revisionId: number
  mode: string
  items: ApplicabilityItem[]
}

export interface ApplicabilityItem {
  entityId: number
  entityType?: string
  entityName?: string
  versionId?: number
  versionLabel?: string
}

export interface RelationView {
  id: number
  sourceDocumentId: number
  sourceDocumentTitle?: string
  targetDocumentId: number
  targetDocumentTitle?: string
  relationType: string
  status: string
  note?: string
  proposedBy?: string
  proposedAt?: string
  confirmedBy?: string
  confirmedAt?: string
}

/** Spring Page 响应（服务端真分页） */
export interface PageView<T> {
  content: T[]
  totalElements: number
  totalPages: number
  number: number
  size: number
}

export const ENTITY_TYPE_LABEL: Record<string, string> = {
  PRODUCT: '产品',
  SOFTWARE: '软件',
  PROJECT: '项目',
}

export const DOC_TYPE_LABEL: Record<string, string> = {
  SOP: 'SOP',
  GUIDE: '指南',
  REFERENCE: '参考',
  FAQ: 'FAQ',
  CASE: '案例',
  OTHER: '其他',
}

export const STATUS_LABEL: Record<string, string> = {
  DRAFT: '草稿',
  PENDING_REVIEW: '待审核',
  ACTIVE: '已发布',
  DISABLED: '已停用',
  ARCHIVED: '已归档',
}

export const STATUS_COLOR: Record<string, string> = {
  DRAFT: 'default',
  PENDING_REVIEW: 'gold',
  ACTIVE: 'green',
  DISABLED: 'orange',
  ARCHIVED: 'default',
}

export const QUALITY_LABEL: Record<string, string> = {
  UNREVIEWED: '未评审',
  VERIFIED: '已验证',
  NEEDS_IMPROVEMENT: '待改进',
  OUTDATED: '已过时',
}

export const QUALITY_COLOR: Record<string, string> = {
  UNREVIEWED: 'default',
  VERIFIED: 'green',
  NEEDS_IMPROVEMENT: 'orange',
  OUTDATED: 'red',
}

export const APP_MODE_LABEL: Record<string, string> = {
  GENERAL: '通用',
  UNKNOWN: '未知',
  SPECIFIED: '指定版本',
}

export const RELATION_TYPE_LABEL: Record<string, string> = {
  SUPPLEMENT: '补充',
  SUPERSEDE: '取代',
  PARALLEL: '并行',
  DEPENDS: '依赖',
  CONFLICT: '冲突',
}

export const RELATION_STATUS_LABEL: Record<string, string> = {
  PROPOSED: '待确认',
  CONFIRMED: '已确认',
  REJECTED: '已驳回',
}

export const RELATION_STATUS_COLOR: Record<string, string> = {
  PROPOSED: 'gold',
  CONFIRMED: 'green',
  REJECTED: 'default',
}
