package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeBusinessDomainEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeBusinessDomainRepository extends JpaRepository<KnowledgeBusinessDomainEntity, String> {
    List<KnowledgeBusinessDomainEntity> findAllByOrderBySortNoAsc();
    List<KnowledgeBusinessDomainEntity> findByStatusOrderBySortNoAsc(String status);
}
