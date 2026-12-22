package com.devmind.todo.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.hibernate.annotations.ColumnDefault;

import java.time.Instant;

/**
 * todo_checklist_items 表（CAP-124 FR-04）：待办子任务勾选。todo_id 弱关联不设外键，
 * 删除待办由服务层级联清子行。存在 ≥1 条子任务时父待办 progress 由勾选比例推导。
 */
@Entity
@Table(name = "todo_checklist_items", indexes = {
        @Index(name = "idx_todo_checklist_todo", columnList = "todo_id")
})
public class TodoChecklistItemEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 所属待办（弱关联不设外键） */
    @Column(name = "todo_id", nullable = false)
    private Long todoId;

    @Column(nullable = false, length = 512)
    private String content;

    @Column(nullable = false)
    @ColumnDefault("false")
    private boolean done = false;

    /** 排序号（升序返回；新增取 max+1） */
    @Column(name = "sort_no", nullable = false)
    private int sortNo;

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

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public boolean isDone() {
        return done;
    }

    public void setDone(boolean done) {
        this.done = done;
    }

    public int getSortNo() {
        return sortNo;
    }

    public void setSortNo(int sortNo) {
        this.sortNo = sortNo;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
