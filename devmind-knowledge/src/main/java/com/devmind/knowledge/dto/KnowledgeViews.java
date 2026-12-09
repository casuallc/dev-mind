package com.devmind.knowledge.dto;

import java.time.Instant;
import java.util.List;

/** CAP-119 M0 对外视图（REST/前端共用）；时间由全局 JacksonConfig 统一格式化。 */
public final class KnowledgeViews {

    private KnowledgeViews() {
    }

    public record ClassificationView(String code, String name) {
    }

    public record ClassificationsView(List<ClassificationView> businessDomains,
                                      List<ClassificationView> contentTypes) {
    }

    public record ClassificationSelection(String code, String valueSource, boolean primary) {
    }

    /** 接收回执：原件、资料修订与接收记录可靠登记后才返回。replay=true 表示幂等重放。 */
    public record ReceiptView(String submissionId, String sourceInstanceId, String sourceRecordId,
                              String materialId, String revisionId, int revisionNo,
                              String sourceRevision, String status, String parseStatus,
                              boolean replay, String analysisMode, String analysisTemplateKey,
                              Integer analysisTemplateVersion, String analysisRunId) {
    }

    public record SubmissionView(String id, String sourceInstanceId, String submissionKey,
                                 String protocolVersion, String sourceRecordId, String sourceRevision,
                                 String contentDigest, String submittedBy, String status,
                                 String materialId, String revisionId, String error,
                                 Instant receivedAt, Instant decidedAt,
                                 String analysisMode, String analysisTemplateKey,
                                 Integer analysisTemplateVersion, String analysisRunId) {
    }

    public record RevisionView(String id, String materialId, int revisionNo, String sourceRevision,
                               String contentDigest, String title, String format,
                               String sourceLocation, String parseStatus,
                               boolean businessDomainPending, boolean contentTypePending,
                               String attachmentId, String sourceFieldsJson,
                               Instant collectedAt, Instant createdAt,
                               List<ClassificationSelection> businessDomains,
                               List<ClassificationSelection> contentTypes,
                               String analysisMode, String analysisTemplateId,
                               String analysisTemplateKey, Integer analysisTemplateVersion,
                               String analysisTemplateVersionId, String analysisRunId) {
    }

    public record MaterialView(String id, String sourceInstanceId, String sourceRecordId,
                               String maintainer, String accessMode, String sensitivity,
                               String projectId, String status, String title, int latestRevisionNo,
                               String parseStatus, List<ClassificationSelection> businessDomains,
                               List<ClassificationSelection> contentTypes,
                               Instant createdAt, Instant updatedAt) {
    }

    public record MaterialDetailView(MaterialView material, List<RevisionView> revisions) {
    }

    public record ArtifactView(String id, String revisionId, String artifactType, String status,
                               int attemptCount, String error, String body, Instant createdAt,
                               Instant updatedAt) {
    }

    public record SectionRefView(String ref, String label, String kind, int start, int end) {
    }

    public record OutlineView(String revisionId, String artifactId, String status,
                              List<SectionRefView> sections) {
    }

    public record SectionView(String revisionId, String artifactId, String ref, String label,
                              String kind, int start, int end, int offset, String body,
                              int returnedChars, int totalChars, boolean truncated,
                              Integer nextOffset) {
    }

    public record AnomalyView(Long id, String sourceInstanceId, String sourceRecordId,
                              String sourceRevision, String existingRevisionId, String incomingDigest,
                              String details, String status, Instant createdAt, Instant resolvedAt,
                              String resolvedBy) {
    }

    public record GrantView(Long id, String materialId, String subjectType, String subjectId,
                            String permission, String grantedBy, Instant createdAt) {
    }

    public record SearchHitView(String kind, String materialId, String revisionId, String itemId,
                                String itemRevisionId, String title, String materialTitle,
                                String snippet, String sourceLocation, String parseStatus,
                                List<ClassificationSelection> businessDomains,
                                List<ClassificationSelection> contentTypes,
                                String applicabilitySummary) {
    }

    public record SearchResultView(String keyword, List<SearchHitView> hits, int total, boolean limited) {
    }

    /**
     * FR-21 组合检索筛选：与关键字 AND 组合。kind=MATERIAL/ITEM（空=两者）；
     * domain/contentType 匹配修订分类编码；product/version/env 只匹配条目适用性
     * 明细（资料未规范化适用性，带此过滤时资料命中不参与，未知不等于通用）；
     * sourceId 只作用于资料命中；status 资料取 ACTIVE/ARCHIVED、条目取
     * DRAFT/PENDING_REVIEW/PUBLISHED/ARCHIVED（空=ACTIVE/PUBLISHED 各自默认）。
     */
    public record SearchFilters(String kind, String domain, String contentType, String product,
                                String version, String env, String sourceId, String status) {

        public boolean anySet() {
            return !isBlank(kind) || !isBlank(domain) || !isBlank(contentType)
                    || !isBlank(product) || !isBlank(version) || !isBlank(env)
                    || !isBlank(sourceId) || !isBlank(status);
        }

        public boolean applicabilityFilterSet() {
            return !isBlank(product) || !isBlank(version) || !isBlank(env);
        }

        private static boolean isBlank(String s) {
            return s == null || s.isBlank();
        }
    }

