package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.hibernate.annotations.ColumnDefault;

import java.time.Instant;

/**
 * kb_documents 表：知识文档（CAP-117 FR-05）——一篇完整文档为知识主体（不切分不向量化）。
 * 生命周期 DRAFT→PENDING_REVIEW→ACTIVE↔DISABLED→ARCHIVED（FR-09）。
 */
@Entity
@Table(name = "kb_documents",
        indexes = {
                @Index(name = "idx_kb_documents_domain", columnList = "domain_id"),
                @Index(name = "idx_kb_documents_status", columnList = "status"),
                @Index(name = "idx_kb_documents_author", columnList = "author")
        })
public class KnowledgeDocument {

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_PENDING_REVIEW = "PENDING_REVIEW";
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_DISABLED = "DISABLED";
    public static final String STATUS_ARCHIVED = "ARCHIVED";

    public static final String QUALITY_UNREVIEWED = "UNREVIEWED";
    public static final String QUALITY_VERIFIED = "VERIFIED";
    public static final String QUALITY_NEEDS_IMPROVEMENT = "NEEDS_IMPROVEMENT";
    public static final String QUALITY_OUTDATED = "OUTDATED";

    /** 文档类型：SOP 标准流程 / GUIDE 指南 / REFERENCE 参考 / FAQ 常见问题 / CASE 案例 / OTHER 其他 */
    public static final String TYPE_OTHER = "OTHER";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 逻辑外键 → kb_domains.id */
    @Column(name = "domain_id", nullable = false)
    private Long domainId;

    @Column(name = "title", length = 200, nullable = false)
    private String title;

    @Column(name = "summary", length = 1024)
    private String summary;

    @Column(name = "doc_type", length = 32, nullable = false)
    @ColumnDefault("'OTHER'")
    private String docType = TYPE_OTHER;

    @Column(name = "status", length = 16, nullable = false)
    @ColumnDefault("'DRAFT'")
    private String status = STATUS_DRAFT;

    @Column(name = "quality_status", length = 24, nullable = false)
    @ColumnDefault("'UNREVIEWED'")
    private String qualityStatus = QUALITY_UNREVIEWED;

    @Column(name = "author", length = 64)
    private String author;

    /** 当前生效修订 → kb_document_revisions.id */
    @Column(name = "current_revision_id")
    private Long currentRevisionId;

    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(name = "created_at")
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getDomainId() { return domainId; }
    public void setDomainId(Long domainId) { this.domainId = domainId; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }
    public String getDocType() { return docType; }
    public void setDocType(String docType) { this.docType = docType; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getQualityStatus() { return qualityStatus; }
    public void setQualityStatus(String qualityStatus) { this.qualityStatus = qualityStatus; }
    public String getAuthor() { return author; }
    public void setAuthor(String author) { this.author = author; }
    public Long getCurrentRevisionId() { return currentRevisionId; }
    public void setCurrentRevisionId(Long currentRevisionId) { this.currentRevisionId = currentRevisionId; }
    public Instant getPublishedAt() { return publishedAt; }
    public void setPublishedAt(Instant publishedAt) { this.publishedAt = publishedAt; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
