package com.devmind.knowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

/** 关系提案请求（CAP-117 FR-10）：全员可提，确认/驳回走 manage-relation 权限。 */
public record RelationProposeRequest(@NotNull Long sourceDocumentId,
                                     @NotNull Long targetDocumentId,
                                     @NotBlank @Pattern(regexp = "SUPPLEMENT|SUPERSEDE|PARALLEL|DEPENDS|CONFLICT",
                                             message = "关系类型须为 SUPPLEMENT/SUPERSEDE/PARALLEL/DEPENDS/CONFLICT")
                                     String relationType,
                                     String note) {
}
