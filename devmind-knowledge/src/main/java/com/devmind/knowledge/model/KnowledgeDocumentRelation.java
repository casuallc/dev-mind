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
 * kb_document_relations 表：文档关联关系（CAP-117 FR-10）——关系由全员提案、有权限者确认，
 * 确认前不参与消费侧逻辑。SUPERSEDE 确认后联动目标文档 quality_status=OUTDATED
 *（不自动改生命周期——"过时"是质量标注，是否停用由人决定）。
 */
@Entity
@Table(name = "kb_document_relations",
        indexes = {
                @Index(name = "idx_kb_rel_source", columnList = "source_document_id"),
                @Index(name = "idx_kb_rel_target", columnList = "target_document_id")
        })
public class KnowledgeDocumentRelation {

    /** SUPPLEMENT 补充 / SUPERSEDE 取代（源取代目标） / PARALLEL 并行 / DEPENDS 依赖 / CONFLICT 冲突 */
    public static final String TYPE_SUPPLEMENT = "SUPPLEMENT";
    public static final String TYPE_SUPERSEDE = "SUPERSEDE";
    public static final String TYPE_PARALLEL = "PARALLEL";
    public static final String TYPE_DEPENDS = "DEPENDS";
    public static final String TYPE_CONFLICT = "CONFLICT";

    public static final String STATUS_PROPOSED = "PROPOSED";
    public static final String STATUS_CONFIRMED = "CONFIRMED";
    public static final String STATUS_REJECTED = "REJECTED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 源文档 → kb_documents.id（SUPERSEDE 语义：源取代目标） */
    @Column(name = "source_document_id", nullable = false)
    private Long sourceDocumentId;

    @Column(name = "target_document_id", nullable = false)
    private Long targetDocumentId;

    @Column(name = "relation_type", length = 16, nullable = false)
    private String relationType;

    @Column(name = "status", length = 16, nullable = false)
    @ColumnDefault("'PROPOSED'")
    private String status = STATUS_PROPOSED;

    @Column(name = "note", length = 512)
    private String note;

    @Column(name = "proposed_by", length = 64)
    private String proposedBy;

    @Column(name = "proposed_at")
    private Instant proposedAt;

    @Column(name = "confirmed_by", length = 64)
    private String confirmedBy;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getSourceDocumentId() { return sourceDocumentId; }
    public void setSourceDocumentId(Long sourceDocumentId) { this.sourceDocumentId = sourceDocumentId; }
    public Long getTargetDocumentId() { return targetDocumentId; }
    public void setTargetDocumentId(Long targetDocumentId) { this.targetDocumentId = targetDocumentId; }
    public String getRelationType() { return relationType; }
    public void setRelationType(String relationType) { this.relationType = relationType; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getNote() { return note; }
    public void setNote(String note) { this.note = note; }
    public String getProposedBy() { return proposedBy; }
    public void setProposedBy(String proposedBy) { this.proposedBy = proposedBy; }
    public Instant getProposedAt() { return proposedAt; }
    public void setProposedAt(Instant proposedAt) { this.proposedAt = proposedAt; }
    public String getConfirmedBy() { return confirmedBy; }
    public void setConfirmedBy(String confirmedBy) { this.confirmedBy = confirmedBy; }
    public Instant getConfirmedAt() { return confirmedAt; }
    public void setConfirmedAt(Instant confirmedAt) { this.confirmedAt = confirmedAt; }
}
