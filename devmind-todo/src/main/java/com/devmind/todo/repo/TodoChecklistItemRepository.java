package com.devmind.todo.repo;

import com.devmind.todo.model.TodoChecklistItemEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface TodoChecklistItemRepository extends JpaRepository<TodoChecklistItemEntity, Long> {

    /** 子任务按 sortNo 升序（同值按 id 录入序） */
    List<TodoChecklistItemEntity> findByTodoIdOrderBySortNoAscIdAsc(Long todoId);

    /** 子资源寻址双重校验：itemId 必须属于该 todo（防跨待办 IDOR） */
    Optional<TodoChecklistItemEntity> findByIdAndTodoId(Long id, Long todoId);

    /** 删除待办时级联清子行（无数据库外键） */
    void deleteByTodoId(Long todoId);
}
