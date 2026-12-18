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
 * CAP-122 FR-01：知识问答会话。仅属主可见可操作（他人 404）；总结草稿与回流资料指针
 * 落在会话上，回答消息见 {@link KnowledgeQaMessageEntity}。
 */
@Entity
@Table(name = "knowledge_qa_session", indexes = {
        @Index(name = "idx_kqs_owner", columnList = "owner")
})
public class KnowledgeQaSessionEntity {

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_ARCHIVED = "ARCHIVED";

    public static final String SUMMARY_NONE = "NONE";
    public static final String SUMMARY_RUNNING = "RUNNING";
    public static final String SUMMARY_SUCCEEDED = "SUCCEEDED";
    public static final String SUMMARY_FAILED = "FAILED";

    @Id
    @Column(length = 32)
    private String id;

    @Column(length = 64, nullable = false)
    private String owner;

    @Column(length = 256)
    private String title;

    @Column(length = 16, nullable = false)
    private String status = STATUS_ACTIVE;

    @Column(name = "summary_status", length = 16, nullable = false)
    private String summaryStatus = SUMMARY_NONE;

    /** 总结文档草稿 JSON：{title, contentMd, businessDomains[], contentTypes[]}。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "summary_draft_json")
    private String summaryDraftJson;

    @Column(name = "summary_error", length = 1000)
    private String summaryError;

    @Column(name = "collected_material_id", length = 32)
    private String collectedMaterialId;

    @Column(name = "last_message_at")
    private Instant lastMessageAt;

    private Instant createdAt;
    private Instant updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getOwner() { return owner; }
    public void setOwner(String owner) { this.owner = owner; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getSummaryStatus() { return summaryStatus; }
    public void setSummaryStatus(String summaryStatus) { this.summaryStatus = summaryStatus; }
    public String getSummaryDraftJson() { return summaryDraftJson; }
    public void setSummaryDraftJson(String summaryDraftJson) { this.summaryDraftJson = summaryDraftJson; }
    public String getSummaryError() { return summaryError; }
    public void setSummaryError(String summaryError) { this.summaryError = summaryError; }
    public String getCollectedMaterialId() { return collectedMaterialId; }
    public void setCollectedMaterialId(String collectedMaterialId) { this.collectedMaterialId = collectedMaterialId; }
    public Instant getLastMessageAt() { return lastMessageAt; }
    public void setLastMessageAt(Instant lastMessageAt) { this.lastMessageAt = lastMessageAt; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
