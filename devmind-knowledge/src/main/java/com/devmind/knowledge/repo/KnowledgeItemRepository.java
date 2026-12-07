package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeItemEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeItemRepository extends JpaRepository<KnowledgeItemEntity, String> {
    List<KnowledgeItemEntity> findAllByOrderByUpdatedAtDesc();
    List<KnowledgeItemEntity> findByStatusOrderByUpdatedAtDesc(String status);
}
