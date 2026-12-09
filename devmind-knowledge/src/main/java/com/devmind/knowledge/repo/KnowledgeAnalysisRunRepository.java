package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeAnalysisRunEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface KnowledgeAnalysisRunRepository extends JpaRepository<KnowledgeAnalysisRunEntity, String> {
    List<KnowledgeAnalysisRunEntity> findByRevisionIdOrderByCreatedAtDesc(String revisionId);
    List<KnowledgeAnalysisRunEntity> findByMaterialIdOrderByCreatedAtDesc(String materialId);
    List<KnowledgeAnalysisRunEntity> findBySubmissionIdOrderByCreatedAtDesc(String submissionId);

    /** FR-16：模板版本是否仍被指定状态（排队/执行中）的运行引用，用于删除保护。 */
    boolean existsByTemplateVersionIdAndStatusIn(String templateVersionId, Collection<String> statuses);
}
