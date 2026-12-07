package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeEvidenceEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface KnowledgeEvidenceRepository extends JpaRepository<KnowledgeEvidenceEntity, Long> {
    List<KnowledgeEvidenceEntity> findByItemRevisionIdOrderByIdAsc(String itemRevisionId);
    List<KnowledgeEvidenceEntity> findByItemRevisionIdInOrderByIdAsc(Collection<String> itemRevisionIds);
    List<KnowledgeEvidenceEntity> findByMaterialRevisionId(String materialRevisionId);
    void deleteByItemRevisionId(String itemRevisionId);
}
