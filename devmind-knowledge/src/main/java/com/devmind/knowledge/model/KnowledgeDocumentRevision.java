package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * kb_document_revisions 表：文档修订（CAP-117 FR-06）——每次修订为完整一份正文
 *（content_markdown 整篇存储，不做切分/向量化），修订间互不覆盖、历史原文可回读。
 */
@Entity
@Table(name = "kb_document_revisions",
        uniqueConstraints = @UniqueConstraint(columnNames = {"document_id", "revision_seq"}))
public class KnowledgeDocumentRevision {

    public static final String PARSE_PENDING = "PENDING";
    public static final String PARSE_SUCCESS = "SUCCESS";
    public static final String PARSE_FAILED = "FAILED";

    /** 适用性模式（FR-08）：GENERAL 全版本通用 / UNKNOWN 未知（≠通用，消费侧显式降级） / SPECIFIED 指定实体+版本 */
    public static final String APP_GENERAL = "GENERAL";
    public static final String APP_UNKNOWN = "UNKNOWN";
    public static final String APP_SPECIFIED = "SPECIFIED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 逻辑外键 → kb_documents.id */
    @Column(name = "document_id", nullable = false)
    private Long documentId;

    /** 修订序号（文档内单调递增，revision_seq 避 H2 保留字） */
    @Column(name = "revision_seq", nullable = false)
    private Integer revisionSeq;

    /** 修订标签展示用（如 V1.0、V1.1），唯一性由 (document_id, revision_seq) 保证 */
    @Column(name = "revision_label", length = 32)
    private String revisionLabel;

    /** 完整正文 Markdown（整篇不分块） */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "content_markdown", length = 16_777_216)
    private String contentMarkdown;

    /** 原始文件 → attachments.id（发布时由 PRIVATE 转 SHARED） */
    @Column(name = "source_attachment_id", length = 32)
    private String sourceAttachmentId;

    @Column(name = "source_file_name", length = 255)
    private String sourceFileName;

    @Column(name = "source_sha256", length = 64)
    private String sourceSha256;

    @Column(name = "parse_status", length = 16, nullable = false)
    @ColumnDefault("'PENDING'")
    private String parseStatus = PARSE_PENDING;

    @Column(name = "parse_error", length = 1024)
    private String parseError;

    @Column(name = "applicability_mode", length = 16, nullable = false)
    @ColumnDefault("'GENERAL'")
    private String applicabilityMode = APP_GENERAL;

    /** 本修订变更说明 */
    @Column(name = "change_note", length = 512)
    private String changeNote;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    @Column(name = "created_at")
    private Instant createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getDocumentId() { return documentId; }
    public void setDocumentId(Long documentId) { this.documentId = documentId; }
    public Integer getRevisionSeq() { return revisionSeq; }
    public void setRevisionSeq(Integer revisionSeq) { this.revisionSeq = revisionSeq; }
    public String getRevisionLabel() { return revisionLabel; }
    public void setRevisionLabel(String revisionLabel) { this.revisionLabel = revisionLabel; }
    public String getContentMarkdown() { return contentMarkdown; }
    public void setContentMarkdown(String contentMarkdown) { this.contentMarkdown = contentMarkdown; }
    public String getSourceAttachmentId() { return sourceAttachmentId; }
    public void setSourceAttachmentId(String sourceAttachmentId) { this.sourceAttachmentId = sourceAttachmentId; }
    public String getSourceFileName() { return sourceFileName; }
    public void setSourceFileName(String sourceFileName) { this.sourceFileName = sourceFileName; }
    public String getSourceSha256() { return sourceSha256; }
    public void setSourceSha256(String sourceSha256) { this.sourceSha256 = sourceSha256; }
    public String getParseStatus() { return parseStatus; }
    public void setParseStatus(String parseStatus) { this.parseStatus = parseStatus; }
    public String getParseError() { return parseError; }
    public void setParseError(String parseError) { this.parseError = parseError; }
    public String getApplicabilityMode() { return applicabilityMode; }
    public void setApplicabilityMode(String applicabilityMode) { this.applicabilityMode = applicabilityMode; }
    public String getChangeNote() { return changeNote; }
    public void setChangeNote(String changeNote) { this.changeNote = changeNote; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
