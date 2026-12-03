package com.devmind.knowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 实体版本新建请求（CAP-117 FR-03） */
public record VersionRequest(
        @NotBlank(message = "版本号必填")
        @Size(max = 64, message = "版本号最长 64 字符")
        String versionLabel,

        @Size(max = 255, message = "描述最长 255 字符")
        String description) {
}
