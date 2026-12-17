package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeAnalysisBatchItemEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeAnalysisBatchItemRepository
        extends JpaRepository<KnowledgeAnalysisBatchItemEntity, String> {

    List<KnowledgeAnalysisBatchItemEntity> findByBatchIdOrderByPositionAsc(String batchId);

    long countByBatchId(String batchId);

    /** FR-23：批次台账是否引用该分析运行，用于运行删除保护（批次历史不随运行删除改写）。 */
    boolean existsByRunId(String runId);
}
