// CAP-119 M0 知识收集/分析 REST 客户端：网关 /api/knowledge-ingest。
import { api } from '../../shared/api/client'
import type {
  AnalysisBatchCreateRequest,
  AnalysisBatchDetailView,
  AnalysisBatchSummaryView,
  AnalysisPluginView,
  AnalysisRecommendationView,
  AnalysisResultView,
  AnalysisRunView,
  AnalysisTemplateCreateRequest,
  AnalysisTemplateDetail,
  AnalysisTemplateVersionRequest,
  AnalysisTemplateVersionView,
  AnalysisTemplateView,
  AnalysisTrialView,
  AnomalyView,
  ArtifactView,
  ChatDraftRequest,
  ChatTranscript,
  ChatTranscriptSummary,
  Classifications,
  ItemDetail,
  ItemDraftRequest,
  ItemGrantView,
  ItemRevisionView,
  ItemView,
  MaterialDetail,
  MaterialGrant,
  MaterialSubmitRequest,
  MaterialView,
  OutlineView,
  ParseRunView,
  PluginView,
  QaCollectRequest,
  QaMessageView,
  QaPostedMessages,
  QaSessionView,
  Receipt,
  RelationView,
  RevisionView,
  SearchFilters,
  SearchResult,
  SectionView,
  SourceInstanceView,
  SourcePreviewView,
  SourceRunView,
  SourceTestView,
  SourceUpsertRequest,
  SubmissionView,
} from './types'

const BASE = '/knowledge-ingest'

function qs(params: Record<string, string | number | undefined | null>): string {
  const sp = new URLSearchParams()
  Object.entries(params).forEach(([k, v]) => {
    if (v != null && String(v) !== '') sp.set(k, String(v))
  })
  const s = sp.toString()
  return s ? `?${s}` : ''
}

// ---------------- 字典 / 接收 ----------------

export const getClassifications = () => api.get<Classifications>(`${BASE}/classifications`)

export const submitMaterialJson = (body: MaterialSubmitRequest) =>
  api.post<Receipt>(`${BASE}/submissions`, body)

export const submitMaterialFile = (form: FormData) => api.upload<Receipt>(`${BASE}/submissions/upload`, form)

export const listSubmissions = (status?: string) =>
  api.get<SubmissionView[]>(`${BASE}/submissions${qs({ status })}`)

// ---------------- 资料 / 修订 ----------------

export const listMaterials = (status?: string) =>
  api.get<MaterialView[]>(`${BASE}/materials${qs({ status })}`)

export const getMaterial = (id: string) => api.get<MaterialDetail>(`${BASE}/materials/${encodeURIComponent(id)}`)

/** 资料删除：管理方（ADMIN/维护人/MANAGE 授权）可删，有排队/执行中分析任务时后端 409。 */
export const deleteMaterial = (id: string) =>
  api.del<void>(`${BASE}/materials/${encodeURIComponent(id)}`)

export const getRevision = (id: string) =>
  api.get<RevisionView>(`${BASE}/material-revisions/${encodeURIComponent(id)}`)

export const getArtifacts = (revisionId: string) =>
  api.get<ArtifactView[]>(`${BASE}/material-revisions/${encodeURIComponent(revisionId)}/artifacts`)

export const getOutline = (revisionId: string) =>
  api.get<OutlineView>(`${BASE}/material-revisions/${encodeURIComponent(revisionId)}/outline`)

export const getSection = (revisionId: string, sectionRef: string, offset?: number) =>
  api.get<SectionView>(
    `${BASE}/material-revisions/${encodeURIComponent(revisionId)}/sections/${encodeURIComponent(sectionRef)}${qs({ offset })}`,
  )

export const retryParse = (revisionId: string) =>
  api.post<ParseRunView>(`${BASE}/material-revisions/${encodeURIComponent(revisionId)}/parse-runs`)

