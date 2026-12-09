package com.devmind.knowledge.plugin;

import java.util.List;
import java.util.Map;

/**
 * CAP-119 FR-12/FR-13/FR-14 分析步骤执行输入：由编排器从基础解析产物、步骤配置快照与前序步骤输出装配，
 * 插件实现不接触知识模块实体，只消费本记录。
 *
 * <p>FR-14 起支持多资料：{@link #materials()} 是本次任务授权的全部资料修订（含各自正文/目录/
 * 静态字段），{@link #revisionId()} 等标量字段保留为主资料（任务发起修订）的快捷访问；
 * {@code parseError} 非空的资料表示解析失败，只能作为待核实对象参与分析。{@code text} /
 * {@code outline} 未经修改（不做静默截断）；{@code outputs} 是按 {@link AnalysisContracts}
 * 输出类型索引的前序成功步骤结果，供后续步骤消费。{@code aiRoute} / {@code modelEndpointId}
 * 来自任务固化时的步骤快照，AI 插件据此解析模型端点或改走 Agent Runner；{@code timeoutSeconds}
 * 是步骤超时快照，Runner 执行端据此设置单次调用时限（FR-17）。</p>
 */
public record AnalysisStepInput(String revisionId, String materialId, String title, String format,
                                String text, List<Map<String, Object>> outline,
                                Map<String, String> staticFields, String aiRoute,
                                Long modelEndpointId, int timeoutSeconds, Map<String, String> config,
                                List<MaterialInput> materials,
                                Map<String, Object> outputs) {

    /** 兼容 FR-12/FR-13 的单资料构造：自动把标量字段包装成唯一资料（超时按默认 300 秒）。 */
    public AnalysisStepInput(String revisionId, String materialId, String title, String format,
                             String text, List<Map<String, Object>> outline,
                             Map<String, String> staticFields, String aiRoute,
                             Long modelEndpointId, Map<String, String> config,
                             List<MaterialInput> materials,
                             Map<String, Object> outputs) {
        this(revisionId, materialId, title, format, text, outline, staticFields, aiRoute,
                modelEndpointId, 300, config, materials, outputs);
    }

    /** 兼容 FR-12/FR-13 的单资料构造：自动把标量字段包装成唯一资料（超时按默认 300 秒）。 */
    public AnalysisStepInput(String revisionId, String materialId, String title, String format,
                             String text, List<Map<String, Object>> outline,
                             Map<String, String> staticFields, String aiRoute,
                             Long modelEndpointId, Map<String, String> config,
                             Map<String, Object> outputs) {
        this(revisionId, materialId, title, format, text, outline, staticFields, aiRoute,
                modelEndpointId, 300, config, null, outputs);
    }

    public AnalysisStepInput {
        if (materials == null || materials.isEmpty()) {
            materials = List.of(new MaterialInput(revisionId, materialId, title, format, text,
                    outline, staticFields, null));
        }
        materials = List.copyOf(materials);
    }

    /**
     * 单份授权资料输入。{@code parseError} 非空表示该资料解析失败（无正文/目录），
     * 插件应把它记为证据缺口/待核实，而不是伪造证据。
     */
    public record MaterialInput(String revisionId, String materialId, String title, String format,
                                String text, List<Map<String, Object>> outline,
                                Map<String, String> staticFields, String parseError) {

        public MaterialInput {
            text = text == null ? "" : text;
            outline = outline == null ? List.of() : List.copyOf(outline);
            staticFields = staticFields == null ? Map.of() : Map.copyOf(staticFields);
        }
    }
}
