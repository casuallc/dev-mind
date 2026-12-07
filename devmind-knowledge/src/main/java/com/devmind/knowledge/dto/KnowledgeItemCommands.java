package com.devmind.knowledge.dto;

import java.util.List;

/** CAP-119 FR-05 条目写入命令（REST 请求体与内部调用共用）。 */
public final class KnowledgeItemCommands {

    private KnowledgeItemCommands() {
    }

    public record EvidenceInput(String materialRevisionId, String locatorType, String locator, String quote) {
    }

    public record ApplicabilityInput(String dimension, String operator, String value,
                                     String startValue, String endValue, String unit, Boolean confirmed) {
    }

    /** 创建或保存草稿；classification 由用户确认，存为 CONFIRMED 并标记主分类。 */
    public record ItemDraftRequest(String title, String conclusion, String applicabilitySummary,
                                   List<String> businessDomains, String primaryBusinessDomain,
                                   List<String> contentTypes, String primaryContentType,
                                   List<EvidenceInput> evidence,
                                   List<ApplicabilityInput> applicability,
                                   String upstreamAnalysisRunId) {
    }

    public record ReviewRequest(String action, String comment) {
    }

    public record RelationRequest(String targetItemRevisionId, String type,
                                  Long sourceEvidenceId, Long targetEvidenceId, String comment) {
    }

    public record RelationReviewRequest(String action, String comment) {
    }

    public record ItemGrantRequest(String subjectType, String subjectId) {
    }

    public record RevokeGrantRequest(String reason) {
    }
}
