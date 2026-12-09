package com.devmind.knowledge.plugin;

import java.util.Map;

/**
 * CAP-119 FR-12 分析步骤执行结果：{@code body} 必须是合法 JSON 对象，落
 * {@code knowledge_artifact} 作为步骤产物；{@code outputs} 按输出类型暴露给后续步骤，
 * 为空时编排器按插件 {@link KnowledgeAnalysisPlugin#producedOutputs()} 以整份结果登记。
 */
public record AnalysisStepResult(String body, Map<String, Object> outputs) {

    public static AnalysisStepResult of(String body) {
        return new AnalysisStepResult(body, Map.of());
    }
}
