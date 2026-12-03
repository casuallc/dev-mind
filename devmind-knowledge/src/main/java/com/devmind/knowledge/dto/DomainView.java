package com.devmind.knowledge.dto;

import com.devmind.knowledge.model.KnowledgeDomain;

/** 知识领域视图（CAP-117 FR-02） */
public record DomainView(Long id, String code, String name, Integer sortNo, String description) {

    public static DomainView from(KnowledgeDomain d) {
        return new DomainView(d.getId(), d.getCode(), d.getName(), d.getSortNo(), d.getDescription());
    }
}
