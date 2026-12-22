package com.devmind.todo.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * todo_progress_notes 表（CAP-124 FR-05）：待办进展记录，追加式、可删除，
 * 按 created_at 倒序返回。todo_id 弱关联不设外键，删除待办由服务层级联清子行。
 */
@Entity
@Table(name = "todo_progress_notes", indexes = {
        @Index(name = "idx_todo_notes_todo", columnList = "todo_id")
})
public class TodoProgressNoteEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 所属待办（弱关联不设外键） */
    @Column(name = "todo_id", nullable = false)
    private Long todoId;

    /** Markdown 正文（@Lob 必带 @JdbcTypeCode + length） */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "content_md", length = 16_777_216)
    private String contentMd;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getTodoId() {
        return todoId;
    }

    public void setTodoId(Long todoId) {
        this.todoId = todoId;
    }

    public String getContentMd() {
        return contentMd;
    }

    public void setContentMd(String contentMd) {
        this.contentMd = contentMd;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
