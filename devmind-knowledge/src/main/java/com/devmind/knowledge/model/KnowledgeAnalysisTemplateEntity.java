package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/**
 * CAP-119 FR-10 分析模板（稳定身份与展示信息）。版本、步骤与发布状态在
 * {@link KnowledgeAnalysisTemplateVersionEntity}。
 */
@Entity
@Table(name = "knowledge_analysis_template",
        uniqueConstraints = @UniqueConstraint(name = "uk_knowledge_analysis_template_key",
                columnNames = "template_key"))
public class KnowledgeAnalysisTemplateEntity {

    @Id
    @Column(length = 32)
    private String id;

    /** 稳定模板标识（小写字母/数字/连字符），创建后禁改。 */
    @Column(name = "template_key", length = 128, nullable = false)
    private String templateKey;

    @Column(length = 200, nullable = false)
    private String name;

    @Column(length = 1000)
    private String description;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    private Instant createdAt;
    private Instant updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getTemplateKey() { return templateKey; }
    public void setTemplateKey(String templateKey) { this.templateKey = templateKey; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
