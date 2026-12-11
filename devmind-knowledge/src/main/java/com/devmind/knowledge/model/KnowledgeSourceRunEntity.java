package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * CAP-119 FR-07/FR-08 来源同步运行记录：触发方式、游标前后值、逐项接收结果与状态。
 * 执行由 devmind-task（type=knowledge.sync）承载；本表是业务侧运行台账，不是第二套调度。
 */
@Entity
@Table(name = "knowledge_source_run")
public class KnowledgeSourceRunEntity {

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "source_instance_id", length = 32, nullable = false)
    private String sourceInstanceId;

    /** MANUAL 手动触发 / SCHEDULED 周期任务触发 / RETRY 失败重试。 */
    @Column(name = "trigger_mode", length = 16, nullable = false)
    private String triggerMode;

    /** 配置快照（secret 已脱敏）。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "config_snapshot", length = 16_777_216)
    private String configSnapshotJson;

    /** 触发时来源游标。 */
    @Column(name = "cursor_before", length = 1024)
    private String cursorBefore;

    /** 结束时游标推进到的位置（仅连续确认条目；未推进则与 before 相同）。 */
    @Column(name = "cursor_after", length = 1024)
    private String cursorAfter;

    /** RUNNING/SUCCESS/PARTIAL/FAILED。 */
    @Column(length = 16, nullable = false)
    private String status = STATUS_RUNNING;

    @Column(name = "total_count")
    private Integer totalCount = 0;

    @Column(name = "received_count")
    private Integer receivedCount = 0;

    @Column(name = "replay_count")
    private Integer replayCount = 0;

    @Column(name = "failed_count")
    private Integer failedCount = 0;

    /** 逐项结果 JSON：[{sourceRecordId,title,status,submissionId,revisionId,error}]。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "items_json", length = 16_777_216)
    private String itemsJson;

    @Column(length = 1000)
    private String error;

    /** devmind-task 任务 id（追溯用；SCHEDULED 内联执行可空）。 */
    @Column(name = "task_id", length = 64)
    private String taskId;

    /** RETRY 运行时指向原运行。 */
    @Column(name = "retry_of_run_id", length = 32)
    private String retryOfRunId;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    private Instant startedAt;
    private Instant finishedAt;
    private Instant sourceUpdatedAt;

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_PARTIAL = "PARTIAL";
    public static final String STATUS_FAILED = "FAILED";

    public static final String ITEM_RECEIVED = "RECEIVED";
    public static final String ITEM_REPLAY = "REPLAY";
    public static final String ITEM_FAILED = "FAILED";

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getSourceInstanceId() { return sourceInstanceId; }
    public void setSourceInstanceId(String sourceInstanceId) { this.sourceInstanceId = sourceInstanceId; }
    public String getTriggerMode() { return triggerMode; }
    public void setTriggerMode(String triggerMode) { this.triggerMode = triggerMode; }
    public String getConfigSnapshotJson() { return configSnapshotJson; }
    public void setConfigSnapshotJson(String configSnapshotJson) { this.configSnapshotJson = configSnapshotJson; }
    public String getCursorBefore() { return cursorBefore; }
    public void setCursorBefore(String cursorBefore) { this.cursorBefore = cursorBefore; }
    public String getCursorAfter() { return cursorAfter; }
    public void setCursorAfter(String cursorAfter) { this.cursorAfter = cursorAfter; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    /** 存量/初值可能为 NULL，读取一律走 getter 兜底。 */
    public int getTotalCount() { return totalCount == null ? 0 : totalCount; }
    public void setTotalCount(Integer totalCount) { this.totalCount = totalCount; }
    public int getReceivedCount() { return receivedCount == null ? 0 : receivedCount; }
    public void setReceivedCount(Integer receivedCount) { this.receivedCount = receivedCount; }
    public int getReplayCount() { return replayCount == null ? 0 : replayCount; }
    public void setReplayCount(Integer replayCount) { this.replayCount = replayCount; }
    public int getFailedCount() { return failedCount == null ? 0 : failedCount; }
    public void setFailedCount(Integer failedCount) { this.failedCount = failedCount; }
    public String getItemsJson() { return itemsJson; }
    public void setItemsJson(String itemsJson) { this.itemsJson = itemsJson; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
    public String getTaskId() { return taskId; }
    public void setTaskId(String taskId) { this.taskId = taskId; }
    public String getRetryOfRunId() { return retryOfRunId; }
    public void setRetryOfRunId(String retryOfRunId) { this.retryOfRunId = retryOfRunId; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }
    public Instant getSourceUpdatedAt() { return sourceUpdatedAt; }
    public void setSourceUpdatedAt(Instant sourceUpdatedAt) { this.sourceUpdatedAt = sourceUpdatedAt; }
}