/** 鉴权下载原件（附件 /raw 受托管守卫，必须走知识网关） */
export async function downloadOriginal(revision: RevisionView): Promise<void> {
  const blob = await api.getBlob(
    `${BASE}/material-revisions/${encodeURIComponent(revision.id)}/original`,
  )
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = revision.title ? `${revision.title}.${revision.format.toLowerCase()}` : revision.id
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
}

// ---------------- 检索 / 异常 / 资料授权 ----------------

export const searchKnowledge = (keyword: string, size?: number, filters?: SearchFilters) =>
  api.get<SearchResult>(
    `${BASE}/search${qs({ keyword: keyword || undefined, size, ...filters })}`,
  )

export const listAnomalies = (status?: string) =>
  api.get<AnomalyView[]>(`${BASE}/anomalies${qs({ status })}`)

export const resolveAnomaly = (id: number) => api.post<AnomalyView>(`${BASE}/anomalies/${id}/resolve`)

export const listMaterialGrants = (materialId: string) =>
  api.get<MaterialGrant[]>(`${BASE}/materials/${encodeURIComponent(materialId)}/grants`)

export const addMaterialGrant = (
  materialId: string,
  body: { subjectType: string; subjectId: string; permission: string },
) => api.post<MaterialGrant>(`${BASE}/materials/${encodeURIComponent(materialId)}/grants`, body)

export const removeMaterialGrant = (materialId: string, grantId: number) =>
  api.del<void>(
    `${BASE}/materials/${encodeURIComponent(materialId)}/grants/${grantId}`,
  )

// ---------------- 知识条目（FR-05） ----------------

export interface ItemQuery {
  status?: string
  domain?: string
  contentType?: string
  size?: number
}

export const listItems = (q: ItemQuery = {}) => api.get<ItemView[]>(`${BASE}/items${qs({ ...q })}`)

export const getItem = (id: string) => api.get<ItemDetail>(`${BASE}/items/${encodeURIComponent(id)}`)

export const createItem = (body: ItemDraftRequest) => api.post<ItemDetail>(`${BASE}/items`, body)

export const saveItemDraft = (revisionId: string, body: ItemDraftRequest) =>
  api.put<ItemRevisionView>(`${BASE}/item-revisions/${encodeURIComponent(revisionId)}/draft`, body)

export const submitItem = (revisionId: string) =>
  api.post<ItemRevisionView>(`${BASE}/item-revisions/${encodeURIComponent(revisionId)}/submit`)

export const reviewItem = (revisionId: string, body: { action: string; comment?: string }) =>
  api.post<ItemRevisionView>(`${BASE}/item-revisions/${encodeURIComponent(revisionId)}/review`, body)

export const newItemDraft = (revisionId: string) =>
  api.post<ItemRevisionView>(`${BASE}/item-revisions/${encodeURIComponent(revisionId)}/drafts`)

export const listItemRelations = (itemId: string) =>
  api.get<RelationView[]>(`${BASE}/items/${encodeURIComponent(itemId)}/relations`)

export const proposeRelation = (
  revisionId: string,
  body: {
    targetItemRevisionId: string
    type: string
    sourceEvidenceId?: number
    targetEvidenceId?: number
    comment?: string
  },
) => api.post<RelationView>(`${BASE}/item-revisions/${encodeURIComponent(revisionId)}/relations`, body)

export const reviewRelation = (id: number, body: { action: string; comment?: string }) =>
  api.post<RelationView>(`${BASE}/relations/${id}/review`, body)

export const listItemGrants = (revisionId: string) =>
  api.get<ItemGrantView[]>(`${BASE}/item-revisions/${encodeURIComponent(revisionId)}/grants`)

export const addItemGrant = (revisionId: string, body: { subjectType: string; subjectId: string }) =>
  api.post<ItemGrantView>(`${BASE}/item-revisions/${encodeURIComponent(revisionId)}/grants`, body)

export const revokeItemGrant = (revisionId: string, grantId: number) =>
  api.del<ItemGrantView>(
    `${BASE}/item-revisions/${encodeURIComponent(revisionId)}/grants/${grantId}`,
  )

