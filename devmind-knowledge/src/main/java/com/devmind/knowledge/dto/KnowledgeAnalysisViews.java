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
                                              String publishedBy, Instant publishedAt) {
    }

    public record AnalysisTemplateDetailView(AnalysisTemplateView template,
                                             List<AnalysisTemplateVersionView> versions) {
    }

    /** 发布校验单条问题（供前端逐条展示；异常仍以 400 返回首条汇总）。 */
    public record AnalysisValidationIssue(String stepKey, String message) {
    }
}
