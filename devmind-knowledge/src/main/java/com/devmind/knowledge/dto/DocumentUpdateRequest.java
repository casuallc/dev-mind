package com.devmind.knowledge.dto;

import jakarta.validation.constraints.Size;

/** 文档基本信息编辑请求（CAP-117 FR-05）：标题/摘要/类型，DRAFT/ACTIVE/DISABLED 可改。 */
public record DocumentUpdateRequest(
        @Size(max = 200, message = "标题最长 200 字符")
        String title,

        @Size(max = 1024, message = "摘要最长 1024 字符")
        String summary,

        @Size(max = 32, message = "文档类型最长 32 字符")
        String docType) {
}
