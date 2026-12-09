package com.devmind.knowledge.dto;

import java.util.List;
import java.util.Map;

/**
 * CAP-119 FR-01 统一接收命令：JSON 文本与 multipart 文件在 Controller 归一后进入同一网关。
 * fileBytes != null 表示文件原件；否则 content 为文本/结构化内容快照。
 */
public record IngestCommand(
        String protocolVersion,
        String sourceType,
        String sourceInstanceId,
        String submissionKey,
        String sourceRecordId,
        String sourceRevision,
        String title,
        String format,
        String content,
        byte[] fileBytes,
        String originalName,
        String fileContentType,
        String sourceUrl,
        String sourceLocation,
        String sourceUpdatedAt,
        String collectedAt,
        List<String> businessDomains,
        List<String> contentTypes,
        String valueSource,
        List<String> tags,
        String accessMode,
        String sensitivity,
        String projectId,
        Map<String, Object> sourceFields,
        String maintainer,
        String analysisTemplateVersionId) {
}
