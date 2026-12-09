package com.devmind.knowledge.dto;

import java.util.List;
import java.util.Map;

/** CAP-119 FR-01 JSON 手工提交请求体（文件走 multipart 端点）。 */
public record SubmitRequest(
        String protocolVersion,
        String sourceType,
        String sourceInstanceId,
        String submissionKey,
        String sourceRecordId,
        String sourceRevision,
        String title,
        String format,
        String content,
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
