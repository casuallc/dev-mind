package com.devmind.knowledge.plugin;

import java.util.List;

/**
 * CAP-119 FR-10 分析插件 SPI：结构化（规则）与 AI（模型/后续 Runner）两类插件以 Spring bean
 * 注册，管理员用已注册插件配置线性分析模板。
 *
 * <p>契约：
 * <ul>
 *   <li>{@code pluginId() + version()} 全局唯一——重复注册启动期 fail-fast；已发布模板引用的
 *       插件版本不得移除（启动校验兜底）；</li>
 *   <li>{@link #type()} 只允许 {@link AnalysisContracts#TYPE_STRUCTURED} /
 *       {@link AnalysisContracts#TYPE_AI}；</li>
 *   <li>{@link #requiredInputs()} 声明步骤执行前必须可用的产物类型，模板发布时按步骤顺序校验；
 *       {@link #producedOutputs()} 声明本步骤产物类型，供后续步骤消费；</li>
 *   <li>{@link #requiredPlugins()} 声明必须在前序步骤出现的插件 ID（如「先抽取章节再归类」）；</li>
 *   <li>插件随服务部署，M2 不做热加载。</li>
 * </ul>
 */
public interface KnowledgeAnalysisPlugin {

    /** 插件 ID（模板步骤引用，发布后禁改）。 */
    String pluginId();

    /** 插件版本（随实现升级递增；模板步骤钉住具体版本）。 */
    String version();

    /** {@link AnalysisContracts#TYPE_STRUCTURED} 或 {@link AnalysisContracts#TYPE_AI}。 */
    String type();

    /** 展示说明（管理界面用）。 */
    default String description() {
        return "";
    }

    /**
     * 提示词版本（FR-18）：修改提示词、规则或输出契约时递增；参与输入指纹，版本变化即失效重算。
     * 无提示词的规则插件返回空。
     */
    default String promptVersion() {
        return "";
    }

    /**
     * 执行依赖描述（FR-18）：参与输入指纹，标识本次执行实际依赖的 AI 端点/模型（如
     * {@code model:12@gpt-4o}）或 Runner。必须稳定且不抛异常；端点不可用时以
     * {@code unresolved} 表达，由执行阶段给出失败原因。无外部依赖的插件返回空。
     */
    default String executionComponent(String aiRoute, Long modelEndpointId) {
        return "";
    }

    /** 配置定义；空 = 无需配置。 */
    default List<AnalysisContracts.ConfigField> configSchema() {
        return List.of();
    }

    /** 步骤执行前必须可用的输入类型；空 = 无输入要求。 */
    default List<String> requiredInputs() {
        return List.of(AnalysisContracts.INPUT_TEXT);
    }

    /** 本步骤产出的产物类型，供后续步骤消费。 */
    default List<String> producedOutputs() {
        return List.of(AnalysisContracts.OUTPUT_ANALYSIS);
    }

    /** 必须出现在前序步骤的插件 ID；空 = 无插件级依赖。 */
    default List<String> requiredPlugins() {
        return List.of();
    }

    /** 输出结构说明（JSON Schema 形状，M2 仅展示与模板校验提示，不做运行时强校验）。 */
    default String outputSchema() {
        return "{}";
    }
}
