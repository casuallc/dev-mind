package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * CAP-119 FR-01/FR-08：统一接收网关的接收记录（inbox）。
 * {@code (source_instance_id, submission_key)} 唯一 = 同来源身份幂等键；
 * 请求指纹用于区分“同键重试”与“同键异请求”。
 */
@Entity
@Table(name = "knowledge_submission",
        uniqueConstraints = @UniqueConstraint(name = "uk_knowledge_submission_key",
                columnNames = {"source_instance_id", "submission_key"}))
public class KnowledgeSubmissionEntity {

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "source_instance_id", length = 32, nullable = false)
    private String sourceInstanceId;

    @Column(name = "submission_key", length = 128, nullable = false)
    private String submissionKey;

    @Column(name = "request_fingerprint", length = 64, nullable = false)
    private String requestFingerprint;

    @Column(name = "protocol_version", length = 16, nullable = false)
    private String protocolVersion;

    @Column(name = "source_record_id", length = 128, nullable = false)
    private String sourceRecordId;

    @Column(name = "source_revision", length = 128)
    private String sourceRevision;

    @Column(name = "content_digest", length = 64)
    private String contentDigest;

    @Column(name = "submitted_by", length = 64)
    private String submittedBy;

    /** 接收时的访问范围快照（accessMode/sensitivity/projectId/grant 摘要）。 */
    @Column(name = "access_scope_snapshot", length = 1000)
    private String accessScopeSnapshot;

    @Column(length = 24, nullable = false)
    private String status = STATUS_RECEIVED;

    @Column(name = "material_id", length = 32)
    private String materialId;

    @Column(name = "revision_id", length = 32)
    private String revisionId;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String error;

    /** FR-11 本次提交的实际选链记录（与资料修订分开保存：同一修订可被多次提交选择不同链）。 */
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

    @Column(name = "analysis_run_id", length = 32)
    private String analysisRunId;

    private Instant receivedAt;
    private Instant decidedAt;

    public static final String STATUS_RECEIVED = "RECEIVED";
    public static final String STATUS_REGISTERED = "REGISTERED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_ANOMALY = "ANOMALY";

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getSourceInstanceId() { return sourceInstanceId; }
    public void setSourceInstanceId(String sourceInstanceId) { this.sourceInstanceId = sourceInstanceId; }
    public String getSubmissionKey() { return submissionKey; }
    public void setSubmissionKey(String submissionKey) { this.submissionKey = submissionKey; }
    public String getRequestFingerprint() { return requestFingerprint; }
    public void setRequestFingerprint(String requestFingerprint) { this.requestFingerprint = requestFingerprint; }
    public String getProtocolVersion() { return protocolVersion; }
    public void setProtocolVersion(String protocolVersion) { this.protocolVersion = protocolVersion; }
    public String getSourceRecordId() { return sourceRecordId; }
    public void setSourceRecordId(String sourceRecordId) { this.sourceRecordId = sourceRecordId; }
    public String getSourceRevision() { return sourceRevision; }
    public void setSourceRevision(String sourceRevision) { this.sourceRevision = sourceRevision; }
    public String getContentDigest() { return contentDigest; }
    public void setContentDigest(String contentDigest) { this.contentDigest = contentDigest; }
    public String getSubmittedBy() { return submittedBy; }
    public void setSubmittedBy(String submittedBy) { this.submittedBy = submittedBy; }
    public String getAccessScopeSnapshot() { return accessScopeSnapshot; }
    public void setAccessScopeSnapshot(String accessScopeSnapshot) { this.accessScopeSnapshot = accessScopeSnapshot; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getMaterialId() { return materialId; }
    public void setMaterialId(String materialId) { this.materialId = materialId; }
    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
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
    public Instant getReceivedAt() { return receivedAt; }
    public void setReceivedAt(Instant receivedAt) { this.receivedAt = receivedAt; }
    public Instant getDecidedAt() { return decidedAt; }
    public void setDecidedAt(Instant decidedAt) { this.decidedAt = decidedAt; }
}
