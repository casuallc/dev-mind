package com.devmind.knowledge.dto;

import jakarta.validation.constraints.NotNull;

/** 审核请求（CAP-117 FR-09）。approve 用 Boolean 包装（Jackson 3 null→primitive 抛错）。 */
public record ReviewRequest(@NotNull(message = "approve 必填") Boolean approve,
                            String note) {
}
