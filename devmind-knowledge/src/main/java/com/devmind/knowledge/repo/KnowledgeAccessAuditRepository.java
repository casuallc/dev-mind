package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeAccessAuditEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeAccessAuditRepository extends JpaRepository<KnowledgeAccessAuditEntity, Long> {
    List<KnowledgeAccessAuditEntity> findAllByOrderByCreatedAtDesc();
}
