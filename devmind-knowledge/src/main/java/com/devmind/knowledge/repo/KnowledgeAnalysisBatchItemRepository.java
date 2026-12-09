package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeAnalysisBatchItemEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeAnalysisBatchItemRepository
        extends JpaRepository<KnowledgeAnalysisBatchItemEntity, String> {

    List<KnowledgeAnalysisBatchItemEntity> findByBatchIdOrderByPositionAsc(String batchId);

    long countByBatchId(String batchId);
}
