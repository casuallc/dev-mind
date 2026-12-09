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

    /**
     * 创建或保存草稿；classification 由用户确认，存为 CONFIRMED 并标记主分类。
     * FR-15 新增：{@code suggestedBusinessDomains}/{@code suggestedContentTypes} 来自 AI 分析建议，
     * 只存 SUGGESTED，不覆盖人工确认值；{@code upstreamInputRevisionIds} 保留上游任务授权输入清单；
     * {@code needsVerification} 显式待核实标记（空=按证据是否为空推导）。
     * FR-20 新增：{@code upstreamChatId}/{@code upstreamChatSeqs} 对话转草稿溯源
     * （来源问答会话 ID 与所选消息 seq 清单，回溯原消息用）。
     */
    public record ItemDraftRequest(String title, String conclusion, String applicabilitySummary,
                                   List<String> businessDomains, String primaryBusinessDomain,
                                   List<String> contentTypes, String primaryContentType,
                                   List<EvidenceInput> evidence,
                                   List<ApplicabilityInput> applicability,
                                   String upstreamAnalysisRunId,
                                   List<String> suggestedBusinessDomains,
                                   List<String> suggestedContentTypes,
                                   List<String> upstreamInputRevisionIds,
                                   Boolean needsVerification,
                                   String upstreamChatId,
                                   List<Long> upstreamChatSeqs) {

        /** 兼容旧调用（无对话溯源）。 */
        public ItemDraftRequest(String title, String conclusion, String applicabilitySummary,
                                List<String> businessDomains, String primaryBusinessDomain,
                                List<String> contentTypes, String primaryContentType,
                                List<EvidenceInput> evidence,
                                List<ApplicabilityInput> applicability,
                                String upstreamAnalysisRunId,
                                List<String> suggestedBusinessDomains,
                                List<String> suggestedContentTypes,
                                List<String> upstreamInputRevisionIds,
                                Boolean needsVerification) {
            this(title, conclusion, applicabilitySummary, businessDomains, primaryBusinessDomain,
                    contentTypes, primaryContentType, evidence, applicability, upstreamAnalysisRunId,
                    suggestedBusinessDomains, suggestedContentTypes, upstreamInputRevisionIds,
                    needsVerification, null, null);
        }

        /** 兼容旧调用（人工草稿无 AI 建议分类/上游输入清单/显式待核实标记/对话溯源）。 */
        public ItemDraftRequest(String title, String conclusion, String applicabilitySummary,
                                List<String> businessDomains, String primaryBusinessDomain,
                                List<String> contentTypes, String primaryContentType,
                                List<EvidenceInput> evidence, List<ApplicabilityInput> applicability,
                                String upstreamAnalysisRunId) {
            this(title, conclusion, applicabilitySummary, businessDomains, primaryBusinessDomain,
                    contentTypes, primaryContentType, evidence, applicability, upstreamAnalysisRunId,
                    null, null, null, null);
        }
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
