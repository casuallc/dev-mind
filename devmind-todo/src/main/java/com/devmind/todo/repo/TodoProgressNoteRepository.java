package com.devmind.todo.repo;

import com.devmind.todo.model.TodoProgressNoteEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface TodoProgressNoteRepository extends JpaRepository<TodoProgressNoteEntity, Long> {

    /** 进展记录按 created_at 倒序（同值按 id 倒序） */
    List<TodoProgressNoteEntity> findByTodoIdOrderByCreatedAtDescIdDesc(Long todoId);

    /** 子资源寻址双重校验：noteId 必须属于该 todo（防跨待办 IDOR） */
    Optional<TodoProgressNoteEntity> findByIdAndTodoId(Long id, Long todoId);

    /** 删除待办时级联清子行（无数据库外键） */
    void deleteByTodoId(Long todoId);
}
