package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeItemRevisionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeItemRevisionRepository extends JpaRepository<KnowledgeItemRevisionEntity, String> {
    List<KnowledgeItemRevisionEntity> findByItemIdOrderByRevisionNoDesc(String itemId);
    Optional<KnowledgeItemRevisionEntity> findFirstByItemIdOrderByRevisionNoDesc(String itemId);
    Optional<KnowledgeItemRevisionEntity> findByItemIdAndRevisionNo(String itemId, int revisionNo);
    List<KnowledgeItemRevisionEntity> findByStatusOrderByCreatedAtDesc(String status);
}
