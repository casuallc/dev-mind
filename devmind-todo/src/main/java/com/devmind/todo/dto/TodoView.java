package com.devmind.todo.dto;

import com.devmind.todo.model.TodoItemEntity;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 待办视图（tags 列解析为 List 暴露，前端不感知 ,a,b, 存储形态）。 */
public record TodoView(Long id, String title, String contentMd, String status, String priority,
                       List<String> tags, LocalDate dueDate, Integer progress,
                       Instant createdAt, Instant updatedAt) {

    public static TodoView of(TodoItemEntity e) {
        return new TodoView(e.getId(), e.getTitle(), e.getContentMd(), e.getStatus(), e.getPriority(),
                parseTags(e.getTags()), e.getDueDate(), e.getProgress(), e.getCreatedAt(), e.getUpdatedAt());
    }

    static List<String> parseTags(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String t : raw.split(",")) {
            if (!t.isBlank()) {
                out.add(t.strip());
            }
        }
        return out;
    }
}
