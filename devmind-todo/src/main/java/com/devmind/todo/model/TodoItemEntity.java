package com.devmind.todo.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.time.LocalDate;

/**
 * todo_items 表（CAP-124 FR-01）：个人待办本体。属主私有（user_id 弱关联 users.username，
 * 不设外键，他人一律 404），与工作日志 worklog_entries 完全解耦（其 TODO/DOING 语义
 * 已被 CAP-90 日计划条目占用，待办不进日报/周报与工时统计）。
 *
 * <p>无对外关联字段（requirement/jira/plan 一律不挂），无数据库外键；
 * 删除待办由服务层先删子任务与进展记录子行。</p>
 *
 * <p>进度语义（FR-03）：有子任务 → progress 由勾选比例推导（服务端重算）；
 * 无子任务 → 用户手填值；DONE 强制 100，反向不重置，DROPPED 不动。</p>
 */
@Entity
@Table(name = "todo_items", indexes = {
        @Index(name = "idx_todo_items_user_status", columnList = "user_id, status"),
        @Index(name = "idx_todo_items_user_due", columnList = "user_id, due_date")
})
public class TodoItemEntity {

    public static final String STATUS_TODO = "TODO";
    public static final String STATUS_DOING = "DOING";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_DROPPED = "DROPPED";

    public static final String PRIORITY_HIGH = "HIGH";
    public static final String PRIORITY_MEDIUM = "MEDIUM";
    public static final String PRIORITY_LOW = "LOW";

    /** 平台惯例 Long 自增（worklog_entries 的 String uuid 是有文档记录的历史特例，不仿效） */
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 归属用户（users.username，弱关联不设外键；按人隔离，他人 404） */
    @Column(name = "user_id", nullable = false, length = 64)
    private String userId;

    @Column(nullable = false, length = 256)
    private String title;

    /** Markdown 正文（@Lob 必带 @JdbcTypeCode + length：裸 @Lob 在 PG 落 oid / MySQL 落 tinytext） */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "content_md", length = 16_777_216)
    private String contentMd;

    /** TODO/DOING/DONE/DROPPED（@ColumnDefault 字符串必带引号） */
    @Column(nullable = false, length = 16)
    @ColumnDefault("'TODO'")
    private String status = STATUS_TODO;

    /** HIGH/MEDIUM/LOW */
    @Column(nullable = false, length = 16)
    @ColumnDefault("'MEDIUM'")
    private String priority = PRIORITY_MEDIUM;

    /** 归一化标签：小写逗号包裹 ",reading,fitness,"；空存 NULL（精确匹配 like '%,work,%' 不命中 workout） */
    @Column(length = 512)
    private String tags;

    @Column(name = "due_date")
    private LocalDate dueDate;

    /** 0-100，可空；有子任务时由服务端按勾选比例重算 */
    private Integer progress;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getContentMd() {
        return contentMd;
    }

    public void setContentMd(String contentMd) {
        this.contentMd = contentMd;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getPriority() {
        return priority;
    }

    public void setPriority(String priority) {
        this.priority = priority;
    }

    public String getTags() {
        return tags;
    }

    public void setTags(String tags) {
        this.tags = tags;
    }

    public LocalDate getDueDate() {
        return dueDate;
    }

    public void setDueDate(LocalDate dueDate) {
        this.dueDate = dueDate;
    }

    public Integer getProgress() {
        return progress;
    }

    public void setProgress(Integer progress) {
        this.progress = progress;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
