package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * kb_revision_applicability 表：修订级适用性明细（CAP-117 FR-08）——mode=SPECIFIED 时逐行
 * 声明适用实体+版本；version_id 为空 = 该实体全版本适用。GENERAL/UNKNOWN 模式无明细行。
 */
@Entity
@Table(name = "kb_revision_applicability",
        indexes = {
                @Index(name = "idx_kb_ra_revision", columnList = "revision_id"),
                @Index(name = "idx_kb_ra_entity", columnList = "entity_id")
        })
public class KnowledgeRevisionApplicability {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 逻辑外键 → kb_document_revisions.id */
    @Column(name = "revision_id", nullable = false)
    private Long revisionId;

    /** 逻辑外键 → kb_entities.id */
    @Column(name = "entity_id", nullable = false)
    private Long entityId;

    /** 逻辑外键 → kb_entity_versions.id；null = 该实体全版本适用 */
    @Column(name = "version_id")
    private Long versionId;

    @Column(name = "created_at")
    private Instant createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getRevisionId() { return revisionId; }
    public void setRevisionId(Long revisionId) { this.revisionId = revisionId; }
    public Long getEntityId() { return entityId; }
    public void setEntityId(Long entityId) { this.entityId = entityId; }
    public Long getVersionId() { return versionId; }
    public void setVersionId(Long versionId) { this.versionId = versionId; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
