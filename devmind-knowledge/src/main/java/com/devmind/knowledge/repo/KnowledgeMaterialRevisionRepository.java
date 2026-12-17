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

    /** FR-23：修订当前选链指针是否指向该分析运行，用于运行删除保护（须先重新选链切走）。 */
    boolean existsByAnalysisRunId(String analysisRunId);
}
