package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeAnalysisTemplateVersionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeAnalysisTemplateVersionRepository
        extends JpaRepository<KnowledgeAnalysisTemplateVersionEntity, String> {

    List<KnowledgeAnalysisTemplateVersionEntity> findByTemplateIdOrderByVersionDesc(String templateId);

    Optional<KnowledgeAnalysisTemplateVersionEntity> findFirstByTemplateIdOrderByVersionDesc(String templateId);

    Optional<KnowledgeAnalysisTemplateVersionEntity> findFirstByTemplateIdAndStatusOrderByVersionDesc(
            String templateId, String status);

    List<KnowledgeAnalysisTemplateVersionEntity> findByStatus(String status);
}
