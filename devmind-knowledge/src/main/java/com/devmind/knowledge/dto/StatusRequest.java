package com.devmind.knowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/** 状态变更请求（CAP-117 FR-09）：ACTIVE↔DISABLED / 任意→ARCHIVED（终态）。 */
public record StatusRequest(
        @NotBlank(message = "目标状态必填")
        @Pattern(regexp = "ACTIVE|DISABLED|ARCHIVED", message = "目标状态须为 ACTIVE/DISABLED/ARCHIVED")
        String target) {
}
