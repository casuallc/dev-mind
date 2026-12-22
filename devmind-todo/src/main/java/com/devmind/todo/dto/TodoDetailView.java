package com.devmind.todo.dto;

import com.devmind.todo.model.TodoChecklistItemEntity;
import com.devmind.todo.model.TodoProgressNoteEntity;

import java.util.List;

/** 待办详情聚合（CAP-124 FR-06）：本体 + 子任务（sortNo 升序）+ 进展记录（created_at 倒序）。 */
public record TodoDetailView(TodoView item,
                             List<TodoChecklistItemEntity> checklist,
                             List<TodoProgressNoteEntity> notes) {}
