package com.devmind.knowledge.dto;

import java.util.List;

/** 修订适用性视图（CAP-117 FR-08）：模式 + 明细行（仅 SPECIFIED 有行）。 */
public record ApplicabilityView(Long revisionId, String mode, List<Item> items) {

    /** 单条适用性明细：versionId/versionLabel 为空 = 该实体全版本适用。 */
    public record Item(Long entityId, String entityType, String entityName,
                       Long versionId, String versionLabel) {
    }
}
