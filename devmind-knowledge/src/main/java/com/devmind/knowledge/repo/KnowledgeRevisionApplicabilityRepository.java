package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeRevisionApplicability;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeRevisionApplicabilityRepository extends JpaRepository<KnowledgeRevisionApplicability, Long> {

    List<KnowledgeRevisionApplicability> findByRevisionIdOrderByIdAsc(Long revisionId);

    void deleteByRevisionId(Long revisionId);
}