    public record ParseRunView(ReceiptView receipt, ArtifactView artifact) {
    }

    // ---------------- 采集插件与来源实例（FR-07） ----------------

    public record ConfigFieldView(String key, String label, String type, boolean required,
                                  String defaultValue, String placeholder, List<String> options) {
    }

    public record PluginView(String pluginId, String version, boolean supportsCollect,
                             List<ConfigFieldView> configSchema) {
    }

    /** configJson 已脱敏（secret 字段只回掩码），hasSecrets 标记是否存在已存密文。 */
    public record SourceInstanceView(String id, String pluginId, String pluginVersion,
                                     String sourceKey, String name, String status,
                                     String triggerMode, String maintainer, Integer configVersion,
                                     String syncCursor, String defaultAccessMode,
                                     String defaultSensitivity, String projectId,
                                     String mappingJson, String configJson, boolean hasSecrets,
                                     Instant createdAt, Instant updatedAt) {
    }

    public record SourceTestView(boolean ok, String message) {
    }

    public record SourcePreviewItemView(String sourceRecordId, String sourceRevision, String title,
                                        String format, Instant sourceUpdatedAt) {
    }

    public record SourcePreviewView(List<SourcePreviewItemView> items, boolean limited, String message) {
    }

    public record SourceRunItemView(String sourceRecordId, String title, String status,
                                    String submissionId, String revisionId, String error) {
    }

    public record SourceRunView(String id, String sourceInstanceId, String triggerMode,
                                String status, String cursorBefore, String cursorAfter,
                                int totalCount, int receivedCount, int replayCount, int failedCount,
                                String error, String taskId, String createdBy,
                                Instant startedAt, Instant finishedAt,
                                List<SourceRunItemView> items) {
    }

    // ---------------- 知识条目（FR-05） ----------------

    public record ItemView(String id, String title, String status, String sensitivity,
                           int latestRevisionNo, String currentPublishedRevisionId,
                           String primaryBusinessDomain, String primaryContentType,
                           boolean needsVerification, boolean evidenceStale,
                           String createdBy, Instant createdAt, Instant updatedAt) {
    }

    public record ItemDetailView(ItemView item, List<ItemRevisionView> revisions) {
    }

    public record ItemEvidenceView(Long id, String materialRevisionId, String artifactId,
                                   String locatorType, String locator, String quote,
                                   String createdBy, Instant createdAt) {
    }

    public record ApplicabilityView(Long id, String dimension, String operator, String value,
                                    String startValue, String endValue, String unit, Long evidenceId,
                                    boolean confirmed, String confirmedBy, Instant confirmedAt) {
    }

    /** evidenceVisible=false 表示仅结论授权可见，证据与原文位置按来源资料实时鉴权。 */
    public record ItemRevisionView(String id, String itemId, int revisionNo, String title,
                                   String conclusion, String applicabilitySummary, String status,
                                   String sensitivity, boolean needsVerification,
                                   String effectiveScopeSnapshot, boolean evidenceStale,
                                   boolean evidenceVisible, List<ItemEvidenceView> evidence,
                                   List<ApplicabilityView> applicability,
                                   List<ClassificationSelection> businessDomains,
                                   List<ClassificationSelection> contentTypes,
                                   String primaryBusinessDomain, String primaryContentType,
                                   String createdBy, Instant createdAt, Instant submittedAt,
                                   String reviewedBy, Instant reviewedAt, String reviewComment,
                                   Instant publishedAt, String upstreamAnalysisRunId,
                                   List<String> upstreamInputRevisionIds,
                                   String upstreamChatId, List<Long> upstreamChatSeqs) {
    }

    public record ItemGrantView(Long id, String itemRevisionId, String subjectType, String subjectId,
                                String status, String grantedBy, Instant createdAt,
                                String revokedBy, Instant revokedAt, String revokeReason) {
    }

    public record RelationView(Long id, String sourceItemRevisionId, String targetItemRevisionId,
                               String relationType, String status, Long sourceEvidenceId,
                               Long targetEvidenceId, String proposedBy, Instant createdAt,
                               String confirmedBy, Instant confirmedAt, String comment) {
    }
}
