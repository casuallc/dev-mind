package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeContentTypeEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeContentTypeRepository extends JpaRepository<KnowledgeContentTypeEntity, String> {
    List<KnowledgeContentTypeEntity> findAllByOrderBySortNoAsc();
    List<KnowledgeContentTypeEntity> findByStatusOrderBySortNoAsc(String status);
}
