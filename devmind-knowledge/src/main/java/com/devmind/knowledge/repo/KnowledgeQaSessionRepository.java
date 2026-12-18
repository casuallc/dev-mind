package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeQaSessionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface KnowledgeQaSessionRepository extends JpaRepository<KnowledgeQaSessionEntity, String> {

    List<KnowledgeQaSessionEntity> findByOwnerOrderByUpdatedAtDesc(String owner);

    List<KnowledgeQaSessionEntity> findByOwnerAndStatusOrderByUpdatedAtDesc(String owner, String status);
}
