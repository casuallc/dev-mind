package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeItemApplicabilityEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface KnowledgeItemApplicabilityRepository
        extends JpaRepository<KnowledgeItemApplicabilityEntity, Long> {
    List<KnowledgeItemApplicabilityEntity> findByItemRevisionIdOrderByIdAsc(String itemRevisionId);
    /** FR-21 组合检索：批量取多修订的适用性明细，避免逐修订往返。 */
    List<KnowledgeItemApplicabilityEntity> findByItemRevisionIdIn(Collection<String> itemRevisionIds);
    void deleteByItemRevisionId(String itemRevisionId);
}
