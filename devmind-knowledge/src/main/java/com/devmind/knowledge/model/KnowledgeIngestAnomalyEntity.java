package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * CAP-119 FR-08：同一源修订号对应不同内容时保留原有修订、记录异常待核查；
 * 不静默覆盖已确认的修订。
 */
@Entity
@Table(name = "knowledge_ingest_anomaly")
public class KnowledgeIngestAnomalyEntity {

    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_RESOLVED = "RESOLVED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "source_instance_id", length = 32, nullable = false)
    private String sourceInstanceId;

    @Column(name = "source_record_id", length = 128, nullable = false)
    private String sourceRecordId;

    @Column(name = "source_revision", length = 128)
    private String sourceRevision;

    @Column(name = "existing_revision_id", length = 32)
    private String existingRevisionId;

    @Column(name = "incoming_digest", length = 64)
    private String incomingDigest;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String details;

    @Column(length = 16, nullable = false)
    private String status = STATUS_OPEN;

    private Instant createdAt;
    private Instant resolvedAt;

    @Column(name = "resolved_by", length = 64)
    private String resolvedBy;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getSourceInstanceId() { return sourceInstanceId; }
    public void setSourceInstanceId(String sourceInstanceId) { this.sourceInstanceId = sourceInstanceId; }
    public String getSourceRecordId() { return sourceRecordId; }
    public void setSourceRecordId(String sourceRecordId) { this.sourceRecordId = sourceRecordId; }
    public String getSourceRevision() { return sourceRevision; }
    public void setSourceRevision(String sourceRevision) { this.sourceRevision = sourceRevision; }
    public String getExistingRevisionId() { return existingRevisionId; }
    public void setExistingRevisionId(String existingRevisionId) { this.existingRevisionId = existingRevisionId; }
    public String getIncomingDigest() { return incomingDigest; }
    public void setIncomingDigest(String incomingDigest) { this.incomingDigest = incomingDigest; }
    public String getDetails() { return details; }
    public void setDetails(String details) { this.details = details; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getResolvedAt() { return resolvedAt; }
    public void setResolvedAt(Instant resolvedAt) { this.resolvedAt = resolvedAt; }
    public String getResolvedBy() { return resolvedBy; }
    public void setResolvedBy(String resolvedBy) { this.resolvedBy = resolvedBy; }
}
