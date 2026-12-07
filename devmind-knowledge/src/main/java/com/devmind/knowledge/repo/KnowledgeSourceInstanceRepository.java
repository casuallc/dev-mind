package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeSourceInstanceEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface KnowledgeSourceInstanceRepository extends JpaRepository<KnowledgeSourceInstanceEntity, String> {
    Optional<KnowledgeSourceInstanceEntity> findByPluginIdAndSourceKey(String pluginId, String sourceKey);
}
