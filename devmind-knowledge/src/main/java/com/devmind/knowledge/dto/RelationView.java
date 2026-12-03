package com.devmind.knowledge.dto;

import com.devmind.knowledge.model.KnowledgeDocumentRelation;

import java.time.Instant;

/** 文档关系视图（CAP-117 FR-10）：双向展示均带两端文档标题。 */
public record RelationView(Long id, Long sourceDocumentId, String sourceDocumentTitle,
                           Long targetDocumentId, String targetDocumentTitle,
                           String relationType, String status, String note,
                           String proposedBy, Instant proposedAt,
                           String confirmedBy, Instant confirmedAt) {

    public static RelationView from(KnowledgeDocumentRelation r, String sourceTitle, String targetTitle) {
        return new RelationView(r.getId(), r.getSourceDocumentId(), sourceTitle,
                r.getTargetDocumentId(), targetTitle,
                r.getRelationType(), r.getStatus(), r.getNote(),
                r.getProposedBy(), r.getProposedAt(), r.getConfirmedBy(), r.getConfirmedAt());
    }
}
