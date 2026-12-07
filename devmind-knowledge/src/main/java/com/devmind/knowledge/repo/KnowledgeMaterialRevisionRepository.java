package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeMaterialRevisionRepository extends JpaRepository<KnowledgeMaterialRevisionEntity, String> {
    List<KnowledgeMaterialRevisionEntity> findByMaterialIdOrderByRevisionNoDesc(String materialId);
    Optional<KnowledgeMaterialRevisionEntity> findFirstByMaterialIdOrderByRevisionNoDesc(String materialId);
    Optional<KnowledgeMaterialRevisionEntity> findByMaterialIdAndRevisionNo(String materialId, int revisionNo);
    Optional<KnowledgeMaterialRevisionEntity> findByMaterialIdAndSourceRevision(String materialId, String sourceRevision);
    List<KnowledgeMaterialRevisionEntity> findByAttachmentId(String attachmentId);
    boolean existsByAttachmentId(String attachmentId);
}
