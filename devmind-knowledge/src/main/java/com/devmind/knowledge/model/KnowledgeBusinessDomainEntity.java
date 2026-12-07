package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** CAP-119 FR-04：平台维护的业务领域字典（稳定编码）。 */
@Entity
@Table(name = "knowledge_business_domain")
public class KnowledgeBusinessDomainEntity {

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_DISABLED = "DISABLED";

    @Id
    @Column(length = 64)
    private String code;

    @Column(length = 200, nullable = false)
    private String name;

    @Column(length = 16, nullable = false)
    private String status = STATUS_ACTIVE;

    @Column(name = "sort_no", nullable = false)
    private int sortNo;

    public KnowledgeBusinessDomainEntity() {}

    public KnowledgeBusinessDomainEntity(String code, String name, int sortNo) {
        this.code = code;
        this.name = name;
        this.sortNo = sortNo;
    }

    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public int getSortNo() { return sortNo; }
    public void setSortNo(int sortNo) { this.sortNo = sortNo; }
}
