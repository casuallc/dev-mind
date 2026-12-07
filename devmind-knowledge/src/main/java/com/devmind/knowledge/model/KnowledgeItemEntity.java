package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * CAP-119 FR-05：知识条目身份。条目只承载生命周期与当前发布修订指针；
 * 结论、分类、适用性与证据都在 {@link KnowledgeItemRevisionEntity} 上按修订积累。
 */
@Entity
@Table(name = "knowledge_item")
public class KnowledgeItemEntity {

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "primary_domain_code", length = 32)
    private String primaryDomainCode;

    @Column(name = "primary_content_type_code", length = 32)
    private String primaryContentTypeCode;

    @Column(length = 24, nullable = false)
    private String status = KnowledgeItemStatus.DRAFT;

    @Column(name = "current_published_revision_id", length = 32)
    private String currentPublishedRevisionId;

    @Column(name = "latest_revision_no", nullable = false)
    private int latestRevisionNo;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    private Instant createdAt;
    private Instant updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getPrimaryDomainCode() { return primaryDomainCode; }
    public void setPrimaryDomainCode(String primaryDomainCode) { this.primaryDomainCode = primaryDomainCode; }
    public String getPrimaryContentTypeCode() { return primaryContentTypeCode; }
    public void setPrimaryContentTypeCode(String primaryContentTypeCode) { this.primaryContentTypeCode = primaryContentTypeCode; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getCurrentPublishedRevisionId() { return currentPublishedRevisionId; }
    public void setCurrentPublishedRevisionId(String currentPublishedRevisionId) { this.currentPublishedRevisionId = currentPublishedRevisionId; }
    public int getLatestRevisionNo() { return latestRevisionNo; }
    public void setLatestRevisionNo(int latestRevisionNo) { this.latestRevisionNo = latestRevisionNo; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
