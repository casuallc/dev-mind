package com.devmind.knowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** 实体新建/编辑请求（CAP-117 FR-03）。entityType 创建后不可改（实体身份的一部分）。 */
public record EntityRequest(
        @NotBlank(message = "实体类型必填")
        @Pattern(regexp = "PRODUCT|SOFTWARE|PROJECT", message = "实体类型须为 PRODUCT/SOFTWARE/PROJECT")
        String entityType,

        @NotBlank(message = "实体名称必填")
        @Size(max = 128, message = "实体名称最长 128 字符")
        String name,

        @Size(max = 64, message = "短码最长 64 字符")
        String code,

        @Size(max = 512, message = "描述最长 512 字符")
        String description) {
}
