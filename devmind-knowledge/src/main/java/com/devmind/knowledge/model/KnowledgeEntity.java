package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/**
 * kb_entities 表：知识实体（CAP-117 FR-03）——产品、第三方软件、客户项目等。
 * 实体动态增长，文档/修订按实体+版本标记适用性。
 */
@Entity
@Table(name = "kb_entities",
        uniqueConstraints = @UniqueConstraint(columnNames = {"entity_type", "name"}),
        indexes = @Index(name = "idx_kb_entities_type", columnList = "entity_type"))
public class KnowledgeEntity {

    public static final String TYPE_PRODUCT = "PRODUCT";
    public static final String TYPE_SOFTWARE = "SOFTWARE";
    public static final String TYPE_PROJECT = "PROJECT";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** PRODUCT=自研产品 / SOFTWARE=第三方软件 / PROJECT=客户项目 */
    @Column(name = "entity_type", length = 16, nullable = false)
    private String entityType;

    @Column(name = "name", length = 128, nullable = false)
    private String name;

    /** 可选短码（如 kafka），便于检索与工具层引用 */
    @Column(name = "code", length = 64)
    private String code;

    @Column(name = "description", length = 512)
    private String description;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    @Column(name = "created_at")
    private Instant createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getEntityType() { return entityType; }
    public void setEntityType(String entityType) { this.entityType = entityType; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
