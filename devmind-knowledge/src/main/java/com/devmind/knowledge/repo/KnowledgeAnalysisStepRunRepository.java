package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeAnalysisStepRunEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeAnalysisStepRunRepository
        extends JpaRepository<KnowledgeAnalysisStepRunEntity, String> {
    List<KnowledgeAnalysisStepRunEntity> findByRunIdOrderByStepOrderAsc(String runId);
    void deleteByRunId(String runId);
}
