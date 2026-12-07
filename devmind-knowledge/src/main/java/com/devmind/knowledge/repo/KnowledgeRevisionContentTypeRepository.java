package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeRevisionContentTypeEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface KnowledgeRevisionContentTypeRepository extends JpaRepository<KnowledgeRevisionContentTypeEntity, Long> {
    List<KnowledgeRevisionContentTypeEntity> findByRevisionId(String revisionId);
    List<KnowledgeRevisionContentTypeEntity> findByRevisionIdIn(Collection<String> revisionIds);
    void deleteByRevisionId(String revisionId);
}
