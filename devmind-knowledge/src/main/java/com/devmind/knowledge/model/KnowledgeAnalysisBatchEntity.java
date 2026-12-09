package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * CAP-119 FR-19 批量分析任务：把模板版本与一批资料修订固化为一个可追溯的批次，
 * 逐项执行记录在 {@link KnowledgeAnalysisBatchItemEntity}。
 *
 * <p>批次状态只有 SUCCEEDED（全部条目成功）才代表全量成功；有失败/跳过且仍有成功项时
 * 记 PARTIAL，全部未成功记 FAILED——部分失败不得包装成全量成功。</p>
 */
@Entity
@Table(name = "knowledge_analysis_batch",
        indexes = {
                @Index(name = "ix_knowledge_batch_created_by", columnList = "created_by"),
                @Index(name = "ix_knowledge_batch_template_version", columnList = "template_version_id")
        })
public class KnowledgeAnalysisBatchEntity {

    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_PARTIAL = "PARTIAL";
    public static final String STATUS_FAILED = "FAILED";

    @Id
    @Column(length = 32)
    private String id;

    @Column(length = 200)
    private String name;

    @Column(name = "template_id", length = 32, nullable = false)
    private String templateId;

    @Column(name = "template_key", length = 128, nullable = false)
    private String templateKey;

    @Column(name = "template_version", nullable = false)
    private int templateVersion;

    @Column(name = "template_version_id", length = 32, nullable = false)
    private String templateVersionId;

    /** 批次内并发执行的条目数（发起时固化，1~上限由服务层校验）。 */
    @Column(nullable = false)
    private int concurrency = 2;

    @Column(length = 16, nullable = false)
    private String status = STATUS_QUEUED;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String error;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    private Instant createdAt;
    private Instant startedAt;
    private Instant finishedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getTemplateId() { return templateId; }
    public void setTemplateId(String templateId) { this.templateId = templateId; }
    public String getTemplateKey() { return templateKey; }
    public void setTemplateKey(String templateKey) { this.templateKey = templateKey; }
    public int getTemplateVersion() { return templateVersion; }
    public void setTemplateVersion(int templateVersion) { this.templateVersion = templateVersion; }
    public String getTemplateVersionId() { return templateVersionId; }
    public void setTemplateVersionId(String templateVersionId) { this.templateVersionId = templateVersionId; }
    public int getConcurrency() { return concurrency; }
    public void setConcurrency(int concurrency) { this.concurrency = concurrency; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }
}
