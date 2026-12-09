package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeAnalysisBatchEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeAnalysisBatchRepository
        extends JpaRepository<KnowledgeAnalysisBatchEntity, String> {

    /** 管理视图只回看最近 100 个批次，避免无限增长列表拖垮查询。 */
    List<KnowledgeAnalysisBatchEntity> findTop100ByOrderByCreatedAtDesc();

    List<KnowledgeAnalysisBatchEntity> findTop100ByCreatedByOrderByCreatedAtDesc(String createdBy);
}
