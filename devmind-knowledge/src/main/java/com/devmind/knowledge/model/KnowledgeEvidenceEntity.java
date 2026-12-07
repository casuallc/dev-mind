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
 * CAP-119 FR-05：条目修订的原文证据。证据始终指向固定资料修订与可复核定位，
 * 发布不改变原资料归属，后续资料修订只触发复核提示。
 */
@Entity
@Table(name = "knowledge_evidence")
public class KnowledgeEvidenceEntity {

    public static final String LOCATOR_SECTION = "SECTION";
    public static final String LOCATOR_PAGE = "PAGE";
    public static final String LOCATOR_CELL = "CELL";
    public static final String LOCATOR_LINE = "LINE";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "item_revision_id", length = 32, nullable = false)
    private String itemRevisionId;

    @Column(name = "material_revision_id", length = 32, nullable = false)
    private String materialRevisionId;

    @Column(name = "artifact_id", length = 32)
    private String artifactId;

    @Column(name = "locator_type", length = 16, nullable = false)
    private String locatorType;

    @Column(length = 256)
    private String locator;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 1_000_000)
    private String quote;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    private Instant createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getItemRevisionId() { return itemRevisionId; }
    public void setItemRevisionId(String itemRevisionId) { this.itemRevisionId = itemRevisionId; }
    public String getMaterialRevisionId() { return materialRevisionId; }
    public void setMaterialRevisionId(String materialRevisionId) { this.materialRevisionId = materialRevisionId; }
    public String getArtifactId() { return artifactId; }
    public void setArtifactId(String artifactId) { this.artifactId = artifactId; }
    public String getLocatorType() { return locatorType; }
    public void setLocatorType(String locatorType) { this.locatorType = locatorType; }
    public String getLocator() { return locator; }
    public void setLocator(String locator) { this.locator = locator; }
    public String getQuote() { return quote; }
    public void setQuote(String quote) { this.quote = quote; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
