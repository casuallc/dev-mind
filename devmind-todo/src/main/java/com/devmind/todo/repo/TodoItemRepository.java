package com.devmind.todo.repo;

import com.devmind.todo.model.TodoItemEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface TodoItemRepository extends JpaRepository<TodoItemEntity, Long> {

    /** owner 强制：他人待办查无（404，不暴露存在性） */
    Optional<TodoItemEntity> findByIdAndUserId(Long id, String userId);

    /**
     * 分页列表（CAP-124 FR-02）：status/priority/tag/keyword 均可空。
     * tag 精确匹配（',work,' 不命中 ',workout,'）；keyword 同时模糊 title 与 content_md
     * （CLOB 比较走 lower(cast(... as string))）。
     *
     * <p>默认排序：未完成（TODO/DOING）在前 → due_date 升序 NULL 最后 → 优先级
     * HIGH>MEDIUM>LOW → updated_at 倒序；DONE/DROPPED 组内仅按 updated_at 倒序。</p>
     */
    @Query("SELECT t FROM TodoItemEntity t WHERE t.userId = :userId"
            + " AND (cast(:status as string) IS NULL OR t.status = :status)"
            + " AND (cast(:priority as string) IS NULL OR t.priority = :priority)"
            + " AND (cast(:tag as string) IS NULL OR t.tags LIKE concat('%,', lower(cast(:tag as string)), ',%'))"
            + " AND (cast(:keyword as string) IS NULL OR lower(t.title) LIKE lower(concat('%', cast(:keyword as string), '%'))"
            + "     OR lower(cast(t.contentMd as string)) LIKE lower(concat('%', cast(:keyword as string), '%')))"
            + " ORDER BY CASE WHEN t.status IN ('TODO', 'DOING') THEN 0 ELSE 1 END ASC,"
            + " CASE WHEN t.status IN ('TODO', 'DOING') THEN t.dueDate ELSE NULL END ASC NULLS LAST,"
            + " CASE WHEN t.status IN ('TODO', 'DOING')"
            + "      THEN CASE t.priority WHEN 'HIGH' THEN 0 WHEN 'MEDIUM' THEN 1 ELSE 2 END"
            + "      ELSE 0 END ASC,"
            + " t.updatedAt DESC")
    Page<TodoItemEntity> search(@Param("userId") String userId,
                                @Param("status") String status,
                                @Param("priority") String priority,
                                @Param("tag") String tag,
                                @Param("keyword") String keyword,
                                Pageable pageable);

    /** 本人全部待办的 tags 列（/api/todos/tags 去重解析用，只取列不取整行） */
    @Query("SELECT t.tags FROM TodoItemEntity t WHERE t.userId = :userId AND t.tags IS NOT NULL")
    List<String> findTagsByUserId(@Param("userId") String userId);
}
