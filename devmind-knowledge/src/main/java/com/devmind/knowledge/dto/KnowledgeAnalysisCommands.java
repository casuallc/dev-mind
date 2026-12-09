package com.devmind.knowledge.dto;

import java.util.List;
import java.util.Map;

/** CAP-119 FR-10 分析模板请求 DTO（Jackson 3：布尔一律包装类型，缺省由服务层补默认值）。 */
public final class KnowledgeAnalysisCommands {

    private KnowledgeAnalysisCommands() {
    }

    /** 创建模板：模板身份 + 首个草稿版本（version=1）。 */
    public record TemplateCreateRequest(String templateKey, String name, String description,
                                        List<String> businessDomains, List<String> contentTypes,
                                        List<AnalysisStepRequest> steps) {
    }

    /** 追加新版本（版本号由服务端递增）；模板身份/名称不改。 */
    public record TemplateVersionRequest(List<String> businessDomains, List<String> contentTypes,
                                         List<AnalysisStepRequest> steps, String note) {
    }

    /**
     * 模板步骤：pluginId/pluginVersion 必须指向已注册插件；order 由数组顺序决定。
     * required 缺省 true；timeoutSeconds 缺省 300（10~3600）；maxAttempts 缺省 1（1~5）；
     * aiRoute 缺省 MODEL（M2 仅支持 MODEL）。
     */
    public record AnalysisStepRequest(String stepKey, String name, String pluginId, String pluginVersion,
                                      Map<String, String> config, Boolean required,
                                      Integer timeoutSeconds, Integer maxAttempts,
                                      String aiRoute, Long modelEndpointId) {
    }

    /** 发布版本：note 可选（同一版本重复发布时忽略）。 */
    public record PublishRequest(String note) {
    }

    /** 重新选链：基于既有资料修订发起新的分析任务，templateVersionId 必须为已发布版本。 */
    public record AnalysisRunRequest(String templateVersionId) {
    }

    /**
     * FR-14 多资料分析：revisionIds 按顺序给出，第一项为主资料（分类兼容性按其判定）；
     * 全部修订须对当前用户可读，2~10 份。
     */
    public record MultiMaterialRunRequest(String templateVersionId, List<String> revisionIds) {
    }

    /** FR-15 分析成果回流：按候选下标选择要转成草稿的条目；空=全部候选。 */
    public record FlowBackRequest(List<Integer> candidateIndexes) {
    }

    /**
     * FR-16 模板试跑：对任意状态版本（含草稿）用样本输入同步执行一次，结果不进入资料修订的
     * 分析历史。revisionIds 1~10 份，首项为主资料。
     */
    public record TemplateTrialRequest(List<String> revisionIds) {
    }

    /** FR-16 版本回退：note 可选，缺省记「回退自 vN」。 */
    public record RollbackRequest(String note) {
    }
}
