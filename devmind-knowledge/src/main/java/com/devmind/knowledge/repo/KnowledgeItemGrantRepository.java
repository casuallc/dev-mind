package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeItemGrantEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeItemGrantRepository extends JpaRepository<KnowledgeItemGrantEntity, Long> {
    List<KnowledgeItemGrantEntity> findByItemRevisionIdOrderByCreatedAtAsc(String itemRevisionId);
    List<KnowledgeItemGrantEntity> findByItemRevisionIdInOrderByCreatedAtAsc(List<String> itemRevisionIds);

    /** FR-22：删除修订时级联清理结论授权（派生删除须在外层事务内调用）。 */
    void deleteByItemRevisionId(String itemRevisionId);
    Optional<KnowledgeItemGrantEntity> findByItemRevisionIdAndSubjectTypeAndSubjectIdAndStatus(
            String itemRevisionId, String subjectType, String subjectId, String status);
}
