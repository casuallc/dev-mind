package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/**
 * kb_entity_versions 表：实体版本（CAP-117 FR-03）——软件版本是实体的一等子对象，
 * 可同时有效（如 Kafka 3.9.1 与 4.3.1 的部署文档并存）。version_label 避 H2 保留字 version。
 */
@Entity
@Table(name = "kb_entity_versions",
        uniqueConstraints = @UniqueConstraint(columnNames = {"entity_id", "version_label"}))
public class KnowledgeEntityVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 逻辑外键 → kb_entities.id（平台惯例不建物理 FK） */
    @Column(name = "entity_id", nullable = false)
    private Long entityId;

    /** 版本号原文（如 3.9.1、V5.0） */
    @Column(name = "version_label", length = 64, nullable = false)
    private String versionLabel;

    /** 归一化排序键（如 000003.000009.000001），给适用性区间比较留口；非数字段排在数字段之后 */
    @Column(name = "sort_key", length = 128, nullable = false)
    private String sortKey;

    @Column(name = "description", length = 255)
    private String description;

    @Column(name = "created_at")
    private Instant createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getEntityId() { return entityId; }
    public void setEntityId(Long entityId) { this.entityId = entityId; }
    public String getVersionLabel() { return versionLabel; }
    public void setVersionLabel(String versionLabel) { this.versionLabel = versionLabel; }
    public String getSortKey() { return sortKey; }
    public void setSortKey(String sortKey) { this.sortKey = sortKey; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
