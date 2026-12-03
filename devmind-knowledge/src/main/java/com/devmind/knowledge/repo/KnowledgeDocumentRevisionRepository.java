package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeDocumentRevision;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeDocumentRevisionRepository extends JpaRepository<KnowledgeDocumentRevision, Long> {

    List<KnowledgeDocumentRevision> findByDocumentIdOrderByRevisionSeqDesc(Long documentId);

    Optional<KnowledgeDocumentRevision> findByDocumentIdAndRevisionSeq(Long documentId, Integer revisionSeq);

    Optional<KnowledgeDocumentRevision> findTopByDocumentIdOrderByRevisionSeqDesc(Long documentId);

    long countByDocumentId(Long documentId);
}
