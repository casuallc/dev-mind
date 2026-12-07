package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeIngestAnomalyEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeIngestAnomalyRepository extends JpaRepository<KnowledgeIngestAnomalyEntity, Long> {
    List<KnowledgeIngestAnomalyEntity> findAllByOrderByCreatedAtDesc();
    List<KnowledgeIngestAnomalyEntity> findByStatusOrderByCreatedAtDesc(String status);
}