/** FR-22 修订删除：草稿（作者/审核人）与已归档（审核人）可删；待审核先退回、已发布走归档，否则后端 409。 */
export const deleteItemRevision = (revisionId: string) =>
  api.del<void>(`${BASE}/item-revisions/${encodeURIComponent(revisionId)}`)

/** FR-22 条目删除：全部修订删除（无已发布/待审核修订），级联分类/适用性/证据/授权/关系。 */
export const deleteItem = (itemId: string) =>
  api.del<void>(`${BASE}/items/${encodeURIComponent(itemId)}`)

// 证据选择器用：按关键字检索可读资料修订（复用 /search 的 MATERIAL 命中）
export async function searchMaterialRevisions(keyword: string): Promise<
  { revisionId: string; title: string; materialTitle: string | null; sourceLocation: string | null }[]
> {
  const res = await searchKnowledge(keyword, 20)
  return res.hits
    .filter((h) => h.kind === 'MATERIAL' && h.revisionId != null)
    .map((h) => ({
      revisionId: h.revisionId as string,
      title: h.title,
      materialTitle: h.materialTitle,
      sourceLocation: h.sourceLocation,
    }))
}

// ---------------- M1 采集插件 / 来源实例 / 同步运行 ----------------

export const listPlugins = () => api.get<PluginView[]>(`${BASE}/plugins`)

export const getPluginSchema = (pluginId: string) =>
  api.get<PluginView>(`${BASE}/plugins/${encodeURIComponent(pluginId)}/config-schema`)

export const listSources = () => api.get<SourceInstanceView[]>(`${BASE}/sources`)

export const createSource = (body: SourceUpsertRequest) =>
  api.post<SourceInstanceView>(`${BASE}/sources`, body)

export const updateSource = (id: string, body: SourceUpsertRequest) =>
  api.put<SourceInstanceView>(`${BASE}/sources/${encodeURIComponent(id)}`, body)

export const deleteSource = (id: string) =>
  api.del<void>(`${BASE}/sources/${encodeURIComponent(id)}`)

export const testSource = (id: string) =>
  api.post<SourceTestView>(`${BASE}/sources/${encodeURIComponent(id)}/test`)

export const previewSource = (id: string, limit?: number) =>
  api.post<SourcePreviewView>(`${BASE}/sources/${encodeURIComponent(id)}/preview${qs({ limit })}`)

export const updateSourceCursor = (id: string, body: { cursor: string; reason: string }) =>
  api.put<SourceInstanceView>(`${BASE}/sources/${encodeURIComponent(id)}/cursor`, body)

export const triggerSourceRun = (id: string) =>
  api.post<SourceRunView>(`${BASE}/sources/${encodeURIComponent(id)}/runs`)

export const listSourceRuns = (id: string) =>
  api.get<SourceRunView[]>(`${BASE}/sources/${encodeURIComponent(id)}/runs`)

export const retrySourceRun = (id: string, runId: string) =>
  api.post<SourceRunView>(
    `${BASE}/sources/${encodeURIComponent(id)}/runs/${encodeURIComponent(runId)}/retry`,
  )

// ---------------- M2 分析插件 / 分析模板（FR-10） ----------------

export const listAnalysisPlugins = () =>
  api.get<AnalysisPluginView[]>(`${BASE}/analysis-plugins`)

export const listAnalysisTemplates = () =>
  api.get<AnalysisTemplateView[]>(`${BASE}/analysis-templates`)

export const getAnalysisTemplate = (id: string) =>
  api.get<AnalysisTemplateDetail>(`${BASE}/analysis-templates/${encodeURIComponent(id)}`)

export const createAnalysisTemplate = (body: AnalysisTemplateCreateRequest) =>
  api.post<AnalysisTemplateDetail>(`${BASE}/analysis-templates`, body)

export const createAnalysisTemplateVersion = (templateId: string, body: AnalysisTemplateVersionRequest) =>
  api.post<AnalysisTemplateVersionView>(
    `${BASE}/analysis-templates/${encodeURIComponent(templateId)}/versions`,
    body,
  )

