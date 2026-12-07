package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/** CAP-119 FR-04：资料修订的知识内容类型多值分类。 */
@Entity
@Table(name = "knowledge_material_revision_content_type",
        uniqueConstraints = @UniqueConstraint(name = "uk_knowledge_revision_content_type",
                columnNames = {"revision_id", "code", "value_source"}))
public class KnowledgeRevisionContentTypeEntity {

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

    public KnowledgeRevisionContentTypeEntity() {}

    public KnowledgeRevisionContentTypeEntity(String revisionId, String code, String valueSource, boolean primaryFlag) {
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
