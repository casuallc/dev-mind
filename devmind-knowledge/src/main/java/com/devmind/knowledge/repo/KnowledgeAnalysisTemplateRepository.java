package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeAnalysisTemplateEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeAnalysisTemplateRepository extends JpaRepository<KnowledgeAnalysisTemplateEntity, String> {
    Optional<KnowledgeAnalysisTemplateEntity> findByTemplateKey(String templateKey);
    List<KnowledgeAnalysisTemplateEntity> findAllByOrderByUpdatedAtDesc();
}
