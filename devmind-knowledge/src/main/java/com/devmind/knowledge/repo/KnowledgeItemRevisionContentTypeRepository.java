package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeItemRevisionContentTypeEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeItemRevisionContentTypeRepository
        extends JpaRepository<KnowledgeItemRevisionContentTypeEntity, Long> {
    List<KnowledgeItemRevisionContentTypeEntity> findByItemRevisionId(String itemRevisionId);
    void deleteByItemRevisionId(String itemRevisionId);
}
