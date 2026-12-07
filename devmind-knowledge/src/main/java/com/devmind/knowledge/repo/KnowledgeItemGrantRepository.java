package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeItemGrantEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeItemGrantRepository extends JpaRepository<KnowledgeItemGrantEntity, Long> {
    List<KnowledgeItemGrantEntity> findByItemRevisionIdOrderByCreatedAtAsc(String itemRevisionId);
    List<KnowledgeItemGrantEntity> findByItemRevisionIdInOrderByCreatedAtAsc(List<String> itemRevisionIds);
    Optional<KnowledgeItemGrantEntity> findByItemRevisionIdAndSubjectTypeAndSubjectIdAndStatus(
            String itemRevisionId, String subjectType, String subjectId, String status);
}
