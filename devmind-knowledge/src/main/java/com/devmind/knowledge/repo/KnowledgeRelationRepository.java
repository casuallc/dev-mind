package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeRelationEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface KnowledgeRelationRepository extends JpaRepository<KnowledgeRelationEntity, Long> {
    List<KnowledgeRelationEntity> findBySourceItemRevisionIdInOrTargetItemRevisionIdInOrderByIdAsc(
            Collection<String> sourceRevisionIds, Collection<String> targetRevisionIds);
    List<KnowledgeRelationEntity> findBySourceItemRevisionId(String sourceItemRevisionId);
}
