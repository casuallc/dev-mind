package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeEntityVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeEntityVersionRepository extends JpaRepository<KnowledgeEntityVersion, Long> {

    List<KnowledgeEntityVersion> findByEntityIdOrderBySortKeyAsc(Long entityId);

    Optional<KnowledgeEntityVersion> findByEntityIdAndVersionLabel(Long entityId, String versionLabel);

    long countByEntityId(Long entityId);
}
