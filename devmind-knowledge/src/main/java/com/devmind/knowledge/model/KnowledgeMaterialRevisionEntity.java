package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * CAP-119 FR-02/FR-08：资料修订。内容摘要普通索引（不唯一，允许 A→B→A 的历史复用）；
 * 本地修订号与可靠源修订号分别唯一。解析状态与双维待确认标记在此。
 */
@Entity
@Table(name = "knowledge_material_revision",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_knowledge_revision_no",
                        columnNames = {"material_id", "revision_no"}),
                @UniqueConstraint(name = "uk_knowledge_revision_source",
                        columnNames = {"material_id", "source_revision"})
        },
        indexes = @Index(name = "ix_knowledge_revision_digest", columnList = "material_id, content_digest"))
public class KnowledgeMaterialRevisionEntity {

    public static final String PARSE_PENDING = "PENDING";
    public static final String PARSE_PARSED = "PARSED";
    public static final String PARSE_PARTIAL = "PARTIAL";
    public static final String PARSE_FAILED = "FAILED";

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "material_id", length = 32, nullable = false)
    private String materialId;

    @Column(name = "revision_no", nullable = false)
    private int revisionNo;

    @Column(name = "source_revision", length = 128)
    private String sourceRevision;

    @Column(name = "content_digest", length = 64, nullable = false)
    private String contentDigest;

    @Column(name = "attachment_id", length = 64)
    private String attachmentId;

    /** 结构化记录与文本的收集快照；文件原件此字段存提取前的说明/可空。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String contentSnapshot;

    @Column(length = 500, nullable = false)
    private String title;

    @Column(name = "content_format", length = 16, nullable = false)
    private String format;

    @Column(name = "source_location", length = 1000)
    private String sourceLocation;

    @Column(name = "source_url", length = 1000)
    private String sourceUrl;

    @Column(name = "source_updated_at")
    private Instant sourceUpdatedAt;

    @Column(length = 1000)
    private String tags;

    private Instant collectedAt;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String sourceFieldsJson;

    @Column(name = "parse_status", length = 16, nullable = false)
    private String parseStatus = PARSE_PENDING;

    @Column(name = "business_domain_pending", nullable = false)
    private boolean businessDomainPending = true;

    @Column(name = "content_type_pending", nullable = false)
    private boolean contentTypePending = true;

    /** FR-11 实际选链记录：BASIC（仅基础解析）或 TEMPLATE（选中已发布模板版本）。 */
    @Column(name = "analysis_mode", length = 16)
    private String analysisMode;

    @Column(name = "analysis_template_id", length = 32)
    private String analysisTemplateId;

    @Column(name = "analysis_template_key", length = 128)
    private String analysisTemplateKey;

    @Column(name = "analysis_template_version")
    private Integer analysisTemplateVersion;

    @Column(name = "analysis_template_version_id", length = 32)
    private String analysisTemplateVersionId;

    /** 最近一次选链创建的任务；BASIC 或未选链为空。重新选链只更新此指针，历史运行保留。 */
    @Column(name = "analysis_run_id", length = 32)
    private String analysisRunId;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    private Instant createdAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getMaterialId() { return materialId; }
    public void setMaterialId(String materialId) { this.materialId = materialId; }
    public int getRevisionNo() { return revisionNo; }
    public void setRevisionNo(int revisionNo) { this.revisionNo = revisionNo; }
    public String getSourceRevision() { return sourceRevision; }
    public void setSourceRevision(String sourceRevision) { this.sourceRevision = sourceRevision; }
    public String getContentDigest() { return contentDigest; }
    public void setContentDigest(String contentDigest) { this.contentDigest = contentDigest; }
    public String getAttachmentId() { return attachmentId; }
    public void setAttachmentId(String attachmentId) { this.attachmentId = attachmentId; }
    public String getContentSnapshot() { return contentSnapshot; }
    public void setContentSnapshot(String contentSnapshot) { this.contentSnapshot = contentSnapshot; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getFormat() { return format; }
    public void setFormat(String format) { this.format = format; }
    public String getSourceLocation() { return sourceLocation; }
    public void setSourceLocation(String sourceLocation) { this.sourceLocation = sourceLocation; }
    public String getSourceUrl() { return sourceUrl; }
    public void setSourceUrl(String sourceUrl) { this.sourceUrl = sourceUrl; }
    public Instant getSourceUpdatedAt() { return sourceUpdatedAt; }
    public void setSourceUpdatedAt(Instant sourceUpdatedAt) { this.sourceUpdatedAt = sourceUpdatedAt; }
    public String getTags() { return tags; }
    public void setTags(String tags) { this.tags = tags; }
    public Instant getCollectedAt() { return collectedAt; }
    public void setCollectedAt(Instant collectedAt) { this.collectedAt = collectedAt; }
    public String getSourceFieldsJson() { return sourceFieldsJson; }
    public void setSourceFieldsJson(String sourceFieldsJson) { this.sourceFieldsJson = sourceFieldsJson; }
    public String getParseStatus() { return parseStatus; }
    public void setParseStatus(String parseStatus) { this.parseStatus = parseStatus; }
    public boolean isBusinessDomainPending() { return businessDomainPending; }
    public void setBusinessDomainPending(boolean businessDomainPending) { this.businessDomainPending = businessDomainPending; }
    public boolean isContentTypePending() { return contentTypePending; }
    public void setContentTypePending(boolean contentTypePending) { this.contentTypePending = contentTypePending; }
    public String getAnalysisMode() { return analysisMode; }
    public void setAnalysisMode(String analysisMode) { this.analysisMode = analysisMode; }
    public String getAnalysisTemplateId() { return analysisTemplateId; }
    public void setAnalysisTemplateId(String analysisTemplateId) { this.analysisTemplateId = analysisTemplateId; }
    public String getAnalysisTemplateKey() { return analysisTemplateKey; }
    public void setAnalysisTemplateKey(String analysisTemplateKey) { this.analysisTemplateKey = analysisTemplateKey; }
    public Integer getAnalysisTemplateVersion() { return analysisTemplateVersion; }
    public void setAnalysisTemplateVersion(Integer analysisTemplateVersion) {
        this.analysisTemplateVersion = analysisTemplateVersion;
    }
    public String getAnalysisTemplateVersionId() { return analysisTemplateVersionId; }
    public void setAnalysisTemplateVersionId(String analysisTemplateVersionId) {
        this.analysisTemplateVersionId = analysisTemplateVersionId;
    }
    public String getAnalysisRunId() { return analysisRunId; }
    public void setAnalysisRunId(String analysisRunId) { this.analysisRunId = analysisRunId; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
