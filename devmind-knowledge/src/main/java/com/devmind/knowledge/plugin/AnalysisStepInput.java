package com.devmind.knowledge.plugin;

import java.util.List;
import java.util.Map;

/**
 * CAP-119 FR-12/FR-13 分析步骤执行输入：由编排器从基础解析产物、步骤配置快照与前序步骤输出装配，
 * 插件实现不接触知识模块实体，只消费本记录。
 *
 * <p>{@code text} / {@code outline} 未经修改（不做静默截断）；{@code outputs} 是按
 * {@link AnalysisContracts} 输出类型索引的前序成功步骤结果，供后续步骤消费。
 * {@code aiRoute} / {@code modelEndpointId} 来自任务固化时的步骤快照，AI 插件据此解析模型端点。</p>
 */
public record AnalysisStepInput(String revisionId, String materialId, String title, String format,
                                String text, List<Map<String, Object>> outline,
                                Map<String, String> staticFields, String aiRoute,
                                Long modelEndpointId, Map<String, String> config,
                                Map<String, Object> outputs) {
}
