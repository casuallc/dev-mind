package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeItemRevisionDomainEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface KnowledgeItemRevisionDomainRepository
        extends JpaRepository<KnowledgeItemRevisionDomainEntity, Long> {
    List<KnowledgeItemRevisionDomainEntity> findByItemRevisionId(String itemRevisionId);
    List<KnowledgeItemRevisionDomainEntity> findByItemRevisionIdIn(Collection<String> itemRevisionIds);
    void deleteByItemRevisionId(String itemRevisionId);
}
