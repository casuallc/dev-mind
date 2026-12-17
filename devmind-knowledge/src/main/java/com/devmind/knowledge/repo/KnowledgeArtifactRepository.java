package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeArtifactEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface KnowledgeArtifactRepository extends JpaRepository<KnowledgeArtifactEntity, String> {
    List<KnowledgeArtifactEntity> findByRevisionIdOrderByCreatedAtDesc(String revisionId);
    Optional<KnowledgeArtifactEntity> findFirstByRevisionIdAndArtifactTypeOrderByCreatedAtDesc(
            String revisionId, String artifactType);
    Optional<KnowledgeArtifactEntity> findFirstByStepRunIdOrderByCreatedAtDesc(String stepRunId);
    void deleteByRevisionId(String revisionId);

    /** FR-23：删除分析运行时级联清理步骤产物（派生删除须在外层事务内调用）。 */
    void deleteByStepRunIdIn(Collection<String> stepRunIds);
}
