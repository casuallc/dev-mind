package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeDocumentRelation;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface KnowledgeDocumentRelationRepository extends JpaRepository<KnowledgeDocumentRelation, Long> {

    /** 同三元组在 PROPOSED/CONFIRMED 下的重复提案检查。 */
    Optional<KnowledgeDocumentRelation> findBySourceDocumentIdAndTargetDocumentIdAndRelationTypeAndStatusIn(
            Long sourceDocumentId, Long targetDocumentId, String relationType, List<String> statuses);

    /** 双向查文档关系：源或目标命中都算（裸参数空判 cast 防 PG 推断失败）。 */
    @Query("select r from KnowledgeDocumentRelation r where r.sourceDocumentId = :docId"
            + " or r.targetDocumentId = :docId order by r.id desc")
    List<KnowledgeDocumentRelation> findByDocumentId(@Param("docId") Long documentId);
}
