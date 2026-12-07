package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeRevisionDomainEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface KnowledgeRevisionDomainRepository extends JpaRepository<KnowledgeRevisionDomainEntity, Long> {
    List<KnowledgeRevisionDomainEntity> findByRevisionId(String revisionId);
    List<KnowledgeRevisionDomainEntity> findByRevisionIdIn(Collection<String> revisionIds);
    void deleteByRevisionId(String revisionId);
}
