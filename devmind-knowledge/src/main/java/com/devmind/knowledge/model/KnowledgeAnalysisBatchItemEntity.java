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
 * CAP-119 FR-19 批量分析条目：一份资料修订在批次中的逐项记录——读取是否成功、
 * 分析运行指针、状态与原因（失败/跳过原因）。失败项可单独重试（复位为 PENDING 后重跑）。
 */
@Entity
@Table(name = "knowledge_analysis_batch_item",
        indexes = {
                @Index(name = "ix_knowledge_batch_item_batch", columnList = "batch_id"),
                @Index(name = "ix_knowledge_batch_item_status", columnList = "status")
        })
public class KnowledgeAnalysisBatchItemEntity {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_SKIPPED = "SKIPPED";

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "batch_id", length = 32, nullable = false)
    private String batchId;

    /** 批次内顺序（发起顺序），用于稳定展示与重试。 */
    @Column(nullable = false)
    private int position;

    /** 资料修订；发起时即不可读/资料无可用修订时为空（条目已 SKIPPED）。 */
    @Column(name = "revision_id", length = 32)
    private String revisionId;

    @Column(name = "material_id", length = 32)
    private String materialId;

    /** 标题快照：权限后续被收回时仍能展示清单。 */
    @Column(length = 400)
    private String title;

    @Column(length = 16, nullable = false)
    private String status = STATUS_PENDING;

    /** 失败/跳过原因；成功为空。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String reason;

    /** 最近一次（重试则最新）分析运行 ID。 */
    @Column(name = "run_id", length = 32)
    private String runId;

    /** 该条目被执行的次数（发起时被跳过的条目不计）。 */
    @Column(nullable = false)
    private int attempts;

    private Instant createdAt;
    private Instant startedAt;
    private Instant finishedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getBatchId() { return batchId; }
    public void setBatchId(String batchId) { this.batchId = batchId; }
    public int getPosition() { return position; }
    public void setPosition(int position) { this.position = position; }
    public String getRevisionId() { return revisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }
    public String getMaterialId() { return materialId; }
    public void setMaterialId(String materialId) { this.materialId = materialId; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }
    public int getAttempts() { return attempts; }
    public void setAttempts(int attempts) { this.attempts = attempts; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }
}
