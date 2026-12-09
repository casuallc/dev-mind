package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeAnalysisRunEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeAnalysisRunRepository extends JpaRepository<KnowledgeAnalysisRunEntity, String> {
    List<KnowledgeAnalysisRunEntity> findByRevisionIdOrderByCreatedAtDesc(String revisionId);
    List<KnowledgeAnalysisRunEntity> findByMaterialIdOrderByCreatedAtDesc(String materialId);
    List<KnowledgeAnalysisRunEntity> findBySubmissionIdOrderByCreatedAtDesc(String submissionId);
}
