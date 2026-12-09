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
 * CAP-119 FR-03/FR-12：静态加工产物（可阅读正文 + 稳定定位目录）与分析步骤产物。
 * 解析失败保留在修订上，可重试；接收回执不因解析失败而失败。分析步骤产物带
 * {@code stepRunId}，与基础解析产物按类型区分，读取正文/目录只取基础解析产物。
 */
@Entity
@Table(name = "knowledge_artifact",
        indexes = @Index(name = "ix_knowledge_artifact_step_run", columnList = "step_run_id"))
public class KnowledgeArtifactEntity {

    public static final String TYPE_PARSED_TEXT = "PARSED_TEXT";
    /** FR-12 分析步骤产物：正文为步骤结果 JSON。 */
    public static final String TYPE_ANALYSIS_STEP = "ANALYSIS_STEP";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_PARTIAL = "PARTIAL";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STRUCTURE_VERSION = "1";

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "revision_id", length = 32, nullable = false)
    private String revisionId;

    /** FR-12 分析步骤执行 FK；基础解析产物为空。 */
    @Column(name = "step_run_id", length = 32)
    private String stepRunId;

    @Column(name = "artifact_type", length = 32, nullable = false)
    private String artifactType = TYPE_PARSED_TEXT;

    @Column(name = "structure_version", length = 16, nullable = false)
    private String structureVersion = STRUCTURE_VERSION;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String body;

    /** 章节/页码/工作表定位目录 JSON。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String outlineJson;

    @Column(length = 16, nullable = false)
    private String status = STATUS_SUCCEEDED;

    @Column(length = 1000)
    private String error;

    @Column(name = "input_digest", length = 64)
    private String inputDigest;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    private Instant createdAt;
    private Instant updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }
    public String getStepRunId() { return stepRunId; }
    public void setStepRunId(String stepRunId) { this.stepRunId = stepRunId; }
    public String getArtifactType() { return artifactType; }
    public void setArtifactType(String artifactType) { this.artifactType = artifactType; }
    public String getStructureVersion() { return structureVersion; }
    public void setStructureVersion(String structureVersion) { this.structureVersion = structureVersion; }
    public String getBody() { return body; }
    public void setBody(String body) { this.body = body; }
    public String getOutlineJson() { return outlineJson; }
    public void setOutlineJson(String outlineJson) { this.outlineJson = outlineJson; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
    public String getInputDigest() { return inputDigest; }
    public void setInputDigest(String inputDigest) { this.inputDigest = inputDigest; }
    public int getAttemptCount() { return attemptCount; }
    public void setAttemptCount(int attemptCount) { this.attemptCount = attemptCount; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
