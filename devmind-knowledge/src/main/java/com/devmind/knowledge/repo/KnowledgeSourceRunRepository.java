package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeSourceRunEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeSourceRunRepository extends JpaRepository<KnowledgeSourceRunEntity, String> {
    List<KnowledgeSourceRunEntity> findBySourceInstanceIdOrderByStartedAtDesc(String sourceInstanceId);
    long countBySourceInstanceIdAndStatus(String sourceInstanceId, String status);
    boolean existsBySourceInstanceIdAndStatus(String sourceInstanceId, String status);
}
