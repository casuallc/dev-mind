// CAP-117 知识库 API：与 /api/knowledge/* 端点对齐。
import { api } from '../../shared/api/client'
import type {
  ApplicabilityView,
  DocumentView,
  DomainView,
  EntityView,
  PageView,
  RelationView,
  RevisionContentView,
  RevisionView,
  VersionView,
} from './types'

// ---------------- 领域 ----------------

export const listDomains = () => api.get<DomainView[]>('/knowledge/domains')

// ---------------- 实体与版本 ----------------

export const listEntities = (entityType?: string, keyword?: string) => {
  const qs = new URLSearchParams()
  if (entityType) qs.set('entityType', entityType)
  if (keyword?.trim()) qs.set('keyword', keyword.trim())
  const suffix = qs.toString() ? `?${qs}` : ''
  return api.get<EntityView[]>(`/knowledge/entities${suffix}`)
}

export interface EntityInput {
  entityType: string
  name: string
  code?: string
  description?: string
}

export const createEntity = (input: EntityInput) => api.post<EntityView>('/knowledge/entities', input)

export const updateEntity = (id: number, input: EntityInput) =>
  api.put<EntityView>(`/knowledge/entities/${id}`, input)

export const deleteEntity = (id: number) => api.del(`/knowledge/entities/${id}`)

export const listVersions = (entityId: number) =>
  api.get<VersionView[]>(`/knowledge/entities/${entityId}/versions`)

export const createVersion = (entityId: number, versionLabel: string, description?: string) =>
  api.post<VersionView>(`/knowledge/entities/${entityId}/versions`, { versionLabel, description })

export const deleteVersion = (versionId: number) => api.del(`/knowledge/entities/versions/${versionId}`)

// ---------------- 文档 ----------------

export interface DocumentQuery {
  domainId?: number
  status?: string
  author?: string
  keyword?: string
  page: number
  size: number
}

export const listDocuments = (q: DocumentQuery) => {
  const qs = new URLSearchParams()
  if (q.domainId != null) qs.set('domainId', String(q.domainId))
  if (q.status) qs.set('status', q.status)
  if (q.author) qs.set('author', q.author)
  if (q.keyword?.trim()) qs.set('keyword', q.keyword.trim())
  qs.set('page', String(q.page))
  qs.set('size', String(q.size))
  return api.get<PageView<DocumentView>>(`/knowledge/documents?${qs}`)
}

export const documentDetail = (id: number) => api.get<DocumentView>(`/knowledge/documents/${id}`)

export const updateDocument = (id: number, input: { title?: string; summary?: string; docType?: string }) =>
  api.put<DocumentView>(`/knowledge/documents/${id}`, input)

export interface DocumentUploadInput {
  file: File
  domainId: number
  title?: string
  summary?: string
  docType?: string
  applicabilityMode?: string
}

/** 上传建档（multipart + 进度）。 */
export const uploadDocument = (input: DocumentUploadInput, onProgress?: (percent: number) => void) => {
  const form = new FormData()
  form.append('file', input.file)
  form.append('domainId', String(input.domainId))
  if (input.title) form.append('title', input.title)
  if (input.summary) form.append('summary', input.summary)
  if (input.docType) form.append('docType', input.docType)
  if (input.applicabilityMode) form.append('applicabilityMode', input.applicabilityMode)
  return api.uploadWithProgress<DocumentView>('/knowledge/documents', form, onProgress)
}

// ---------------- 修订 ----------------

export const listRevisions = (documentId: number) =>
  api.get<RevisionView[]>(`/knowledge/documents/${documentId}/revisions`)

export const revisionContent = (revisionId: number) =>
  api.get<RevisionContentView>(`/knowledge/documents/revisions/${revisionId}/content`)

/** 源文件下载（blob；Markdown 直接修订无源文件会 404）。 */
export const revisionSourceBlob = (revisionId: number) =>
  api.getBlob(`/knowledge/documents/revisions/${revisionId}/source`)

export const createFileRevision = (
  documentId: number,
  file: File,
  changeNote?: string,
  applicabilityMode?: string,
  onProgress?: (percent: number) => void,
) => {
  const form = new FormData()
  form.append('file', file)
  if (changeNote) form.append('changeNote', changeNote)
  if (applicabilityMode) form.append('applicabilityMode', applicabilityMode)
  return api.uploadWithProgress<RevisionView>(`/knowledge/documents/${documentId}/revisions`, form, onProgress)
}

export const createMarkdownRevision = (
  documentId: number,
  contentMarkdown: string,
  changeNote?: string,
  applicabilityMode?: string,
) =>
  api.post<RevisionView>(`/knowledge/documents/${documentId}/revisions/markdown`, {
    contentMarkdown,
    changeNote,
    applicabilityMode,
  })

export const reparseRevision = (revisionId: number) =>
  api.post<RevisionView>(`/knowledge/documents/revisions/${revisionId}/reparse`)

// ---------------- 生命周期 ----------------

export const submitForReview = (id: number) => api.post<DocumentView>(`/knowledge/documents/${id}/submit`)

export const reviewDocument = (id: number, approve: boolean, note?: string) =>
  api.post<DocumentView>(`/knowledge/documents/${id}/review`, { approve, note })

export const changeDocumentStatus = (id: number, target: string) =>
  api.post<DocumentView>(`/knowledge/documents/${id}/status`, { target })

// ---------------- 适用性 ----------------

export const getApplicability = (revisionId: number) =>
  api.get<ApplicabilityView>(`/knowledge/documents/revisions/${revisionId}/applicability`)

export const setApplicability = (
  revisionId: number,
  mode: string,
  items?: Array<{ entityId: number; versionId?: number | null }>,
) =>
  api.put<ApplicabilityView>(`/knowledge/documents/revisions/${revisionId}/applicability`, { mode, items })

// ---------------- 关联关系 ----------------

export const listRelations = (documentId?: number) =>
  api.get<RelationView[]>(`/knowledge/relations${documentId ? `?documentId=${documentId}` : ''}`)

export const proposeRelation = (input: {
  sourceDocumentId: number
  targetDocumentId: number
  relationType: string
  note?: string
}) => api.post<RelationView>('/knowledge/relations', input)

export const confirmRelation = (id: number) => api.post<RelationView>(`/knowledge/relations/${id}/confirm`)

export const rejectRelation = (id: number) => api.post<RelationView>(`/knowledge/relations/${id}/reject`)
