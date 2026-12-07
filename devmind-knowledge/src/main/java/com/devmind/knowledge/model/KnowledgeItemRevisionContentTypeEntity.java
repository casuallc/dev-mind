package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

/** CAP-119 FR-05：条目修订的知识内容类型多值分类；发布须确认主内容类型。 */
@Entity
@Table(name = "knowledge_item_revision_content_type",
        uniqueConstraints = @UniqueConstraint(name = "uk_knowledge_item_revision_content_type",
                columnNames = {"item_revision_id", "code", "value_source"}))
public class KnowledgeItemRevisionContentTypeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "item_revision_id", length = 32, nullable = false)
    private String itemRevisionId;

    @Column(length = 64, nullable = false)
    private String code;

    @Column(name = "value_source", length = 16, nullable = false)
    private String valueSource = KnowledgeRevisionDomainEntity.SOURCE_CONFIRMED;

    @Column(name = "primary_flag", nullable = false)
    private boolean primaryFlag;

    public KnowledgeItemRevisionContentTypeEntity() {}

    public KnowledgeItemRevisionContentTypeEntity(String itemRevisionId, String code,
                                                  String valueSource, boolean primaryFlag) {
        this.itemRevisionId = itemRevisionId;
        this.code = code;
        this.valueSource = valueSource;
        this.primaryFlag = primaryFlag;
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getItemRevisionId() { return itemRevisionId; }
    public void setItemRevisionId(String itemRevisionId) { this.itemRevisionId = itemRevisionId; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getValueSource() { return valueSource; }
    public void setValueSource(String valueSource) { this.valueSource = valueSource; }
    public boolean isPrimaryFlag() { return primaryFlag; }
    public void setPrimaryFlag(boolean primaryFlag) { this.primaryFlag = primaryFlag; }
}
