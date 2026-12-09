package com.devmind.knowledge.plugin;

/**
 * CAP-119 FR-12 可执行分析插件契约：{@link KnowledgeAnalysisPlugin} 只描述元数据，
 * 提供本接口实现的插件才可被编排器执行。执行异常即步骤失败（由编排器按必填/重试策略处理），
 * 插件不得吞掉异常静默返回空结果。
 */
public interface KnowledgeAnalysisStepExecutor {

    /**
     * 执行单个步骤。实现必须幂等友好：同输入与配置重复执行可复现；
     * 返回 {@code body} 为合法 JSON 对象。
     */
    AnalysisStepResult execute(AnalysisStepInput input);
}
