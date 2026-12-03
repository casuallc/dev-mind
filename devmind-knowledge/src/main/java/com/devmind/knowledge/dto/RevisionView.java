package com.devmind.knowledge.dto;

import com.devmind.knowledge.model.KnowledgeDocumentRevision;

import java.time.Instant;

/** 文档修订视图（CAP-117 FR-06）：不含正文（正文走 /revisions/{id}/content 按需取） */
public record RevisionView(Long id, Long documentId, Integer revisionSeq, String revisionLabel,
                           String parseStatus, String parseError,
                           String applicabilityMode, String changeNote,
                           String sourceFileName, String sourceSha256,
                           Integer contentChars, String createdBy, Instant createdAt) {

    public static RevisionView from(KnowledgeDocumentRevision r) {
        String content = r.getContentMarkdown();
        return new RevisionView(r.getId(), r.getDocumentId(), r.getRevisionSeq(), r.getRevisionLabel(),
                r.getParseStatus(), r.getParseError(), r.getApplicabilityMode(), r.getChangeNote(),
                r.getSourceFileName(), r.getSourceSha256(),
                content == null ? null : content.length(), r.getCreatedBy(), r.getCreatedAt());
    }
}
