package com.devmind.knowledge.dto;

import com.devmind.knowledge.model.KnowledgeDocument;

import java.time.Instant;

/** 知识文档视图（CAP-117 FR-05） */
public record DocumentView(Long id, Long domainId, String title, String summary,
                           String docType, String status, String qualityStatus,
                           String author, Long currentRevisionId,
                           Instant publishedAt, Instant createdAt, Instant updatedAt) {

    public static DocumentView from(KnowledgeDocument d) {
        return new DocumentView(d.getId(), d.getDomainId(), d.getTitle(), d.getSummary(),
                d.getDocType(), d.getStatus(), d.getQualityStatus(), d.getAuthor(),
                d.getCurrentRevisionId(), d.getPublishedAt(), d.getCreatedAt(), d.getUpdatedAt());
    }
}
