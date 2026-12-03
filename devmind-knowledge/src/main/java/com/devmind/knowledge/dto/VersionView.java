package com.devmind.knowledge.dto;

import com.devmind.knowledge.model.KnowledgeEntityVersion;

import java.time.Instant;

/** 实体版本视图（CAP-117 FR-03） */
public record VersionView(Long id, Long entityId, String versionLabel, String sortKey,
                          String description, Instant createdAt) {

    public static VersionView from(KnowledgeEntityVersion v) {
        return new VersionView(v.getId(), v.getEntityId(), v.getVersionLabel(), v.getSortKey(),
                v.getDescription(), v.getCreatedAt());
    }
}
