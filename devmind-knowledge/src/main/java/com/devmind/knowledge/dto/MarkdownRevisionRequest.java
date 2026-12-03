package com.devmind.knowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Markdown 直接修订请求（CAP-117 FR-06）：不经文件解析，正文直接入库。 */
public record MarkdownRevisionRequest(
        @NotBlank(message = "正文不能为空")
        String contentMarkdown,

        @Size(max = 512, message = "变更说明最长 512 字符")
        String changeNote,

        @Size(max = 16, message = "适用性模式须为 GENERAL/UNKNOWN/SPECIFIED")
        String applicabilityMode) {
}
