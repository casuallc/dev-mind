package com.devmind.knowledge.dto;

import jakarta.validation.constraints.NotBlank;

import java.util.List;

/** 适用性设置请求（CAP-117 FR-08）：SPECIFIED 时 items 必填且非空；GENERAL/UNKNOWN 忽略 items 并清空明细。 */
public record ApplicabilityRequest(@NotBlank String mode, List<Item> items) {

    /** 单条明细：entityId 必填，versionId 可空（空 = 该实体全版本）。 */
    public record Item(Long entityId, Long versionId) {
    }
}
