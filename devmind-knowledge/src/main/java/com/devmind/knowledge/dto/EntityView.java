package com.devmind.knowledge.dto;

import com.devmind.knowledge.model.KnowledgeEntity;

import java.time.Instant;

/** 知识实体视图（CAP-117 FR-03）；versionCount 由服务侧补充 */
public record EntityView(Long id, String entityType, String name, String code,
                         String description, String createdBy, Instant createdAt,
                         Integer versionCount) {

    public static EntityView from(KnowledgeEntity e, Integer versionCount) {
        return new EntityView(e.getId(), e.getEntityType(), e.getName(), e.getCode(),
                e.getDescription(), e.getCreatedBy(), e.getCreatedAt(), versionCount);
    }
}
