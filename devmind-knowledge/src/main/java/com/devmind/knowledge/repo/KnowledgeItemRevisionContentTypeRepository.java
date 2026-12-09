package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeItemRevisionContentTypeEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface KnowledgeItemRevisionContentTypeRepository
        extends JpaRepository<KnowledgeItemRevisionContentTypeEntity, Long> {
    List<KnowledgeItemRevisionContentTypeEntity> findByItemRevisionId(String itemRevisionId);
    /** FR-21 SPI：批量取多修订的内容类型编码，避免逐修订往返。 */
    List<KnowledgeItemRevisionContentTypeEntity> findByItemRevisionIdIn(Collection<String> itemRevisionIds);
    void deleteByItemRevisionId(String itemRevisionId);
}
