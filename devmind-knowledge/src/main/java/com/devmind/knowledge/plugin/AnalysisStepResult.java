package com.devmind.knowledge.plugin;

import java.util.Map;

/**
 * CAP-119 FR-12/FR-13 分析步骤执行结果：{@code body} 必须是合法 JSON 对象，落
 * {@code knowledge_artifact} 作为步骤产物；{@code outputs} 按输出类型暴露给后续步骤，
 * 为空时编排器按插件 {@link KnowledgeAnalysisPlugin#producedOutputs()} 以整份结果登记。
 *
 * <p>AI 插件把实际调用的端点、模型与调用参数一并回传，编排器落到步骤快照（FR-13
 * 「任务记录端点、模型与调用参数」）；FR-17 Runner 后端另行回传会话 ID（只读执行痕迹），
 * 结构化插件各字段均为空。</p>
 */
public record AnalysisStepResult(String body, Map<String, Object> outputs,
                                 Long aiEndpointId, String aiModel, String aiParams,
                                 String aiSessionId) {

    public AnalysisStepResult(String body, Map<String, Object> outputs,
                              Long aiEndpointId, String aiModel, String aiParams) {
        this(body, outputs, aiEndpointId, aiModel, aiParams, null);
    }

    public AnalysisStepResult(String body, Map<String, Object> outputs) {
        this(body, outputs, null, null, null, null);
    }

    public static AnalysisStepResult of(String body) {
        return new AnalysisStepResult(body, Map.of());
    }
}