export const publishAnalysisTemplateVersion = (versionId: string, note?: string) =>
  api.post<AnalysisTemplateVersionView>(
    `${BASE}/analysis-template-versions/${encodeURIComponent(versionId)}/publish`,
    { note },
  )

/** FR-16 停用已发布版本；推荐与选链自动回落到更低版本的已发布版本。 */
export const disableAnalysisTemplateVersion = (versionId: string) =>
  api.post<AnalysisTemplateVersionView>(
    `${BASE}/analysis-template-versions/${encodeURIComponent(versionId)}/disable`,
  )

/** FR-16 回退：以历史版本内容生成新的已发布版本。 */
export const rollbackAnalysisTemplateVersion = (versionId: string, note?: string) =>
  api.post<AnalysisTemplateVersionView>(
    `${BASE}/analysis-template-versions/${encodeURIComponent(versionId)}/rollback`,
    { note },
  )

/** FR-16 删除草稿/已停用版本（已发布或被运行中任务引用的版本由后端拒绝）。 */
export const deleteAnalysisTemplateVersion = (versionId: string) =>
  api.del<void>(`${BASE}/analysis-template-versions/${encodeURIComponent(versionId)}`)

/** FR-24 删除整个分析模板（仍有已发布版本或被运行中任务引用时后端 409）。 */
export const deleteAnalysisTemplate = (templateId: string) =>
  api.del<void>(`${BASE}/analysis-templates/${encodeURIComponent(templateId)}`)

/** FR-16 试跑：任意状态版本用可读样本修订同步执行，返回产物与相对现版本的差异。 */
export const trialAnalysisTemplateVersion = (versionId: string, revisionIds: string[]) =>
  api.post<AnalysisTrialView>(
    `${BASE}/analysis-template-versions/${encodeURIComponent(versionId)}/trial`,
    { revisionIds },
  )

// ---------------- M2 录入选链与任务固化（FR-11） ----------------

export const listAnalysisRecommendations = (businessDomains: string[], contentTypes: string[]) =>
  api.get<AnalysisRecommendationView[]>(
    `${BASE}/analysis-recommendations${qs({
      businessDomains: businessDomains.join(','),
      contentTypes: contentTypes.join(','),
    })}`,
  )

export const listRevisionAnalysisRuns = (revisionId: string) =>
  api.get<AnalysisRunView[]>(
    `${BASE}/material-revisions/${encodeURIComponent(revisionId)}/analysis-runs`,
  )

export const getAnalysisRun = (runId: string) =>
  api.get<AnalysisRunView>(`${BASE}/analysis-runs/${encodeURIComponent(runId)}`)

/** FR-12 失败重试：成功步骤复用，未完成步骤重新执行。 */
export const retryAnalysisRun = (runId: string) =>
  api.post<AnalysisRunView>(`${BASE}/analysis-runs/${encodeURIComponent(runId)}/retry`)

/** FR-23 运行删除：终态（成功/失败/跳过）可删，创建人本人或 manage-analysis 授权；排队/执行中与被引用时后端 409。 */
export const deleteAnalysisRun = (runId: string) =>
  api.del<void>(`${BASE}/analysis-runs/${encodeURIComponent(runId)}`)

export const reselectAnalysisChain = (revisionId: string, templateVersionId: string) =>
  api.post<AnalysisRunView>(
    `${BASE}/material-revisions/${encodeURIComponent(revisionId)}/analysis-runs`,
    { templateVersionId },
  )

// ---------------- M2 多资料分析与结果聚合（FR-14） ----------------

/** FR-14 多资料分析：revisionIds 首项为主资料，全部需当前用户可读（2~10 份）。 */
export const createMultiMaterialAnalysis = (revisionIds: string[], templateVersionId: string) =>
  api.post<AnalysisRunView>(`${BASE}/analysis-runs`, { templateVersionId, revisionIds })

