package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeItemApplicabilityEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeItemApplicabilityRepository
        extends JpaRepository<KnowledgeItemApplicabilityEntity, Long> {
    List<KnowledgeItemApplicabilityEntity> findByItemRevisionIdOrderByIdAsc(String itemRevisionId);
    void deleteByItemRevisionId(String itemRevisionId);
}
