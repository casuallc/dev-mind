package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeArtifactEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeArtifactRepository extends JpaRepository<KnowledgeArtifactEntity, String> {
    List<KnowledgeArtifactEntity> findByRevisionIdOrderByCreatedAtDesc(String revisionId);
    Optional<KnowledgeArtifactEntity> findFirstByRevisionIdAndArtifactTypeOrderByCreatedAtDesc(
            String revisionId, String artifactType);
    Optional<KnowledgeArtifactEntity> findFirstByStepRunIdOrderByCreatedAtDesc(String stepRunId);
    void deleteByRevisionId(String revisionId);
}
