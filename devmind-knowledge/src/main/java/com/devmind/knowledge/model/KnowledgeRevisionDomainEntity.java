package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/** CAP-119 FR-04：资料修订的业务领域多值分类；原始值、映射建议、确认值分列。 */
@Entity
@Table(name = "knowledge_material_revision_domain",
        uniqueConstraints = @UniqueConstraint(name = "uk_knowledge_revision_domain",
                columnNames = {"revision_id", "code", "value_source"}))
public class KnowledgeRevisionDomainEntity {

    public static final String SOURCE_ORIGINAL = "ORIGINAL";
    public static final String SOURCE_SUGGESTED = "SUGGESTED";
    public static final String SOURCE_CONFIRMED = "CONFIRMED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "revision_id", length = 32, nullable = false)
    private String revisionId;

    @Column(length = 64, nullable = false)
    private String code;

    @Column(name = "value_source", length = 16, nullable = false)
    private String valueSource;

    @Column(name = "primary_flag", nullable = false)
    private boolean primaryFlag;

    public KnowledgeRevisionDomainEntity() {}

    public KnowledgeRevisionDomainEntity(String revisionId, String code, String valueSource, boolean primaryFlag) {
        this.revisionId = revisionId;
        this.code = code;
        this.valueSource = valueSource;
        this.primaryFlag = primaryFlag;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getValueSource() { return valueSource; }
    public void setValueSource(String valueSource) { this.valueSource = valueSource; }
    public boolean isPrimaryFlag() { return primaryFlag; }
    public void setPrimaryFlag(boolean primaryFlag) { this.primaryFlag = primaryFlag; }
}
