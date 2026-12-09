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
 * CAP-119 FR-05：知识条目修订。审核发布后的修订不可改写；变更必须新建草稿修订。
 * needsVerification 表示缺证待核实，发布前必须补足证据。
 */
@Entity
@Table(name = "knowledge_item_revision",
        uniqueConstraints = @UniqueConstraint(name = "uk_knowledge_item_revision_no",
                columnNames = {"item_id", "revision_no"}))
public class KnowledgeItemRevisionEntity {

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "item_id", length = 32, nullable = false)
    private String itemId;

    @Column(name = "revision_no", nullable = false)
    private int revisionNo;

    @Column(length = 500, nullable = false)
    private String title;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String conclusion;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 2_000_000)
    private String applicabilitySummary;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 1_000_000)
    private String effectiveScopeSnapshot;

    @Column(length = 16, nullable = false)
    private String sensitivity = KnowledgeMaterialEntity.SENSITIVITY_RESTRICTED;

    @Column(length = 24, nullable = false)
    private String status = KnowledgeItemStatus.DRAFT;

    @Column(name = "needs_verification", nullable = false)
    private boolean needsVerification = true;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    @Column(name = "upstream_analysis_run_id", length = 32)
    private String upstreamAnalysisRunId;

    /** FR-15：上游分析任务生成草稿时的授权输入修订清单（JSON 数组，留痕用）。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "upstream_input_revision_ids_json", length = 2_000_000)
    private String upstreamInputRevisionIdsJson;

    /** FR-20：对话转草稿的来源问答会话（回溯原消息用，可空）。 */
    @Column(name = "upstream_chat_id", length = 32)
    private String upstreamChatId;

    /** FR-20：对话转草稿选中的消息 seq 清单（JSON 数组，可空）。 */
    @Column(name = "upstream_chat_seqs_json", length = 2000)
    private String upstreamChatSeqsJson;

    private Instant createdAt;
    private Instant submittedAt;

    @Column(name = "reviewed_by", length = 64)
    private String reviewedBy;

    private Instant reviewedAt;

    @Column(name = "review_comment", length = 2000)
    private String reviewComment;

    private Instant publishedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getItemId() { return itemId; }
    public void setItemId(String itemId) { this.itemId = itemId; }
    public int getRevisionNo() { return revisionNo; }
    public void setRevisionNo(int revisionNo) { this.revisionNo = revisionNo; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getConclusion() { return conclusion; }
    public void setConclusion(String conclusion) { this.conclusion = conclusion; }
    public String getApplicabilitySummary() { return applicabilitySummary; }
    public void setApplicabilitySummary(String applicabilitySummary) { this.applicabilitySummary = applicabilitySummary; }
    public String getEffectiveScopeSnapshot() { return effectiveScopeSnapshot; }
    public void setEffectiveScopeSnapshot(String effectiveScopeSnapshot) { this.effectiveScopeSnapshot = effectiveScopeSnapshot; }
    public String getSensitivity() { return sensitivity; }
    public void setSensitivity(String sensitivity) { this.sensitivity = sensitivity; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public boolean isNeedsVerification() { return needsVerification; }
    public void setNeedsVerification(boolean needsVerification) { this.needsVerification = needsVerification; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public String getUpstreamAnalysisRunId() { return upstreamAnalysisRunId; }
    public void setUpstreamAnalysisRunId(String upstreamAnalysisRunId) { this.upstreamAnalysisRunId = upstreamAnalysisRunId; }
    public String getUpstreamInputRevisionIdsJson() { return upstreamInputRevisionIdsJson; }
    public void setUpstreamInputRevisionIdsJson(String upstreamInputRevisionIdsJson) { this.upstreamInputRevisionIdsJson = upstreamInputRevisionIdsJson; }
    public String getUpstreamChatId() { return upstreamChatId; }
    public void setUpstreamChatId(String upstreamChatId) { this.upstreamChatId = upstreamChatId; }
    public String getUpstreamChatSeqsJson() { return upstreamChatSeqsJson; }
    public void setUpstreamChatSeqsJson(String upstreamChatSeqsJson) { this.upstreamChatSeqsJson = upstreamChatSeqsJson; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getSubmittedAt() { return submittedAt; }
    public void setSubmittedAt(Instant submittedAt) { this.submittedAt = submittedAt; }
    public String getReviewedBy() { return reviewedBy; }
    public void setReviewedBy(String reviewedBy) { this.reviewedBy = reviewedBy; }
    public Instant getReviewedAt() { return reviewedAt; }
    public void setReviewedAt(Instant reviewedAt) { this.reviewedAt = reviewedAt; }
    public String getReviewComment() { return reviewComment; }
    public void setReviewComment(String reviewComment) { this.reviewComment = reviewComment; }
    public Instant getPublishedAt() { return publishedAt; }
    public void setPublishedAt(Instant publishedAt) { this.publishedAt = publishedAt; }
}
