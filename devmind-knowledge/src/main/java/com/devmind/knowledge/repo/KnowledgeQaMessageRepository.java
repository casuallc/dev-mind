package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeQaMessageEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeQaMessageRepository extends JpaRepository<KnowledgeQaMessageEntity, String> {

    List<KnowledgeQaMessageEntity> findBySessionIdOrderBySeqAsc(String sessionId);

    Optional<KnowledgeQaMessageEntity> findTopBySessionIdOrderBySeqDesc(String sessionId);

    long countBySessionId(String sessionId);
}
