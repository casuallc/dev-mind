package com.devmind.knowledge.dto;

import com.devmind.knowledge.dto.KnowledgeViews.ConfigFieldView;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** CAP-119 FR-10 分析模板/插件对外视图（时间由全局 JacksonConfig 统一格式化）。 */
public final class KnowledgeAnalysisViews {

    private KnowledgeAnalysisViews() {
    }

    /** 已注册分析插件（含全部版本）；latest=true 表示该插件 ID 的最高版本。 */
    public record AnalysisPluginView(String pluginId, String version, String type, boolean latest,
                                     String description, List<ConfigFieldView> configSchema,
                                     List<String> requiredInputs, List<String> producedOutputs,
                                     List<String> requiredPlugins, String outputSchema) {
    }

    /** 模板步骤视图（含插件类型，便于前端展示与发布失败定位）。 */
    public record AnalysisStepView(String stepKey, String name, int order, String pluginId,
                                   String pluginVersion, String pluginType, Map<String, String> config,
                                   boolean required, int timeoutSeconds, int maxAttempts,
                                   String aiRoute, Long modelEndpointId) {
    }

    public record AnalysisTemplateView(String id, String templateKey, String name, String description,
                                       String createdBy, Instant createdAt, Instant updatedAt,
                                       int latestVersion, Integer publishedVersion) {
    }

    public record AnalysisTemplateVersionView(String id, String templateId, String templateKey,
                                              int version, String status,
                                              List<String> businessDomains, List<String> contentTypes,
                                              List<AnalysisStepView> steps, String note,
                                              String createdBy, Instant createdAt,
                                              String publishedBy, Instant publishedAt,
                                              String disabledBy, Instant disabledAt) {
    }

    /** FR-16 试跑单步骤差异：change ∈ ADDED/REMOVED/CHANGED/UNCHANGED。 */
    public record AnalysisTrialStepDiffView(String stepKey, String change,
                                            List<String> changedFields) {
    }

    /**
     * FR-16 试跑与当前启用版本（同模板最高已发布版本）的差异；模板尚无已发布版本时
     * baseVersionId/baseVersion 为空、steps 为空。
     */
    public record AnalysisTrialDiffView(String baseVersionId, Integer baseVersion, String baseStatus,
                                        boolean businessDomainsChanged, boolean contentTypesChanged,
                                        List<AnalysisTrialStepDiffView> steps) {
    }

    /**
     * FR-16 试跑结果：样本输入（授权修订清单）、执行状态、完整产物聚合（FR-14 视图）与
     * 相对现版本的差异。试跑运行不进入资料修订的分析历史。
     */
    public record AnalysisTrialView(String runId, String templateVersionId, int templateVersion,
                                    String versionStatus, String status, String error,
                                    List<String> inputRevisionIds,
                                    AnalysisResultView result, AnalysisTrialDiffView diff) {
    }

    public record AnalysisTemplateDetailView(AnalysisTemplateView template,
                                             List<AnalysisTemplateVersionView> versions) {
    }

    /** 发布校验单条问题（供前端逐条展示；异常仍以 400 返回首条汇总）。 */
    public record AnalysisValidationIssue(String stepKey, String message) {
    }

    /**
     * FR-11 选链推荐：按内容类型优先、业务领域其次排序的已发布模板版本。
     * 空范围（不限）的模板作为通用候选；不兼容的模板不返回。
     */
    public record AnalysisRecommendationView(String templateId, String templateKey, String templateName,
                                             String description, String templateVersionId,
                                             int templateVersion, List<String> businessDomains,
                                             List<String> contentTypes,
                                             List<String> matchedContentTypes,
                                             List<String> matchedBusinessDomains,
                                             int contentTypeMatches, int businessDomainMatches,
                                             Instant publishedAt) {
    }

    /**
     * FR-11 分析任务步骤快照视图。FR-13 起 AI 步骤额外回传实际调用的端点/模型/参数
     * （结构化步骤这些字段为空）；FR-17 Runner 后端另带 one-shot 会话 ID。
     */
    public record AnalysisStepRunView(String id, String stepKey, String name, int order,
                                      String pluginId, String pluginVersion, String pluginType,
                                      Map<String, String> config, boolean required,
                                      int timeoutSeconds, int maxAttempts, String aiRoute,
                                      Long modelEndpointId, Long aiEndpointId, String aiModel,
                                      String aiParams, String aiSessionId, String status,
                                      int attempts, String inputFingerprint, String artifactId,
                                      String invalidatedReason, String reuseSourceStepRunId,
                                      String error, Instant startedAt, Instant finishedAt) {
    }

    /** FR-11 分析任务视图：含固化后的分类、模板版本与步骤快照。 */
    public record AnalysisRunView(String id, String materialId, String revisionId, String submissionId,
                                  String mode, String templateId, String templateKey,
                                  Integer templateVersion, String templateVersionId,
                                  List<String> businessDomains, List<String> contentTypes,
                                  List<String> inputRevisionIds, String selectionSource,
                                  String status, String createdBy, Instant createdAt,
                                  Instant startedAt, Instant finishedAt, String error,
                                  List<AnalysisStepRunView> steps) {
    }

    /** 单个成功步骤的结构化产物（按步骤顺序聚合到分析结果）。 */
    public record AnalysisStepResultView(String stepRunId, String stepKey, String name, int order,
                                         String pluginId, String pluginVersion, String status,
                                         String aiRoute, String aiSessionId,
                                         String invalidatedReason, String reuseSourceStepRunId,
                                         Map<String, Object> result) {
    }

    /**
     * FR-14 分析结果聚合视图：摘要/分类建议/候选知识（含适用条件）/版本或环境差异/
     * 同条件冲突/证据缺口/待核实项，并保留各步骤原始产物便于追溯。
     */
    public record AnalysisResultView(String runId, String revisionId, String materialId,
                                     List<String> inputRevisionIds, String status,
                                     String templateKey, Integer templateVersion,
                                     Object summary,
                                     Map<String, Object> classification,
                                     List<Map<String, Object>> candidates,
                                     List<Map<String, Object>> differences,
                                     List<Map<String, Object>> conflicts,
                                     List<String> evidenceGaps,
                                     List<String> pendingReview,
                                     String error,
                                     List<AnalysisStepResultView> steps) {
    }

    /**
     * FR-19 批量分析任务汇总：逐项计数 + 总体状态。只有全部条目成功才是 SUCCEEDED；
     * 有成功也有失败/跳过为 PARTIAL；全部未成功为 FAILED。retryable 表示存在可重试条目。
     */
    public record AnalysisBatchSummaryView(String id, String name, String templateId,
                                           String templateKey, int templateVersion,
                                           String templateVersionId, String status,
                                           int concurrency, int total, int pending, int running,
                                           int succeeded, int failed, int skipped,
                                           boolean retryable, String createdBy,
                                           Instant createdAt, Instant startedAt,
                                           Instant finishedAt, String error) {
    }

    /** FR-19 批量分析条目：状态、原因、分析运行与运行状态、尝试次数。 */
    public record AnalysisBatchItemView(String id, int position, String revisionId,
                                        String materialId, String title, String status,
                                        String reason, String runId, String runStatus,
                                        int attempts, Instant startedAt, Instant finishedAt) {
    }

    /** FR-19 批次明细：汇总 + 逐项清单（汇总页必须显示清单）。 */
    public record AnalysisBatchDetailView(AnalysisBatchSummaryView batch,
                                          List<AnalysisBatchItemView> items) {
    }
}
