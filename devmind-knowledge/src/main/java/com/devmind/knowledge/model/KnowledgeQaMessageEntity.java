package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * CAP-122 FR-03/FR-04：问答消息。用户消息恒 SUCCEEDED；助手消息 RUNNING → SUCCEEDED/FAILED，
 * 失败可重试。citationsJson 记录当轮注入的知识清单与回答实际引用（[n] 解析），供审计追溯。
 */
@Entity
@Table(name = "knowledge_qa_message",
        uniqueConstraints = @UniqueConstraint(name = "uk_kqm_session_seq",
                columnNames = {"session_id", "seq"}),
        indexes = @Index(name = "idx_kqm_session", columnList = "session_id"))
public class KnowledgeQaMessageEntity {

    public static final String ROLE_USER = "USER";
    public static final String ROLE_ASSISTANT = "ASSISTANT";

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_FAILED = "FAILED";

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "session_id", length = 32, nullable = false)
    private String sessionId;

    @Column(name = "seq", nullable = false)
    private int seq;

    @Column(length = 12, nullable = false)
    private String role;

    @Column(length = 12, nullable = false)
    private String status = STATUS_SUCCEEDED;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    private String content;

    /** {items:[{n,itemId,itemRevisionId,title}], cited:[n...]}；无注入知识时为 null。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "citations_json")
    private String citationsJson;

    @Column(name = "ai_route", length = 8)
    private String aiRoute;

    @Column(name = "ai_session_id", length = 64)
    private String aiSessionId;

    @Column(name = "ai_model", length = 128)
    private String aiModel;

    @Column(length = 1000)
    private String error;

    private Instant createdAt;
    private Instant finishedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getSessionId() { return sessionId; }
    public void setSessionId(String sessionId) { this.sessionId = sessionId; }
    public int getSeq() { return seq; }
    public void setSeq(int seq) { this.seq = seq; }
    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }
    public String getCitationsJson() { return citationsJson; }
    public void setCitationsJson(String citationsJson) { this.citationsJson = citationsJson; }
    public String getAiRoute() { return aiRoute; }
    public void setAiRoute(String aiRoute) { this.aiRoute = aiRoute; }
    public String getAiSessionId() { return aiSessionId; }
    public void setAiSessionId(String aiSessionId) { this.aiSessionId = aiSessionId; }
    public String getAiModel() { return aiModel; }
    public void setAiModel(String aiModel) { this.aiModel = aiModel; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }
}
