package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * CAP-119 FR-05：条目关系。重复、补充、并存、替代、冲突均保留双方证据；
 * 替代等结论由审核人确认（PROPOSED → CONFIRMED/REJECTED）。
 */
@Entity
@Table(name = "knowledge_relation")
public class KnowledgeRelationEntity {

    public static final String STATUS_PROPOSED = "PROPOSED";
    public static final String STATUS_CONFIRMED = "CONFIRMED";
    public static final String STATUS_REJECTED = "REJECTED";

    public static final String TYPE_DUPLICATE = "DUPLICATE";
    public static final String TYPE_SUPPLEMENT = "SUPPLEMENT";
    public static final String TYPE_PARALLEL = "PARALLEL";
    public static final String TYPE_SUPERSEDE = "SUPERSEDE";
    public static final String TYPE_CONFLICT = "CONFLICT";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "source_item_revision_id", length = 32, nullable = false)
    private String sourceItemRevisionId;

    @Column(name = "target_item_revision_id", length = 32, nullable = false)
    private String targetItemRevisionId;

    @Column(name = "relation_type", length = 16, nullable = false)
    private String relationType;

    @Column(length = 16, nullable = false)
    private String status = STATUS_PROPOSED;

    @Column(name = "source_evidence_id")
    private Long sourceEvidenceId;

    @Column(name = "target_evidence_id")
    private Long targetEvidenceId;

    @Column(name = "proposed_by", length = 64)
    private String proposedBy;

    @Column(name = "created_at")
    private Instant createdAt;

    @Column(name = "confirmed_by", length = 64)
    private String confirmedBy;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    @Column(length = 1000)
    private String comment;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getSourceItemRevisionId() { return sourceItemRevisionId; }
    public void setSourceItemRevisionId(String sourceItemRevisionId) { this.sourceItemRevisionId = sourceItemRevisionId; }
    public String getTargetItemRevisionId() { return targetItemRevisionId; }
    public void setTargetItemRevisionId(String targetItemRevisionId) { this.targetItemRevisionId = targetItemRevisionId; }
    public String getRelationType() { return relationType; }
    public void setRelationType(String relationType) { this.relationType = relationType; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Long getSourceEvidenceId() { return sourceEvidenceId; }
    public void setSourceEvidenceId(Long sourceEvidenceId) { this.sourceEvidenceId = sourceEvidenceId; }
    public Long getTargetEvidenceId() { return targetEvidenceId; }
    public void setTargetEvidenceId(Long targetEvidenceId) { this.targetEvidenceId = targetEvidenceId; }
    public String getProposedBy() { return proposedBy; }
    public void setProposedBy(String proposedBy) { this.proposedBy = proposedBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public String getConfirmedBy() { return confirmedBy; }
    public void setConfirmedBy(String confirmedBy) { this.confirmedBy = confirmedBy; }
    public Instant getConfirmedAt() { return confirmedAt; }
    public void setConfirmedAt(Instant confirmedAt) { this.confirmedAt = confirmedAt; }
    public String getComment() { return comment; }
    public void setComment(String comment) { this.comment = comment; }
}
