package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * CAP-119 FR-11 分析任务（运行）：把一次选链固化为不可变快照——选中的双维分类、
 * 模板与版本、授权输入修订清单与选链来源。步骤快照落 {@link KnowledgeAnalysisStepRunEntity}。
 *
 * <p>重新选链基于同一修订创建新运行，历史运行不覆盖。BASIC 模式不创建运行
 * （仅基础解析），选链记录仍写到资料修订与提交记录。</p>
 */
@Entity
@Table(name = "knowledge_analysis_run",
        indexes = {
                @Index(name = "ix_knowledge_analysis_run_revision", columnList = "revision_id"),
                @Index(name = "ix_knowledge_analysis_run_material", columnList = "material_id"),
                @Index(name = "ix_knowledge_analysis_run_submission", columnList = "submission_id")
        })
public class KnowledgeAnalysisRunEntity {

    public static final String MODE_TEMPLATE = "TEMPLATE";
    public static final String MODE_BASIC = "BASIC";

    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_AUTO = "AUTO";
    public static final String SOURCE_RESELECT = "RESELECT";
    /** FR-16 模板试跑：同步执行样本输入，不进入资料修订的分析历史。 */
    public static final String SOURCE_TRIAL = "TRIAL";
    /** FR-19 批量分析：批次内逐项创建的分析运行。 */
    public static final String SOURCE_BATCH = "BATCH";

    /** M2 只固化任务；顺序执行与失败恢复在 FR-12。 */
    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_SKIPPED = "SKIPPED";

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "material_id", length = 32, nullable = false)
    private String materialId;

    @Column(name = "revision_id", length = 32, nullable = false)
    private String revisionId;

    /** 触发本次运行的接收记录；重新选链为空。 */
    @Column(name = "submission_id", length = 32)
    private String submissionId;

    @Column(length = 16, nullable = false)
    private String mode;

    @Column(name = "template_id", length = 32)
    private String templateId;

    @Column(name = "template_key", length = 128)
    private String templateKey;

    @Column(name = "template_version")
    private Integer templateVersion;

    @Column(name = "template_version_id", length = 32)
    private String templateVersionId;

    /** 选链时固化的双维分类（JSON 数组），不随修订后续变更漂移。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "business_domains_json", length = 16_777_216)
    private String businessDomainsJson;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "content_types_json", length = 16_777_216)
    private String contentTypesJson;

    /** 授权输入修订清单（JSON 数组）；M2 为单个本修订，多资料在 FR-14 扩展。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "input_revision_ids_json", length = 16_777_216)
    private String inputRevisionIdsJson;

    @Column(name = "selection_source", length = 16, nullable = false)
    private String selectionSource;

    @Column(length = 16, nullable = false)
    private String status = STATUS_QUEUED;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String error;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    private Instant createdAt;
    private Instant startedAt;
    private Instant finishedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getMaterialId() { return materialId; }
    public void setMaterialId(String materialId) { this.materialId = materialId; }
    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }
    public String getSubmissionId() { return submissionId; }
    public void setSubmissionId(String submissionId) { this.submissionId = submissionId; }
    public String getMode() { return mode; }
    public void setMode(String mode) { this.mode = mode; }
    public String getTemplateId() { return templateId; }
    public void setTemplateId(String templateId) { this.templateId = templateId; }
    public String getTemplateKey() { return templateKey; }
    public void setTemplateKey(String templateKey) { this.templateKey = templateKey; }
    public Integer getTemplateVersion() { return templateVersion; }
    public void setTemplateVersion(Integer templateVersion) { this.templateVersion = templateVersion; }
    public String getTemplateVersionId() { return templateVersionId; }
    public void setTemplateVersionId(String templateVersionId) { this.templateVersionId = templateVersionId; }
    public String getBusinessDomainsJson() { return businessDomainsJson; }
    public void setBusinessDomainsJson(String businessDomainsJson) { this.businessDomainsJson = businessDomainsJson; }
    public String getContentTypesJson() { return contentTypesJson; }
    public void setContentTypesJson(String contentTypesJson) { this.contentTypesJson = contentTypesJson; }
    public String getInputRevisionIdsJson() { return inputRevisionIdsJson; }
    public void setInputRevisionIdsJson(String inputRevisionIdsJson) { this.inputRevisionIdsJson = inputRevisionIdsJson; }
    public String getSelectionSource() { return selectionSource; }
    public void setSelectionSource(String selectionSource) { this.selectionSource = selectionSource; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }
}
