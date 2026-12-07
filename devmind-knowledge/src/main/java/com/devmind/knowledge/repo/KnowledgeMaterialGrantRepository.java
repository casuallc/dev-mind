package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeMaterialGrantEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeMaterialGrantRepository extends JpaRepository<KnowledgeMaterialGrantEntity, Long> {
    List<KnowledgeMaterialGrantEntity> findByMaterialIdOrderByCreatedAtAsc(String materialId);
    List<KnowledgeMaterialGrantEntity> findByMaterialId(String materialId);
    List<KnowledgeMaterialGrantEntity> findBySubjectTypeAndSubjectId(String subjectType, String subjectId);
    Optional<KnowledgeMaterialGrantEntity> findByMaterialIdAndSubjectTypeAndSubjectIdAndPermission(
            String materialId, String subjectType, String subjectId, String permission);
    void deleteByMaterialId(String materialId);
}
