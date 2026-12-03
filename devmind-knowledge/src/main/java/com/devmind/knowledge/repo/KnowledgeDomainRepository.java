package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeDomain;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeDomainRepository extends JpaRepository<KnowledgeDomain, Long> {

    Optional<KnowledgeDomain> findByCode(String code);

    List<KnowledgeDomain> findAllByOrderBySortNoAsc();
}
