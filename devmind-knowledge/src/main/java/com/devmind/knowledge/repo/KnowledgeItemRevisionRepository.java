package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeItemRevisionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeItemRevisionRepository extends JpaRepository<KnowledgeItemRevisionEntity, String> {
    List<KnowledgeItemRevisionEntity> findByItemIdOrderByRevisionNoDesc(String itemId);
    Optional<KnowledgeItemRevisionEntity> findFirstByItemIdOrderByRevisionNoDesc(String itemId);
    Optional<KnowledgeItemRevisionEntity> findByItemIdAndRevisionNo(String itemId, int revisionNo);
    List<KnowledgeItemRevisionEntity> findByStatusOrderByCreatedAtDesc(String status);

    /** FR-23：分析运行是否已被回流草稿引用（上游追溯链），用于运行删除保护。 */
    boolean existsByUpstreamAnalysisRunId(String upstreamAnalysisRunId);
}
