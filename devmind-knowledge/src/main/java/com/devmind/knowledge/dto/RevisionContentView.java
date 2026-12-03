package com.devmind.knowledge.dto;

/** 修订正文视图（CAP-117 FR-06）：完整 Markdown 正文（不分块），按需单独取。 */
public record RevisionContentView(Long revisionId, String contentMarkdown) {
}