/** FR-14 分析结果：摘要/分类建议/候选知识/差异/冲突/证据缺口/待核实项。 */
/** FR-15 分析成果回流：选中候选（空=全部）生成新草稿，保留上游任务/证据/授权输入清单。 */
export const flowBackAnalysisDrafts = (runId: string, candidateIndexes?: number[]) =>
  api.post<ItemRevisionView[]>(`${BASE}/analysis-runs/${encodeURIComponent(runId)}/drafts`, {
    candidateIndexes: candidateIndexes ?? [],
  })

export const getAnalysisResult = (runId: string) =>
  api.get<AnalysisResultView>(`${BASE}/analysis-runs/${encodeURIComponent(runId)}/result`)

// ---------------- FR-20 对话转草稿 ----------------

/** 列出当前用户自己的问答会话（至多 50 条，倒序）。 */
export const listChatTranscripts = () => api.get<ChatTranscriptSummary[]>(`${BASE}/chat-transcripts`)

/** 取会话消息流水（仅本人或管理员可读，否则 404）。 */
export const getChatTranscript = (chatId: string) =>
  api.get<ChatTranscript>(`${BASE}/chat-transcripts/${encodeURIComponent(chatId)}`)

/** 选择消息与已确认结论转知识草稿（恒待核实，溯源写入修订）。 */
export const createChatDraft = (body: ChatDraftRequest) =>
  api.post<ItemDetail>(`${BASE}/chat-drafts`, body)

// ---------------- FR-19 批量分析 ----------------

export const listAnalysisBatches = () =>
  api.get<AnalysisBatchSummaryView[]>(`${BASE}/analysis-batches`)

export const getAnalysisBatch = (batchId: string) =>
  api.get<AnalysisBatchDetailView>(`${BASE}/analysis-batches/${encodeURIComponent(batchId)}`)

export const createAnalysisBatch = (body: AnalysisBatchCreateRequest) =>
  api.post<AnalysisBatchDetailView>(`${BASE}/analysis-batches`, body)

/** itemIds 为空=重试该批次全部失败/跳过条目。 */
export const retryAnalysisBatch = (batchId: string, itemIds?: string[]) =>
  api.post<AnalysisBatchDetailView>(
    `${BASE}/analysis-batches/${encodeURIComponent(batchId)}/retry`,
    { itemIds: itemIds ?? [] },
  )

// ---------------- CAP-122 知识问答 ----------------

export const createQaSession = (title?: string) =>
  api.post<QaSessionView>(`${BASE}/qa-sessions`, { title })

export const listQaSessions = (includeArchived = false) =>
  api.get<QaSessionView[]>(`${BASE}/qa-sessions${qs({ includeArchived: includeArchived ? 'true' : undefined })}`)

export const getQaSession = (id: string) =>
  api.get<QaSessionView>(`${BASE}/qa-sessions/${encodeURIComponent(id)}`)

export const archiveQaSession = (id: string, archived: boolean) =>
  api.post<QaSessionView>(`${BASE}/qa-sessions/${encodeURIComponent(id)}/archive`, { archived })

export const listQaMessages = (id: string) =>
  api.get<QaMessageView[]>(`${BASE}/qa-sessions/${encodeURIComponent(id)}/messages`)

export const postQaMessage = (id: string, content: string) =>
  api.post<QaPostedMessages>(`${BASE}/qa-sessions/${encodeURIComponent(id)}/messages`, { content })

export const retryQaMessage = (id: string, messageId: string) =>
  api.post<QaMessageView>(
    `${BASE}/qa-sessions/${encodeURIComponent(id)}/messages/${encodeURIComponent(messageId)}/retry`, {})

export const requestQaSummary = (id: string) =>
  api.post<QaSessionView>(`${BASE}/qa-sessions/${encodeURIComponent(id)}/summary`, {})

export const collectQaSummary = (id: string, body: QaCollectRequest) =>
  api.post<Receipt>(`${BASE}/qa-sessions/${encodeURIComponent(id)}/collect`, body)
