package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * kb_domains 表：八大知识领域（CAP-117 FR-02）。逻辑分类，非权限边界、非独立库；
 * 由 DomainSeedRunner 按 code 幂等种子，用户改名不被覆盖。
 */
@Entity
@Table(name = "kb_domains")
public class KnowledgeDomain {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 领域编码：PRODUCT/DEV_TECH/BASE_TECH/DELIVERY/OPS_FAULT/QA_QUALITY/PRESALES/PROJECT_INDUSTRY */
    @Column(name = "code", length = 32, nullable = false, unique = true)
    private String code;

    @Column(name = "name", length = 64, nullable = false)
    private String name;

    @Column(name = "sort_no", nullable = false)
    private Integer sortNo;

    @Column(name = "description", length = 512)
    private String description;

    @Column(name = "created_at")
    private Instant createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Integer getSortNo() { return sortNo; }
    public void setSortNo(Integer sortNo) { this.sortNo = sortNo; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
