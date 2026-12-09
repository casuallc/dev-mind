package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * CAP-119 FR-10 分析模板版本：支持的内容类型/业务领域、有序步骤（插件版本、配置、超时与重试）
 * 与发布状态。唯一 {@code (template_key, version)}；模板身份不可变，新内容一律追加版本。
 */
@Entity
@Table(name = "knowledge_analysis_template_version",
        uniqueConstraints = @UniqueConstraint(name = "uk_knowledge_analysis_version",
                columnNames = {"template_key", "version"}))
public class KnowledgeAnalysisTemplateVersionEntity {

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "template_id", length = 32, nullable = false)
    private String templateId;

    /** 冗余稳定标识，满足唯一约束 {@code (template_key, version)} 与按 key 追溯。 */
    @Column(name = "template_key", length = 128, nullable = false)
    private String templateKey;

    @Column(nullable = false)
    private Integer version;

    /** 支持的业务领域编码 JSON 数组；空 = 不限。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "business_domains_json", length = 16_777_216)
    private String businessDomainsJson;

    /** 支持的知识内容类型编码 JSON 数组；空 = 不限。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "content_types_json", length = 16_777_216)
    private String contentTypesJson;

    /** 有序步骤 JSON：[{stepKey,name,order,pluginId,pluginVersion,config,required,timeoutSeconds,maxAttempts,aiRoute,modelEndpointId}]。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "steps_json", length = 16_777_216)
    private String stepsJson;

    /** DRAFT / PUBLISHED / DISABLED（FR-16 停用；回退生成新的 PUBLISHED 版本，不改写历史）。 */
    @Column(length = 16, nullable = false)
    private String status = STATUS_DRAFT;

    @Column(length = 1000)
    private String note;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    private Instant createdAt;

    @Column(name = "published_by", length = 64)
    private String publishedBy;

    private Instant publishedAt;

    @Column(name = "disabled_by", length = 64)
    private String disabledBy;

    private Instant disabledAt;

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_PUBLISHED = "PUBLISHED";
    public static final String STATUS_DISABLED = "DISABLED";

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getTemplateId() { return templateId; }
    public void setTemplateId(String templateId) { this.templateId = templateId; }
    public String getTemplateKey() { return templateKey; }
    public void setTemplateKey(String templateKey) { this.templateKey = templateKey; }
    public Integer getVersion() { return version == null ? 0 : version; }
    public void setVersion(Integer version) { this.version = version; }
    public String getBusinessDomainsJson() { return businessDomainsJson; }
    public void setBusinessDomainsJson(String businessDomainsJson) { this.businessDomainsJson = businessDomainsJson; }
    public String getContentTypesJson() { return contentTypesJson; }
    public void setContentTypesJson(String contentTypesJson) { this.contentTypesJson = contentTypesJson; }
    public String getStepsJson() { return stepsJson; }
    public void setStepsJson(String stepsJson) { this.stepsJson = stepsJson; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getNote() { return note; }
    public void setNote(String note) { this.note = note; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public String getPublishedBy() { return publishedBy; }
    public void setPublishedBy(String publishedBy) { this.publishedBy = publishedBy; }
    public Instant getPublishedAt() { return publishedAt; }
    public void setPublishedAt(Instant publishedAt) { this.publishedAt = publishedAt; }
    public String getDisabledBy() { return disabledBy; }
    public void setDisabledBy(String disabledBy) { this.disabledBy = disabledBy; }
    public Instant getDisabledAt() { return disabledAt; }
    public void setDisabledAt(Instant disabledAt) { this.disabledAt = disabledAt; }
}
